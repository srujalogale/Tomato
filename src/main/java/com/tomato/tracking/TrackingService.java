package com.tomato.tracking;

import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.common.error.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.rider.RiderLocationService;
import com.tomato.rider.dto.RiderLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory SSE subscriber registry for single-instance live order tracking.
 * Sends snapshot on connect, live status/rider_location/eta events, and 15s heartbeats.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final RiderLocationService locationService;

    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    public TrackingService(
            OrderRepository orderRepository,
            UserRepository userRepository,
            RiderLocationService locationService
    ) {
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.locationService = locationService;
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribe(Long orderId, Long actorId, Role actorRole) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));
        if (!canView(order, actorId, actorRole)) {
            throw ApiException.forbidden("You do not have permission to track this order");
        }

        SseEmitter emitter = createEmitter(orderId);
        addSubscriber(orderId, emitter);

        RiderLocation riderLocation = getRiderLocation(order);
        Long etaSeconds = calculateEta(order, riderLocation);
        sendEvent(orderId, emitter, "snapshot", statusPayload(order, riderLocation, etaSeconds));

        return emitter;
    }

    public RiderLocation getRiderLocation(Order order) {
        if (order.getRiderId() == null) {
            return null;
        }
        return locationService.getLocation(order.getRiderId());
    }

    public Long calculateEta(Order order, RiderLocation riderLocation) {
        Double restaurantLat = null;
        Double restaurantLng = null;
        User restaurant = userRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant != null) {
            restaurantLat = restaurant.getLat();
            restaurantLng = restaurant.getLng();
        }
        return EtaCalculator.estimateSeconds(
                order.getStatus(),
                riderLocation != null ? riderLocation.lat() : null,
                riderLocation != null ? riderLocation.lng() : null,
                restaurantLat,
                restaurantLng,
                order.getDeliveryLat(),
                order.getDeliveryLng()
        );
    }

    /**
     * Broadcasts order status (and recalculated ETA) after a committed transition or rider assignment.
     */
    public void publishStatusUpdate(Long orderId) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return;
        }
        RiderLocation riderLocation = getRiderLocation(order);
        Long etaSeconds = calculateEta(order, riderLocation);

        broadcast(orderId, "status", statusPayload(order, riderLocation, etaSeconds));
        broadcast(orderId, "eta", etaPayload(orderId, etaSeconds));
    }

    /**
     * Broadcasts rider_location and recalculated eta for all active orders assigned to this rider.
     * Skips all DB queries when there are no active SSE subscribers.
     */
    public void publishRiderLocation(Long riderId, double lat, double lng) {
        if (subscribers.isEmpty()) {
            return;
        }
        List<Order> activeOrders = orderRepository.findActiveByRiderId(riderId);
        RiderLocation location = new RiderLocation(lat, lng);
        for (Order order : activeOrders) {
            CopyOnWriteArrayList<SseEmitter> list = subscribers.get(order.getId());
            if (list == null || list.isEmpty()) {
                continue;
            }
            Map<String, Object> locPayload = new LinkedHashMap<>();
            locPayload.put("order_id", order.getId());
            locPayload.put("rider_id", riderId);
            locPayload.put("lat", lat);
            locPayload.put("lng", lng);
            broadcast(order.getId(), "rider_location", locPayload);

            Long etaSeconds = calculateEta(order, location);
            broadcast(order.getId(), "eta", etaPayload(order.getId(), etaSeconds));
        }
    }

    @Scheduled(fixedRate = 15_000)
    public void sendHeartbeats() {
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : subscribers.entrySet()) {
            Long orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (IOException | IllegalStateException ex) {
                    removeSubscriber(orderId, emitter);
                }
            }
        }
    }

    public int getSubscriberCount(Long orderId) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        return list == null ? 0 : list.size();
    }

    public void removeSubscriber(Long orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                subscribers.remove(orderId, list);
            }
        }
    }

    public void clearAllSubscribers() {
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : subscribers.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
        subscribers.clear();
    }

    protected SseEmitter createEmitter(Long orderId) {
        return new SseEmitter(0L);
    }

    private void addSubscriber(Long orderId, SseEmitter emitter) {
        subscribers.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> removeSubscriber(orderId, emitter));
        emitter.onTimeout(() -> {
            safeComplete(emitter);
            removeSubscriber(orderId, emitter);
        });
        emitter.onError(ex -> removeSubscriber(orderId, emitter));
    }

    private void broadcast(Long orderId, String eventName, Object data) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        if (list == null) {
            return;
        }
        for (SseEmitter emitter : list) {
            sendEvent(orderId, emitter, eventName, data);
        }
    }

    private void sendEvent(Long orderId, SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (IOException | IllegalStateException ex) {
            log.debug("Removing closed SSE subscriber for order {}", orderId);
            safeComplete(emitter);
            removeSubscriber(orderId, emitter);
        }
    }

    private void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }

    private Map<String, Object> statusPayload(Order order, RiderLocation riderLocation, Long etaSeconds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.getId());
        payload.put("status", order.getStatus().name());
        payload.put("rider_id", order.getRiderId());
        if (riderLocation != null) {
            Map<String, Object> loc = new LinkedHashMap<>();
            loc.put("lat", riderLocation.lat());
            loc.put("lng", riderLocation.lng());
            payload.put("rider_location", loc);
        } else {
            payload.put("rider_location", null);
        }
        payload.put("eta_seconds", etaSeconds);
        return payload;
    }

    private Map<String, Object> etaPayload(Long orderId, Long etaSeconds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", orderId);
        payload.put("eta_seconds", etaSeconds);
        return payload;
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
}
