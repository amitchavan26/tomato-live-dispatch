package com.example.tomato.rider;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

public record RiderLocationResponse(
        @JsonProperty("rider_id")
        UUID riderId,

        Double lat,
        Double lng,
        boolean online,

        @JsonProperty("updated_at_epoch_ms")
        long updatedAtEpochMs
) {}
