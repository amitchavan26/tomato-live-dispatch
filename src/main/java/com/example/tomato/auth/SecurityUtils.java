package com.example.tomato.auth;

import com.example.tomato.common.ForbiddenException;
import com.example.tomato.order.UserRole;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

public final class SecurityUtils {

    private SecurityUtils() {}

    public static AuthenticatedUser currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AuthenticatedUser user)) {
            throw new AuthenticationCredentialsNotFoundException("No authenticated user");
        }
        return user;
    }

    public static UUID currentUserId() {
        return currentUser().userId();
    }

    public static boolean hasRole(UserRole role) {
        return currentUser().role() == role;
    }

    public static boolean isAdmin() {
        return hasRole(UserRole.ADMIN);
    }

    public static void requireOwnerOrAdmin(UUID ownerId) {
        AuthenticatedUser user = currentUser();
        if (user.role() != UserRole.ADMIN && !user.userId().equals(ownerId)) {
            throw new ForbiddenException("Access denied to resource");
        }
    }
}
