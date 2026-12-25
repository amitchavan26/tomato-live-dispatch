package com.example.tomato.rider;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationUpdatedEvent(
        UUID riderId,
        double lat,
        double lng,
        boolean online,
        Instant timestamp
) {
}
