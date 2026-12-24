package com.example.tomato.auth;

import com.example.tomato.common.ConflictException;
import com.example.tomato.common.ForbiddenException;
import com.example.tomato.order.UserRole;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService) {
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (request.role() == UserRole.ADMIN) {
            throw new ForbiddenException("Admin registration is not allowed");
        }

        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw new ConflictException("Email is already registered");
        }

        String passwordHash = passwordEncoder.encode(request.password());
        User user = userRepository.save(new User(normalizedEmail, passwordHash, request.role()));

        UUID restaurantId = null;
        UUID riderId = null;
        if (request.role() == UserRole.RESTAURANT) {
            String restaurantName = (request.name() != null && !request.name().isBlank())
                    ? request.name().trim()
                    : normalizedEmail.substring(0, normalizedEmail.indexOf('@'));
            Restaurant restaurant = new Restaurant(user, restaurantName);
            restaurant.setAddress(request.address());
            restaurant.setLatitude(request.latitude());
            restaurant.setLongitude(request.longitude());
            restaurantId = restaurantRepository.save(restaurant).getId();
        } else if (request.role() == UserRole.RIDER) {
            int capacity = request.capacity() != null ? request.capacity() : 2;
            riderId = riderRepository.save(new Rider(user, capacity)).getId();
        }

        String token = jwtService.generateToken(user);
        return new AuthResponse(token, user.getId(), user.getEmail(), user.getRole(), restaurantId, riderId);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        User user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new BadCredentialsException("Invalid email or password"));

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BadCredentialsException("Invalid email or password");
        }

        UUID restaurantId = user.getRole() == UserRole.RESTAURANT
                ? restaurantRepository.findByUser(user).map(Restaurant::getId).orElse(null)
                : null;
        UUID riderId = user.getRole() == UserRole.RIDER
                ? riderRepository.findByUser(user).map(Rider::getId).orElse(null)
                : null;

        String token = jwtService.generateToken(user);
        return new AuthResponse(token, user.getId(), user.getEmail(), user.getRole(), restaurantId, riderId);
    }

    @Transactional(readOnly = true)
    public UserIdentityResponse currentIdentity() {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        User user = userRepository.findById(actor.userId())
                .orElseThrow(() -> new BadCredentialsException("Authenticated user not found"));
        UUID restaurantId = user.getRole() == UserRole.RESTAURANT
                ? restaurantRepository.findByUser(user).map(Restaurant::getId).orElse(null)
                : null;
        UUID riderId = user.getRole() == UserRole.RIDER
                ? riderRepository.findByUser(user).map(Rider::getId).orElse(null)
                : null;
        return new UserIdentityResponse(user.getId(), user.getEmail(), user.getRole(), restaurantId, riderId);
    }
}
