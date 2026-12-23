package com.example.tomato.payment;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

public record PaymentWebhookResponse(
        String status,

        @JsonProperty("event_id")
        String eventId,

        @JsonProperty("order_id")
        UUID orderId
) {}
