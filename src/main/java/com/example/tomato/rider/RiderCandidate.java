package com.example.tomato.rider;

import java.util.UUID;

public record RiderCandidate(
        UUID riderId,
        double lat,
        double lng,
        double distanceKm,
        int capacity,
        int activeOrders
) {}
