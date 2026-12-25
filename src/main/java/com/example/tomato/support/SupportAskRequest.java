package com.example.tomato.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public record SupportAskRequest(
        @Schema(description = "UUID of the customer's order", example = "11111111-1111-1111-1111-111111111111")
        @JsonProperty("order_id")
        @NotNull(message = "order_id is required")
        UUID orderId,

        @Schema(description = "Customer support question", example = "Where is my order?")
        @NotBlank(message = "question is required")
        @Size(max = 500, message = "question must not exceed 500 characters")
        String question
) {
}
