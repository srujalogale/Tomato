package com.tomato.support.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record SupportAskRequest(
        @NotBlank(message = "question is required")
        @Size(max = 1000, message = "question must be at most 1000 characters")
        String question,

        @JsonProperty("order_id")
        @Positive(message = "order_id must be positive")
        Long orderId
) {
}
