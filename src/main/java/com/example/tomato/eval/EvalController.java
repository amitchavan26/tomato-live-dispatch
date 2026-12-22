package com.example.tomato.eval;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.common.ErrorResponse;
import com.example.tomato.order.UserRole;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "eval.mode", havingValue = "true")
@Tag(name = "Evaluation", description = "Competition actor seeding endpoint (enabled only when EVAL_MODE=true)")
public class EvalController {

    private final UserRepository userRepository;
    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public EvalController(
            UserRepository userRepository,
            RiderRepository riderRepository,
            RestaurantRepository restaurantRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService) {
        this.userRepository = userRepository;
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @PostMapping("/actors")
    @Transactional
    @Operation(
            summary = "Create evaluation actors",
            description = "Seeds persisted riders, restaurants, and customers with valid JWT tokens for competition testing. Disabled unless EVAL_MODE=true.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Actors created"),
                    @ApiResponse(responseCode = "400", description = "Validation error", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
            }
    )
    public ResponseEntity<EvalActorsResponse> createActors(@Valid @RequestBody EvalActorsRequest request) {
        String batchId = UUID.randomUUID().toString().substring(0, 8);
        // Hash once per batch so seeding 100+ actors completes quickly.
        String sharedHash = passwordEncoder.encode(UUID.randomUUID().toString());
        int capacity = request.effectiveRiderCapacity();

        List<EvalActorsResponse.RiderActor> riders = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            User user = userRepository.save(new User(
                    "eval-rider-" + batchId + "-" + i + "@tomato.local",
                    sharedHash,
                    UserRole.RIDER));
            Rider rider = riderRepository.save(new Rider(user, capacity));
            String token = jwtService.generateToken(user);
            riders.add(new EvalActorsResponse.RiderActor(rider.getId(), token, rider.getCapacity()));
        }

        List<EvalActorsResponse.Actor> restaurants = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            User user = userRepository.save(new User(
                    "eval-restaurant-" + batchId + "-" + i + "@tomato.local",
                    sharedHash,
                    UserRole.RESTAURANT));
            Restaurant restaurant = new Restaurant(user, "Eval Restaurant " + batchId + "-" + i);
            restaurant.setAddress("Near " + request.near().lat() + ", " + request.near().lng());
            restaurant.setLatitude(jitterCoord(request.near().lat(), -90.0, 90.0));
            restaurant.setLongitude(jitterCoord(request.near().lng(), -180.0, 180.0));
            restaurant = restaurantRepository.save(restaurant);
            String token = jwtService.generateToken(user);
            restaurants.add(new EvalActorsResponse.Actor(restaurant.getId(), token));
        }

        List<EvalActorsResponse.Actor> customers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            User user = userRepository.save(new User(
                    "eval-customer-" + batchId + "-" + i + "@tomato.local",
                    sharedHash,
                    UserRole.CUSTOMER));
            String token = jwtService.generateToken(user);
            customers.add(new EvalActorsResponse.Actor(user.getId(), token));
        }

        return ResponseEntity.ok(new EvalActorsResponse(riders, restaurants, customers));
    }

    private static double jitterCoord(double base, double min, double max) {
        double offset = ThreadLocalRandom.current().nextDouble(-0.005, 0.005);
        return Math.max(min, Math.min(max, base + offset));
    }
}
