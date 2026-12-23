package com.example.tomato.rider;

import com.example.tomato.common.ErrorResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Riders", description = "Rider live location ingestion")
public class RiderLocationController {

    private final RiderLocationService riderLocationService;

    public RiderLocationController(RiderLocationService riderLocationService) {
        this.riderLocationService = riderLocationService;
    }

    @PostMapping("/{id}/location")
    @Operation(
            summary = "Update rider location (RIDER only)",
            description = "Atomically updates the rider's Redis GEO coordinates and server-side last-seen timestamp. Only the owning rider may update their profile ID.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Location updated"),
                    @ApiResponse(responseCode = "400", description = "Invalid coordinates", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "403", description = "Role is not RIDER or rider belongs to another user", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "404", description = "Rider not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
                    @ApiResponse(responseCode = "503", description = "Redis unavailable", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<RiderLocationResponse> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateLocationRequest request) {
        return ResponseEntity.ok(riderLocationService.updateLocation(id, request));
    }
}
