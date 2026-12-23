package com.tomato.order;

public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    public boolean canTransitionTo(OrderStatus target) {
        return switch (this) {
            case PLACED -> target == ACCEPTED || target == CANCELLED;
            case ACCEPTED -> target == READY || target == CANCELLED;
            case READY -> target == PICKED_UP;
            case PICKED_UP -> target == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }
}
