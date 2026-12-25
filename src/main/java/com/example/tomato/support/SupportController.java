package com.example.tomato.support;

import com.example.tomato.common.ErrorResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/support")
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "AI Support", description = "Grounded AI customer support and operational delay classification")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(
            summary = "Ask AI customer support about an order",
            description = "Answers customer questions using read-only backend tool calls bound strictly to the authorized order. Returns FACTUAL_FALLBACK if external AI is disabled, unavailable, or produces ungrounded claims.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    required = true,
                    content = @Content(
                            schema = @Schema(implementation = SupportAskRequest.class),
                            examples = @ExampleObject(
                                    name = "OrderStatusQuestion",
                                    value = "{\"order_id\":\"11111111-1111-1111-1111-111111111111\",\"question\":\"Where is my order?\"}"
                            )
                    )
            ),
            responses = {
                    @ApiResponse(responseCode = "200", description = "Grounded support answer returned"),
                    @ApiResponse(responseCode = "400", description = "Invalid request", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "403", description = "Access denied", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "404", description = "Order not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<SupportAskResponse> ask(@Valid @RequestBody SupportAskRequest request) {
        return ResponseEntity.ok(supportService.ask(request));
    }

    @GetMapping("/ops/orders/{id}/delay")
    @Operation(
            summary = "Inspect operational delay classification (ADMIN only)",
            description = "Exposes structured delay classification and supporting evidence for operations visibility.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Delay classification returned"),
                    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "403", description = "Admin access required", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "404", description = "Order not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<DelayClassificationResult> getDelayDiagnostics(@PathVariable UUID id) {
        return ResponseEntity.ok(supportService.getDelayClassificationForAdmin(id));
    }

    @GetMapping("/ops/metrics")
    @Operation(
            summary = "Inspect AI support and rate-limit metrics (ADMIN only)",
            description = "Exposes thread-safe counters for AI requests, provider calls, HTTP 429/503/timeouts, fallbacks, and average latency without sensitive data.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Metrics returned"),
                    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "403", description = "Admin access required", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<AiSupportMetrics.Snapshot> getAiMetrics() {
        return ResponseEntity.ok(supportService.getMetricsForAdmin());
    }
}
