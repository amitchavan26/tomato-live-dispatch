package com.example.tomato.auth;

import com.example.tomato.order.UserRole;

import java.security.Principal;
import java.util.UUID;

public record AuthenticatedUser(
        UUID userId,
        String email,
        UserRole role
) implements Principal {

    @Override
    public String getName() {
        return userId.toString();
    }
}
