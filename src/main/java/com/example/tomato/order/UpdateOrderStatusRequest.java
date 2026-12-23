package com.example.tomato.order;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record UpdateOrderStatusRequest(
        @Schema(example = "ACCEPTED")
        @NotNull(message = "status is required")
        OrderStatus status,

        @Schema(example = "Kitchen confirmed order")
        @Size(max = 500, message = "reason must be at most 500 characters")
        String reason
) {}
