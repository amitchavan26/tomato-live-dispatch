package com.example.tomato.auth;

import com.example.tomato.order.UserRole;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

public record AuthResponse(
        @Schema(example = "eyJhbGciOiJIUzI1NiJ9...")
        String token,

        @Schema(example = "550e8400-e29b-41d4-a716-446655440000")
        UUID userId,

        @Schema(example = "customer@example.com")
        String email,

        @Schema(example = "CUSTOMER")
        UserRole role
) {}
