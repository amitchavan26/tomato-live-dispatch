package com.example.tomato.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

public record AcceptOfferResponse(
        @JsonProperty("offer_id")
        @Schema(name = "offer_id")
        UUID offerId,

        @JsonProperty("order_id")
        @Schema(name = "order_id")
        UUID orderId,

        @JsonProperty("rider_id")
        @Schema(name = "rider_id")
        UUID riderId,

        @JsonProperty("offer_status")
        @Schema(name = "offer_status", example = "ACCEPTED")
        String offerStatus,

        @JsonProperty("order_status")
        @Schema(name = "order_status", example = "READY")
        String orderStatus
) {}
