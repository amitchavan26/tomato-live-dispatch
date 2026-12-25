package com.example.tomato.support;

import com.example.tomato.order.OrderStatus;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record DelayClassificationResult(
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("order_status") OrderStatus orderStatus,
        @JsonProperty("delay_reason") DelayReason delayReason,
        @JsonProperty("minutes_in_current_state") long minutesInCurrentState,
        boolean delayed,
        String summary,
        List<String> evidence,
        @JsonProperty("evaluated_at") OffsetDateTime evaluatedAt,
        @JsonProperty("cancellation_reason") String cancellationReason
) {
    public DelayClassificationResult(
            UUID orderId,
            OrderStatus orderStatus,
            DelayReason delayReason,
            long minutesInCurrentState,
            boolean delayed,
            String summary,
            List<String> evidence,
            OffsetDateTime evaluatedAt) {
        this(orderId, orderStatus, delayReason, minutesInCurrentState, delayed, summary, evidence, evaluatedAt, null);
    }
}
