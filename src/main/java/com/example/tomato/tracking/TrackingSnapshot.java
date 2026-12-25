package com.example.tomato.tracking;

import com.example.tomato.order.OrderStatus;

import java.util.UUID;

public record TrackingSnapshot(
        TrackingEvent event,
        UUID riderId,
        OrderStatus status,
        Double restaurantLat,
        Double restaurantLng,
        Double customerLat,
        Double customerLng
) {}
