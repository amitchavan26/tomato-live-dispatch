package com.example.tomato.order;

import java.util.UUID;

/**
 * Domain event published when an order changes status.
 * Consumed after transaction commit by SSE tracking.
 */
public record OrderStatusChangedEvent(UUID orderId, OrderStatus status) {
}
