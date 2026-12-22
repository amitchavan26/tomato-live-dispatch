package com.example.tomato.auth;

import com.example.tomato.order.UserRole;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;

public record RegisterRequest(
        @Schema(example = "customer@example.com")
        @NotBlank(message = "Email is required")
        @Email(message = "Invalid email format")
        @Size(max = 255, message = "Email must be at most 255 characters")
        String email,

        @Schema(example = "StrongPass123!")
        @NotBlank(message = "Password is required")
        @Size(min = 6, max = 100, message = "Password must be between 6 and 100 characters")
        String password,

        @Schema(example = "CUSTOMER")
        @NotNull(message = "Role is required")
        UserRole role,

        @Schema(example = "Spice Garden")
        @Size(max = 255, message = "Name must be at most 255 characters")
        String name,

        @Schema(example = "123 MG Road, Pune")
        @Size(max = 500, message = "Address must be at most 500 characters")
        String address,

        @Schema(example = "18.5204")
        @DecimalMin(value = "-90.0", message = "Latitude must be >= -90.0")
        @DecimalMax(value = "90.0", message = "Latitude must be <= 90.0")
        Double latitude,

        @Schema(example = "73.8567")
        @DecimalMin(value = "-180.0", message = "Longitude must be >= -180.0")
        @DecimalMax(value = "180.0", message = "Longitude must be <= 180.0")
        Double longitude,

        @Schema(example = "2")
        @Min(value = 1, message = "Capacity must be at least 1")
        @Max(value = 20, message = "Capacity must be at most 20")
        Integer capacity
) {}
