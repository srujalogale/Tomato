package com.tomato.order.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import com.tomato.order.PaymentStatus;
import com.tomato.rider.dto.RiderLocation;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record OrderResponse(
        Long id,
        OrderStatus status,
        BigDecimal total,
        @JsonProperty("payment_status") PaymentStatus paymentStatus,
        @JsonProperty("customer_id") Long customerId,
        @JsonProperty("restaurant_id") Long restaurantId,
        @JsonProperty("rider_id") Long riderId,
        @JsonProperty("rider_location") RiderLocation riderLocation,
        @JsonProperty("eta_seconds") Long etaSeconds,
        @JsonProperty("idempotency_key") String idempotencyKey,
        List<CreateOrderRequest.OrderItem> items,
        @JsonProperty("delivery_lat") Double deliveryLat,
        @JsonProperty("delivery_lng") Double deliveryLng,
        @JsonProperty("paid_at") Instant paidAt,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("updated_at") Instant updatedAt
) {
    private static final TypeReference<List<CreateOrderRequest.OrderItem>> ITEMS_TYPE = new TypeReference<>() {
    };

    public static OrderResponse from(Order order, ObjectMapper objectMapper) {
        return from(order, objectMapper, null, null);
    }

    public static OrderResponse from(
            Order order,
            ObjectMapper objectMapper,
            RiderLocation riderLocation,
            Long etaSeconds
    ) {
        List<CreateOrderRequest.OrderItem> items = objectMapper.readValue(order.getItemsJson(), ITEMS_TYPE);
        return new OrderResponse(
                order.getId(),
                order.getStatus(),
                order.getTotal(),
                order.getPaymentStatus(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                riderLocation,
                etaSeconds,
                order.getIdempotencyKey(),
                items,
                order.getDeliveryLat(),
                order.getDeliveryLng(),
                order.getPaidAt(),
                order.getCreatedAt(),
                order.getUpdatedAt()
        );
    }
}
