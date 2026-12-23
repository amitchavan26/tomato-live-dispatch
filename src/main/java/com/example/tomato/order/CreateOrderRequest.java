package com.example.tomato.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.util.UUID;

public record CreateOrderRequest(
        @JsonProperty("restaurant_id")
        @Schema(name = "restaurant_id", example = "550e8400-e29b-41d4-a716-446655440000")
        @NotNull(message = "restaurant_id is required")
        UUID restaurantId,

        @Schema(example = "299.00")
        @NotNull(message = "total is required")
        @DecimalMin(value = "0.01", message = "total must be positive")
        @Digits(integer = 17, fraction = 2, message = "total must have at most 2 decimal places")
        BigDecimal total,

        @JsonProperty("delivery_lat")
        @Schema(name = "delivery_lat", example = "18.5204")
        @NotNull(message = "delivery_lat is required")
        @DecimalMin(value = "-90.0", message = "delivery_lat must be >= -90.0")
        @DecimalMax(value = "90.0", message = "delivery_lat must be <= 90.0")
        Double deliveryLat,

        @JsonProperty("delivery_lng")
        @Schema(name = "delivery_lng", example = "73.8567")
        @NotNull(message = "delivery_lng is required")
        @DecimalMin(value = "-180.0", message = "delivery_lng must be >= -180.0")
        @DecimalMax(value = "180.0", message = "delivery_lng must be <= 180.0")
        Double deliveryLng
) {}
