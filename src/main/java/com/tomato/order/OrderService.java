package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.common.error.ApiException;
import com.tomato.dispatch.DispatchService;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.dto.OrderResponse;
import com.tomato.rider.dto.RiderLocation;
import com.tomato.tracking.TrackingService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final UserRepository userRepository;
    private final DispatchService dispatchService;
    private final TrackingService trackingService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate newTx;

    public OrderService(
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            UserRepository userRepository,
            DispatchService dispatchService,
            TrackingService trackingService,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
        this.userRepository = userRepository;
        this.dispatchService = dispatchService;
        this.trackingService = trackingService;
        this.objectMapper = objectMapper;
        this.newTx = new TransactionTemplate(transactionManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Creates an order idempotently using a unique DB constraint on (customer_id, idempotency_key).
     * Runs insert and conflict-reread in separate transactions so parallel duplicates always return
     * the single committed order instead of poisoning the Hibernate session.
     */
    public CreateResult createOrder(Long customerId, String rawIdempotencyKey, CreateOrderRequest request) {
        String key = validateIdempotencyKey(rawIdempotencyKey);

        Optional<Order> existing = newTx.execute(
                status -> orderRepository.findByCustomerIdAndIdempotencyKey(customerId, key)
        );
        if (existing != null && existing.isPresent()) {
            return new CreateResult(OrderResponse.from(existing.get(), objectMapper), false);
        }

        User restaurant = userRepository.findById(request.restaurantId())
                .orElseThrow(() -> ApiException.notFound("Restaurant not found"));
        if (restaurant.getRole() != Role.RESTAURANT) {
            throw ApiException.badRequest("VALIDATION_ERROR", "restaurant_id must belong to a RESTAURANT account");
        }

        User customer = userRepository.findById(customerId)
                .orElseThrow(() -> ApiException.unauthorized("Customer account not found"));

        Double deliveryLat = request.deliveryLat() != null && request.deliveryLng() != null
                ? request.deliveryLat()
                : customer.getLat();
        Double deliveryLng = request.deliveryLat() != null && request.deliveryLng() != null
                ? request.deliveryLng()
                : customer.getLng();

        BigDecimal total = calculateTotal(request.items());
        String itemsJson = objectMapper.writeValueAsString(request.items());

        try {
            Order saved = newTx.execute(status -> {
                Order order = new Order(
                        customerId,
                        request.restaurantId(),
                        key,
                        total,
                        itemsJson,
                        deliveryLat,
                        deliveryLng
                );
                Order persisted = orderRepository.saveAndFlush(order);
                orderEventRepository.save(new OrderEvent(
                        persisted.getId(),
                        null,
                        OrderStatus.PLACED,
                        customerId,
                        Role.CUSTOMER
                ));
                return persisted;
            });
            return new CreateResult(OrderResponse.from(saved, objectMapper), true);
        } catch (DataIntegrityViolationException ex) {
            Order winner = newTx.execute(status ->
                    orderRepository.findByCustomerIdAndIdempotencyKey(customerId, key)
                            .orElseThrow(() -> ex)
            );
            return new CreateResult(OrderResponse.from(winner, objectMapper), false);
        }
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(Long orderId, Long actorId, Role actorRole) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        if (!canView(order, actorId, actorRole)) {
            throw ApiException.forbidden("You do not have permission to view this order");
        }
        RiderLocation riderLocation = trackingService.getRiderLocation(order);
        Long etaSeconds = trackingService.calculateEta(order, riderLocation);
        return OrderResponse.from(order, objectMapper, riderLocation, etaSeconds);
    }

    @Transactional
    public OrderResponse updateStatus(Long orderId, OrderStatus targetStatus, Long actorId, Role actorRole) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        OrderStatus current = order.getStatus();
        if (!current.canTransitionTo(targetStatus)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "ILLEGAL_TRANSITION",
                    "Cannot transition order from " + current + " to " + targetStatus
            );
        }

        if (!canTransition(order, current, targetStatus, actorId, actorRole)) {
            throw ApiException.forbidden("You are not allowed to move this order to " + targetStatus);
        }

        if (targetStatus == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.PAID) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "PAYMENT_REQUIRED",
                    "Order cannot be accepted before payment succeeds"
            );
        }

        order.transitionTo(targetStatus);
        orderRepository.save(order);
        orderEventRepository.save(new OrderEvent(order.getId(), current, targetStatus, actorId, actorRole));

        if (targetStatus == OrderStatus.READY) {
            dispatchService.enqueueDispatchJob(order.getId());
        }

        Long committedOrderId = order.getId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                trackingService.publishStatusUpdate(committedOrderId);
            }
        });

        RiderLocation riderLocation = trackingService.getRiderLocation(order);
        Long etaSeconds = trackingService.calculateEta(order, riderLocation);
        return OrderResponse.from(order, objectMapper, riderLocation, etaSeconds);
    }

    private boolean canView(Order order, Long actorId, Role actorRole) {
        if (actorRole == Role.ADMIN) {
            return true;
        }
        if (actorRole == Role.CUSTOMER && order.getCustomerId().equals(actorId)) {
            return true;
        }
        if (actorRole == Role.RESTAURANT && order.getRestaurantId().equals(actorId)) {
            return true;
        }
        return actorRole == Role.RIDER && order.getRiderId() != null && order.getRiderId().equals(actorId);
    }

    private boolean canTransition(Order order, OrderStatus from, OrderStatus to, Long actorId, Role actorRole) {
        if (actorRole == Role.ADMIN) {
            return true;
        }
        return switch (to) {
            case ACCEPTED, READY -> actorRole == Role.RESTAURANT && order.getRestaurantId().equals(actorId);
            case PICKED_UP, DELIVERED -> actorRole == Role.RIDER
                    && order.getRiderId() != null
                    && order.getRiderId().equals(actorId);
            case CANCELLED -> (actorRole == Role.CUSTOMER && order.getCustomerId().equals(actorId))
                    || (actorRole == Role.RESTAURANT && order.getRestaurantId().equals(actorId));
            case PLACED -> false;
        };
    }

    private BigDecimal calculateTotal(List<CreateOrderRequest.OrderItem> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (CreateOrderRequest.OrderItem item : items) {
            BigDecimal line = item.price().multiply(BigDecimal.valueOf(item.quantity()));
            total = total.add(line);
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Idempotency-Key header must not be blank");
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > 128) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Idempotency-Key must be at most 128 characters");
        }
        return trimmed;
    }

    public record CreateResult(OrderResponse order, boolean created) {
    }
}
