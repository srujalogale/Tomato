package com.tomato.order.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.util.List;

public record CreateOrderRequest(
        @JsonProperty("restaurant_id")
        @NotNull(message = "restaurant_id is required")
        @Positive(message = "restaurant_id must be positive")
        Long restaurantId,

        @NotEmpty(message = "items must not be empty")
        @Valid
        List<OrderItem> items,

        @JsonProperty("delivery_lat")
        @DecimalMin(value = "-90.0", message = "delivery_lat must be >= -90")
        @DecimalMax(value = "90.0", message = "delivery_lat must be <= 90")
        Double deliveryLat,

        @JsonProperty("delivery_lng")
        @DecimalMin(value = "-180.0", message = "delivery_lng must be >= -180")
        @DecimalMax(value = "180.0", message = "delivery_lng must be <= 180")
        Double deliveryLng
) {
    public record OrderItem(
            @NotBlank(message = "item name is required")
            @Size(max = 120, message = "item name must be at most 120 characters")
            String name,

            @NotNull(message = "item quantity is required")
            @Min(value = 1, message = "item quantity must be >= 1")
            @Max(value = 100, message = "item quantity must be <= 100")
            Integer quantity,

            @NotNull(message = "item price is required")
            @DecimalMin(value = "0.01", message = "item price must be > 0")
            @Digits(integer = 7, fraction = 2, message = "item price must have at most 2 decimals")
            BigDecimal price
    ) {
    }
}
