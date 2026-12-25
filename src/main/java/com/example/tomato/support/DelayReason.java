package com.example.tomato.support;

/**
 * Deterministic operational delay categories derived from backend order,
 * dispatch, and rider freshness state.
 */
public enum DelayReason {
    PAYMENT_PENDING,
    RESTAURANT_DELAY,
    NO_AVAILABLE_RIDER,
    WAITING_FOR_RIDER_ACCEPTANCE,
    RIDER_OFFLINE,
    PICKUP_DELAY,
    DELIVERY_DELAY,
    ON_TIME,
    UNKNOWN,
    DELIVERED,
    CANCELLED
}
