package com.example.tomato.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record RiderOffersResponse(
        List<OfferItem> offers
) {
    public record OfferItem(
            @JsonProperty("offer_id")
            @Schema(name = "offer_id", example = "550e8400-e29b-41d4-a716-446655440000")
            UUID offerId,

            @JsonProperty("order_id")
            @Schema(name = "order_id", example = "660e8400-e29b-41d4-a716-446655440000")
            UUID orderId,

            @JsonProperty("expires_at")
            @Schema(name = "expires_at")
            OffsetDateTime expiresAt
    ) {}
}
