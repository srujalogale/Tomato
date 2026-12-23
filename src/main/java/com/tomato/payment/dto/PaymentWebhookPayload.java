package com.tomato.payment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;

public record PaymentWebhookPayload(
        String id,
        String type,
        Data data
) {
    public record Data(
            @JsonProperty("order_id") Long orderId,
            BigDecimal amount
    ) {
    }
}
