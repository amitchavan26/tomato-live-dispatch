package com.example.tomato.auth;

import com.example.tomato.order.UserRole;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuthResponse(
        @Schema(example = "eyJhbGciOiJIUzI1NiJ9...")
        String token,

        @Schema(example = "550e8400-e29b-41d4-a716-446655440000")
        UUID userId,

        @Schema(example = "customer@example.com")
        String email,

        @Schema(example = "CUSTOMER")
        UserRole role,

        @JsonProperty("restaurant_id")
        UUID restaurantId,

        @JsonProperty("rider_id")
        UUID riderId
) {
    public AuthResponse(String token, UUID userId, String email, UserRole role) {
        this(token, userId, email, role, null, null);
    }
}
