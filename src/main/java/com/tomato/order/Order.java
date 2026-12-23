package com.tomato.order;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(
        name = "orders",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_orders_customer_idempotency",
                columnNames = {"customer_id", "idempotency_key"}
        )
)
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "customer_id", nullable = false)
    private Long customerId;

    @Column(name = "restaurant_id", nullable = false)
    private Long restaurantId;

    @Column(name = "rider_id")
    private Long riderId;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OrderStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_status", nullable = false, length = 20)
    private PaymentStatus paymentStatus;

    @Column(nullable = false, precision = 10, scale = 2)
    private BigDecimal total;

    @Column(name = "items_json", nullable = false, columnDefinition = "TEXT")
    private String itemsJson;

    @Column(name = "delivery_lat")
    private Double deliveryLat;

    @Column(name = "delivery_lng")
    private Double deliveryLng;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Order() {
    }

    public Order(
            Long customerId,
            Long restaurantId,
            String idempotencyKey,
            BigDecimal total,
            String itemsJson,
            Double deliveryLat,
            Double deliveryLng
    ) {
        Instant now = Instant.now();
        this.customerId = customerId;
        this.restaurantId = restaurantId;
        this.idempotencyKey = idempotencyKey;
        this.status = OrderStatus.PLACED;
        this.paymentStatus = PaymentStatus.PENDING;
        this.total = total;
        this.itemsJson = itemsJson;
        this.deliveryLat = deliveryLat;
        this.deliveryLng = deliveryLng;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void markPaid() {
        if (this.paymentStatus != PaymentStatus.PAID) {
            this.paymentStatus = PaymentStatus.PAID;
            Instant now = Instant.now();
            this.paidAt = now;
            this.updatedAt = now;
        }
    }

    public void transitionTo(OrderStatus next) {
        this.status = next;
        this.updatedAt = Instant.now();
    }

    public void assignRider(Long riderId) {
        this.riderId = riderId;
        this.updatedAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public Long getCustomerId() {
        return customerId;
    }

    public Long getRestaurantId() {
        return restaurantId;
    }

    public Long getRiderId() {
        return riderId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public PaymentStatus getPaymentStatus() {
        return paymentStatus;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public String getItemsJson() {
        return itemsJson;
    }

    public Double getDeliveryLat() {
        return deliveryLat;
    }

    public Double getDeliveryLng() {
        return deliveryLng;
    }

    public Instant getPaidAt() {
        return paidAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
