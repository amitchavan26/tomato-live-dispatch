package com.example.tomato.auth;

import com.example.tomato.common.ForbiddenException;
import com.example.tomato.order.Order;
import com.example.tomato.order.UserRole;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.Rider;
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

    public static void requireOwnerOrAdmin(UUID ownerUserId) {
        AuthenticatedUser user = currentUser();
        if (user.role() != UserRole.ADMIN && !user.userId().equals(ownerUserId)) {
            throw new ForbiddenException("Access denied to resource");
        }
    }

    public static void requireRiderOwnerOrAdmin(Rider rider) {
        if (rider == null || rider.getUser() == null) {
            throw new ForbiddenException("Access denied to rider resource");
        }
        requireOwnerOrAdmin(rider.getUser().getId());
    }

    public static void requireRestaurantOwnerOrAdmin(Restaurant restaurant) {
        if (restaurant == null || restaurant.getUser() == null) {
            throw new ForbiddenException("Access denied to restaurant resource");
        }
        requireOwnerOrAdmin(restaurant.getUser().getId());
    }

    public static void requireCustomerOwnerOrAdmin(Order order) {
        if (order == null || order.getCustomer() == null) {
            throw new ForbiddenException("Access denied to order resource");
        }
        requireOwnerOrAdmin(order.getCustomer().getId());
    }
}
