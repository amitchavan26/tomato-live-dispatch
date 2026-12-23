package com.example.tomato.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

public record PaymentWebhookRequest(
        @NotBlank(message = "id is required")
        @Size(max = 255, message = "id must be at most 255 characters")
        String id,

        @NotBlank(message = "type is required")
        @Size(max = 50, message = "type must be at most 50 characters")
        String type,

        @NotNull(message = "data is required")
        @Valid
        PaymentData data
) {
    public record PaymentData(
            @JsonProperty("order_id")
            @NotNull(message = "data.order_id is required")
            UUID orderId,

            @NotNull(message = "data.amount is required")
            @DecimalMin(value = "0.00", message = "data.amount must be >= 0")
            BigDecimal amount
    ) {}
}
