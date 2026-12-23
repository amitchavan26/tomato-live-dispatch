package com.example.tomato.rider;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

public record UpdateLocationRequest(
        @Schema(example = "18.5204")
        @NotNull(message = "lat is required")
        @DecimalMin(value = "-85.05112878", message = "lat must be >= -85.05112878")
        @DecimalMax(value = "85.05112878", message = "lat must be <= 85.05112878")
        Double lat,

        @Schema(example = "73.8567")
        @NotNull(message = "lng is required")
        @DecimalMin(value = "-180.0", message = "lng must be >= -180.0")
        @DecimalMax(value = "180.0", message = "lng must be <= 180.0")
        Double lng
) {}
