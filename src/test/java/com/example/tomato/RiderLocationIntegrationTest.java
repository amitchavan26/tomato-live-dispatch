package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.order.UserRole;
import com.example.tomato.rider.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class RiderLocationIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    WebApplicationContext wac;

    @Autowired
    UserRepository userRepository;

    @Autowired
    RiderRepository riderRepository;

    @Autowired
    RiderLocationService locationService;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    JwtService jwtService;

    MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        redisTemplate.delete(List.of(RiderLocationService.GEO_KEY, RiderLocationService.LAST_SEEN_KEY));
        locationService.setClock(Clock.systemUTC());
    }

    @AfterEach
    void tearDown() {
        locationService.setClock(Clock.systemUTC());
    }

    private Rider newRider(int capacity, int activeOrders) {
        User user = userRepository.save(new User(
                "rider-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.RIDER));
        Rider rider = new Rider(user, capacity);
        rider.setActiveOrders(activeOrders);
        return riderRepository.save(rider);
    }

    @Test
    void validLocationUpdate_andRetrieval_andRedisConsistency() throws Exception {
        Rider rider = newRider(2, 0);
        String token = jwtService.generateToken(rider.getUser());

        Instant fixedNow = Instant.parse("2026-12-23T12:00:00Z");
        locationService.setClock(Clock.fixed(fixedNow, ZoneOffset.UTC));

        mockMvc.perform(post("/api/riders/" + rider.getId() + "/location")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5204,\"lng\":73.8567}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rider_id").value(rider.getId().toString()))
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.updated_at_epoch_ms").value(fixedNow.toEpochMilli()));

        RiderLocationResponse latest = locationService.getLatestLocation(rider.getId()).orElseThrow();
        assertThat(latest.lat()).isCloseTo(18.5204, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(latest.lng()).isCloseTo(73.8567, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(latest.online()).isTrue();
        assertThat(locationService.isOnline(rider.getId())).isTrue();
        assertThat(redisTemplate.opsForZSet().score(RiderLocationService.LAST_SEEN_KEY, rider.getId().toString()))
                .isEqualTo((double) fixedNow.toEpochMilli());
    }

    @Test
    void invalidAndMissingCoordinates_andUnauthorizedUpdates_rejected() throws Exception {
        Rider rider1 = newRider(2, 0);
        Rider rider2 = newRider(2, 0);
        User customer = userRepository.save(new User(
                "cust-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.CUSTOMER));

        String token1 = jwtService.generateToken(rider1.getUser());
        String token2 = jwtService.generateToken(rider2.getUser());
        String custToken = jwtService.generateToken(customer);

        // Missing coordinates
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/location")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details.lat").exists())
                .andExpect(jsonPath("$.details.lng").exists());

        // Out-of-range Redis GEO latitude (> 85.05112878)
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/location")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":89.0,\"lng\":73.85}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Another rider cannot update rider1
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/location")
                        .header("Authorization", "Bearer " + token2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.52,\"lng\":73.85}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // Customer cannot update rider1
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/location")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.52,\"lng\":73.85}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void nearestEligibleRiders_ordersByDistance_excludesRadiusOfflineAndFullCapacity() throws Exception {
        Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
        locationService.setClock(Clock.fixed(t0, ZoneOffset.UTC));

        // Restaurant at (18.5204, 73.8567)
        Rider nearAvailable = newRider(2, 0);     // ~0.5 km away
        Rider fartherAvailable = newRider(2, 1);  // ~2.0 km away
        Rider fullCapacity = newRider(2, 2);      // ~0.2 km away, but full
        Rider outOfRadius = newRider(2, 0);       // ~15 km away
        Rider willGoOffline = newRider(2, 0);     // ~0.3 km away, will be >60s silent

        mockMvc.perform(post("/api/riders/" + nearAvailable.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(nearAvailable.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5240,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/riders/" + fartherAvailable.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(fartherAvailable.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5380,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/riders/" + fullCapacity.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(fullCapacity.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5210,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/riders/" + outOfRadius.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(outOfRadius.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.6500,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/riders/" + willGoOffline.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(willGoOffline.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5220,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        // Advance clock by 61 seconds: willGoOffline becomes offline, others ping again
        Instant t1 = t0.plusSeconds(61);
        locationService.setClock(Clock.fixed(t1, ZoneOffset.UTC));
        assertThat(locationService.isOnline(willGoOffline.getId())).isFalse();

        for (Rider r : List.of(nearAvailable, fartherAvailable, fullCapacity, outOfRadius)) {
            mockMvc.perform(post("/api/riders/" + r.getId() + "/location")
                            .header("Authorization", "Bearer " + jwtService.generateToken(r.getUser()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(r == nearAvailable ? "{\"lat\":18.5240,\"lng\":73.8567}"
                                    : r == fartherAvailable ? "{\"lat\":18.5380,\"lng\":73.8567}"
                                    : r == fullCapacity ? "{\"lat\":18.5210,\"lng\":73.8567}"
                                    : "{\"lat\":18.6500,\"lng\":73.8567}"))
                    .andExpect(status().isOk());
        }

        List<RiderCandidate> candidates = locationService.findNearestEligibleRiders(18.5204, 73.8567);
        assertThat(candidates).extracting(RiderCandidate::riderId)
                .containsExactly(nearAvailable.getId(), fartherAvailable.getId());

        // willGoOffline pings again -> comes back online
        mockMvc.perform(post("/api/riders/" + willGoOffline.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(willGoOffline.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5220,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        assertThat(locationService.isOnline(willGoOffline.getId())).isTrue();
        List<RiderCandidate> afterPing = locationService.findNearestEligibleRiders(18.5204, 73.8567);
        assertThat(afterPing).extracting(RiderCandidate::riderId)
                .containsExactly(willGoOffline.getId(), nearAvailable.getId(), fartherAvailable.getId());
    }

    @Test
    void staleCleanup_doesNotDeleteFreshPing_andOlderTimestampCannotOverwriteNewer() throws Exception {
        Rider staleRider = newRider(2, 0);
        Rider freshRider = newRider(2, 0);

        Instant t0 = Instant.parse("2026-12-24T10:00:00Z");
        locationService.setClock(Clock.fixed(t0, ZoneOffset.UTC));

        mockMvc.perform(post("/api/riders/" + staleRider.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(staleRider.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5204,\"lng\":73.8567}"))
                .andExpect(status().isOk());

        // Advance 61s and have freshRider ping at new coordinates
        Instant t1 = t0.plusSeconds(61);
        locationService.setClock(Clock.fixed(t1, ZoneOffset.UTC));
        mockMvc.perform(post("/api/riders/" + freshRider.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(freshRider.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5300,\"lng\":73.8700}"))
                .andExpect(status().isOk());

        // Older timestamp ping for freshRider must not overwrite newer coordinates
        locationService.setClock(Clock.fixed(t0, ZoneOffset.UTC));
        mockMvc.perform(post("/api/riders/" + freshRider.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(freshRider.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.1111,\"lng\":73.1111}"))
                .andExpect(status().isOk());

        locationService.setClock(Clock.fixed(t1, ZoneOffset.UTC));
        RiderLocationResponse freshLatest = locationService.getLatestLocation(freshRider.getId()).orElseThrow();
        assertThat(freshLatest.lat()).isCloseTo(18.5300, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(freshLatest.updatedAtEpochMs()).isEqualTo(t1.toEpochMilli());

        // Stale cleanup (explicit or background @Scheduled) removes only staleRider and preserves freshRider
        long removed = locationService.removeStaleLocations(10);
        assertThat(removed).isBetween(0L, 1L);
        assertThat(locationService.getLatestLocation(staleRider.getId())).isEmpty();
        assertThat(redisTemplate.opsForZSet().score(RiderLocationService.LAST_SEEN_KEY, staleRider.getId().toString())).isNull();
        assertThat(redisTemplate.opsForGeo().position(RiderLocationService.GEO_KEY, staleRider.getId().toString())).containsExactly((org.springframework.data.geo.Point) null);
        assertThat(locationService.getLatestLocation(freshRider.getId())).isPresent();
    }
}
