package com.example.tomato.order;

import java.util.UUID;

/**
 * Domain event published when an order transitions to READY.
 * Consumers should listen with @TransactionalEventListener(phase = AFTER_COMMIT).
 */
public record OrderReadyEvent(UUID orderId) {
}
