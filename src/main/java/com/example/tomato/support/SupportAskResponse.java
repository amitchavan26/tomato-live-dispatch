package com.example.tomato.support;

import com.example.tomato.order.OrderStatus;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.UUID;

public record SupportAskResponse(
        @JsonProperty("order_id") UUID orderId,
        String question,
        String answer,
        OrderStatus status,
        @JsonProperty("eta_minutes") Integer etaMinutes,
        @JsonProperty("delay_reason") DelayReason delayReason,
        @JsonProperty("tools_used") List<String> toolsUsed,
        SupportResponseSource source
) {
}
