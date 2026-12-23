package com.example.tomato.payment;

import com.example.tomato.common.ErrorResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Set;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Signed payment webhook endpoint")
public class PaymentWebhookController {

    private final WebhookSignatureVerifier signatureVerifier;
    private final PaymentWebhookService webhookService;
    private final ObjectMapper objectMapper;
    private final Validator validator;

    public PaymentWebhookController(
            WebhookSignatureVerifier signatureVerifier,
            PaymentWebhookService webhookService,
            ObjectMapper objectMapper,
            Validator validator) {
        this.signatureVerifier = signatureVerifier;
        this.webhookService = webhookService;
        this.objectMapper = objectMapper;
        this.validator = validator;
    }

    @PostMapping("/webhook")
    @Operation(
            summary = "Process signed payment webhook",
            description = "Verifies HMAC-SHA256 X-Signature over '<t>.<raw body>' before parsing JSON, validates amount and order state, and marks payment_status = SUCCEEDED.",
            parameters = {
                    @Parameter(name = "X-Signature", in = ParameterIn.HEADER, required = true,
                            description = "HMAC-SHA256 signature header", example = "t=1766500000,v1=0123456789abcdef...")
            },
            responses = {
                    @ApiResponse(responseCode = "200", description = "Webhook processed or idempotently replayed"),
                    @ApiResponse(responseCode = "400", description = "Malformed JSON or validation error", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "401", description = "Missing, expired, or invalid X-Signature", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "404", description = "Order not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "409", description = "Amount mismatch, cancelled order, or conflicting event ID", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<PaymentWebhookResponse> handleWebhook(
            @RequestHeader(value = "X-Signature", required = false) String signatureHeader,
            @RequestBody byte[] rawBody) {

        signatureVerifier.verify(signatureHeader, rawBody);

        String rawJson = new String(rawBody, StandardCharsets.UTF_8);
        PaymentWebhookRequest request;
        try {
            request = objectMapper.readValue(rawBody, PaymentWebhookRequest.class);
        } catch (Exception e) {
            throw new HttpMessageNotReadableException("Malformed JSON request", e, null);
        }

        Set<ConstraintViolation<PaymentWebhookRequest>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            throw new ConstraintViolationException(violations);
        }

        return ResponseEntity.ok(webhookService.processWebhook(request, rawJson));
    }
}
