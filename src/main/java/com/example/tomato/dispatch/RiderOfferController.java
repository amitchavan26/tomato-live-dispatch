package com.example.tomato.dispatch;

import com.example.tomato.common.ErrorResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Riders", description = "Rider live location ingestion and dispatch offer management")
public class RiderOfferController {

    private final DispatchService dispatchService;

    public RiderOfferController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    @Operation(
            summary = "Get active pending dispatch offers for a rider",
            description = "Returns currently valid (unexpired) PENDING offers for the authenticated rider profile.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Active offers returned"),
                    @ApiResponse(responseCode = "403", description = "Role is not RIDER or rider belongs to another user", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "404", description = "Rider not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<RiderOffersResponse> getOffers(@PathVariable UUID id) {
        return ResponseEntity.ok(dispatchService.getRiderOffers(id));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(
            summary = "Accept a dispatch offer",
            description = "Atomically verifies expiration, order state, payment status, rider online status, and capacity under PostgreSQL row locks, assigning the rider to the order while keeping order status READY.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Offer accepted and rider assigned"),
                    @ApiResponse(responseCode = "403", description = "Role is not RIDER, wrong rider, or offer belongs to another rider", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "404", description = "Rider or offer not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "409", description = "Offer expired, already consumed, rider offline/full, or order unavailable", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<AcceptOfferResponse> acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId) {
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }
}
