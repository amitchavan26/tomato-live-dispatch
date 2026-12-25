package com.example.tomato.tracking;

import com.example.tomato.order.OrderStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.OffsetDateTime;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record TrackingEvent(
        @JsonProperty("order_id")
        UUID orderId,

        OrderStatus status,

        @JsonProperty("rider_id")
        UUID riderId,

        LocationPoint location,

        @JsonProperty("eta_minutes")
        Integer etaMinutes,

        @JsonProperty("eta_reason")
        String etaReason,

        @JsonProperty("rider_online")
        Boolean riderOnline,

        OffsetDateTime timestamp
) {
    public record LocationPoint(double lat, double lng) {}
}
