package com.example.tomato.dispatch;

import java.util.UUID;

/**
 * Domain event published when a rider is assigned to an order via offer acceptance.
 * Consumed after transaction commit by SSE tracking.
 */
public record RiderAssignedEvent(UUID orderId, UUID riderId) {
}
