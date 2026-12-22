package com.example.tomato.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public record EvalActorsRequest(
        @Schema(example = "2")
        @NotNull(message = "riders count is required")
        @Min(value = 0, message = "riders must be >= 0")
        @Max(value = 500, message = "riders must be <= 500")
        Integer riders,

        @Schema(example = "1")
        @NotNull(message = "restaurants count is required")
        @Min(value = 0, message = "restaurants must be >= 0")
        @Max(value = 200, message = "restaurants must be <= 200")
        Integer restaurants,

        @Schema(example = "1")
        @NotNull(message = "customers count is required")
        @Min(value = 0, message = "customers must be >= 0")
        @Max(value = 500, message = "customers must be <= 500")
        Integer customers,

        @NotNull(message = "near coordinates are required")
        @Valid
        NearLocation near,

        @JsonProperty("rider_capacity")
        @Schema(name = "rider_capacity", example = "2")
        @Min(value = 1, message = "rider_capacity must be >= 1")
        @Max(value = 20, message = "rider_capacity must be <= 20")
        Integer riderCapacity
) {
    public int effectiveRiderCapacity() {
        return riderCapacity != null ? riderCapacity : 2;
    }

    public record NearLocation(
            @Schema(example = "18.5204")
            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90.0")
            @DecimalMax(value = "90.0", message = "lat must be <= 90.0")
            Double lat,

            @Schema(example = "73.8567")
            @NotNull(message = "lng is required")
            @DecimalMin(value = "-180.0", message = "lng must be >= -180.0")
            @DecimalMax(value = "180.0", message = "lng must be <= 180.0")
            Double lng
    ) {}
}
