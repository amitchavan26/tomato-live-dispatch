package com.example.tomato.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record OrderResponse(
        @Schema(example = "550e8400-e29b-41d4-a716-446655440000")
        UUID id,

        @Schema(example = "PLACED")
        OrderStatus status,

        @Schema(example = "299.00")
        BigDecimal total,

        @JsonProperty("payment_status")
        @Schema(name = "payment_status", example = "PENDING")
        PaymentStatus paymentStatus,

        @JsonProperty("customer_id")
        UUID customerId,

        @JsonProperty("restaurant_id")
        UUID restaurantId,

        @JsonProperty("rider_id")
        UUID riderId,

        @JsonProperty("delivery_lat")
        Double deliveryLat,

        @JsonProperty("delivery_lng")
        Double deliveryLng,

        @JsonProperty("created_at")
        OffsetDateTime createdAt,

        @JsonProperty("updated_at")
        OffsetDateTime updatedAt
) {
    public static OrderResponse from(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getStatus(),
                order.getTotalAmount(),
                order.getPaymentStatus(),
                order.getCustomer().getId(),
                order.getRestaurant().getId(),
                order.getRider() != null ? order.getRider().getId() : null,
                order.getCustomerLatitude(),
                order.getCustomerLongitude(),
                order.getCreatedAt(),
                order.getUpdatedAt()
        );
    }
}
