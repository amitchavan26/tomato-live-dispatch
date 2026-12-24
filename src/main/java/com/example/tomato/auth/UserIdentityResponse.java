package com.example.tomato.auth;

import com.example.tomato.order.UserRole;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record UserIdentityResponse(
        UUID userId,
        String email,
        UserRole role,

        @JsonProperty("restaurant_id")
        UUID restaurantId,

        @JsonProperty("rider_id")
        UUID riderId
) {}
