package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.order.UserRole;
import com.example.tomato.ratelimit.RateLimitService;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "dispatch.consumer.enabled=false",
                "dispatch.expiration-poll-ms=60000",
                "dispatch.recovery-poll-ms=60000",
                "rate-limit.enabled=true",
                "rate-limit.trust-proxy-headers=false",
                "rate-limit.window-seconds=2",
                "rate-limit.auth-per-window=3",
                "rate-limit.orders-per-window=2",
                "rate-limit.support-per-window=2",
                "rate-limit.eval-per-window=2",
                "rate-limit.rider-offers-per-window=5",
                "rate-limit.rider-location-per-window=4",
                "rate-limit.webhook-invalid-per-window=2"
        }
)
class RateLimitIntegrationTest extends AbstractIntegrationTest {

    @LocalServerPort int port;
    @Autowired UserRepository userRepository;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JwtService jwtService;
    @Autowired ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void setUp() {
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushDb();
    }

    @Test
    void enforcesAuthLimitIncludesRetryAfterAndResetsAfterWindow() throws Exception {
        String payload = "{\"email\":\"nobody@test.com\",\"password\":\"Wrong123!\"}";
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> r = post("/api/auth/login", payload, null, null);
            assertThat(r.statusCode()).isEqualTo(401);
        }

        // 4th request exceeds limit -> 429 + Retry-After + ErrorResponse JSON
        HttpResponse<String> blocked = post("/api/auth/login", payload, null, null);
        assertThat(blocked.statusCode()).isEqualTo(429);
        assertThat(blocked.headers().firstValue("Retry-After")).isPresent();
        JsonNode err = objectMapper.readTree(blocked.body());
        assertThat(err.get("code").asText()).isEqualTo("RATE_LIMIT_EXCEEDED");

        // Spoofed X-Forwarded-For must NOT bypass IP limit when trust-proxy-headers=false
        HttpResponse<String> spoofed = post("/api/auth/login", payload, null, "10.20.30.40");
        assertThat(spoofed.statusCode()).isEqualTo(429);

        // Wait for 2-second window to reset
        Thread.sleep(2200);
        HttpResponse<String> afterReset = post("/api/auth/login", payload, null, null);
        assertThat(afterReset.statusCode()).isEqualTo(401);
    }

    @Test
    void isolatesUserRateLimitsAndEnforcesConcurrentRequests() throws Exception {
        String s = UUID.randomUUID().toString().substring(0, 8);
        User custA = userRepository.save(new User("rla-" + s + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.CUSTOMER));
        User custB = userRepository.save(new User("rlb-" + s + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.CUSTOMER));
        User restUser = userRepository.save(new User("rlr-" + s + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RESTAURANT));
        Restaurant rest = new Restaurant(restUser, "Rate Limit Rest");
        rest.setLatitude(18.52);
        rest.setLongitude(73.85);
        rest = restaurantRepository.save(rest);

        String tokA = jwtService.generateToken(custA);
        String tokB = jwtService.generateToken(custB);

        // 5 concurrent order creates for custA (orders-per-window=2) -> exactly 2 succeed (201) and 3 get 429
        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            final UUID restId = rest.getId();
            futures.add(pool.submit(() -> {
                gate.await();
                String body = "{\"restaurant_id\":\"" + restId + "\",\"total\":100.00,\"delivery_lat\":18.53,\"delivery_lng\":73.86}";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/orders"))
                        .header("Authorization", "Bearer " + tokA)
                        .header("Idempotency-Key", "rl-" + s + "-" + idx)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
            }));
        }
        gate.countDown();
        int created = 0;
        int limited = 0;
        for (Future<Integer> fut : futures) {
            int st = fut.get();
            if (st == 201) created++;
            if (st == 429) limited++;
        }
        pool.shutdownNow();
        assertThat(created).isEqualTo(2);
        assertThat(limited).isEqualTo(3);

        // custB still has full independent budget
        String bodyB = "{\"restaurant_id\":\"" + rest.getId() + "\",\"total\":100.00,\"delivery_lat\":18.53,\"delivery_lng\":73.86}";
        HttpRequest reqB = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/orders"))
                .header("Authorization", "Bearer " + tokB)
                .header("Idempotency-Key", "rl-b-" + s)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(bodyB))
                .build();
        assertThat(http.send(reqB, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(201);
    }

    @Test
    void protectsRiderLocationOffersAndInvalidWebhooks() throws Exception {
        String s = UUID.randomUUID().toString().substring(0, 8);
        User riderUser = userRepository.save(new User("rlrider-" + s + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RIDER));
        Rider rider = riderRepository.save(new Rider(riderUser, 2));
        String riderToken = jwtService.generateToken(riderUser);

        for (int i = 0; i < 4; i++) {
            assertThat(post("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.52,\"lng\":73.85}", riderToken, null).statusCode())
                    .isEqualTo(200);
        }
        assertThat(post("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.52,\"lng\":73.85}", riderToken, null).statusCode())
                .isEqualTo(429);

        // Invalid webhooks limited after 2 attempts
        assertThat(post("/api/payments/webhook", "{}", null, null).statusCode()).isEqualTo(401);
        assertThat(post("/api/payments/webhook", "{}", null, null).statusCode()).isEqualTo(401);
        HttpResponse<String> webhookBlocked = post("/api/payments/webhook", "{}", null, null);
        assertThat(webhookBlocked.statusCode()).isEqualTo(429);
        assertThat(webhookBlocked.headers().firstValue("Retry-After")).isPresent();
    }

    @Test
    void failsOpenGracefullyWhenRedisIsUnavailable() {
        StringRedisTemplate failingRedis = Mockito.mock(StringRedisTemplate.class);
        when(failingRedis.execute(any(), anyList(), any(), any()))
                .thenThrow(new QueryTimeoutException("Redis unreachable"));

        RateLimitService failOpenService = new RateLimitService(
                failingRedis, true, false, true, 60, 10, 10, 10, 10, 10, 10, 10);
        RateLimitService.RateLimitDecision decision = failOpenService.checkLimit("auth", "ip:127.0.0.1", 5);
        assertThat(decision.allowed()).isTrue();
    }

    private HttpResponse<String> post(String path, String json, String token, String xff) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (xff != null) {
            builder.header("X-Forwarded-For", xff);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
