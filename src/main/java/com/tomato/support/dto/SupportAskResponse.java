package com.tomato.support.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.support.DelayReason;

import java.util.List;
import java.util.Map;

public record SupportAskResponse(
        @JsonProperty("order_id") Long orderId,
        String answer,
        @JsonProperty("delay_reason") DelayReason delayReason,
        @JsonProperty("tools_used") List<String> toolsUsed,
        String source,
        Map<String, Object> data
) {
}
