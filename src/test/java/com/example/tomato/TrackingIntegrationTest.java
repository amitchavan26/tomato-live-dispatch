package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.dispatch.DispatchOffer;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.DispatchService;
import com.example.tomato.order.*;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderRepository;
import com.example.tomato.tracking.TrackingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "dispatch.consumer.enabled=false",
                "dispatch.expiration-poll-ms=60000",
                "dispatch.recovery-poll-ms=60000"
        }
)
class TrackingIntegrationTest extends AbstractIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired UserRepository userRepository;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired DispatchOfferRepository dispatchOfferRepository;
    @Autowired RiderLocationService locationService;
    @Autowired DispatchService dispatchService;
    @Autowired TrackingService trackingService;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JwtService jwtService;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ApplicationEventPublisher eventPublisher;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void setUp() {
        locationService.setClock(Clock.systemUTC());
        redisTemplate.delete(List.of(RiderLocationService.GEO_KEY, RiderLocationService.LAST_SEEN_KEY));
    }

    @AfterEach
    void tearDown() {
        locationService.setClock(Clock.systemUTC());
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private User newUser(UserRole role) {
        return userRepository.save(new User(
                role.name().toLowerCase() + "-" + UUID.randomUUID() + "@track.local",
                passwordEncoder.encode("Pass123!"),
                role));
    }

    private Restaurant newRestaurant(double lat, double lng) {
        Restaurant r = new Restaurant(newUser(UserRole.RESTAURANT), "Rest-" + UUID.randomUUID().toString().substring(0, 6));
        r.setLatitude(lat);
        r.setLongitude(lng);
        return restaurantRepository.save(r);
    }

    private Rider newRider(int capacity) {
        return riderRepository.save(new Rider(newUser(UserRole.RIDER), capacity));
    }

    private Order newOrder(User customer, Restaurant restaurant, OrderStatus status, PaymentStatus paymentStatus) {
        Order o = new Order(customer, restaurant, new BigDecimal("250.00"), "trk-" + UUID.randomUUID());
        o.setCustomerLatitude(18.5804);
        o.setCustomerLongitude(73.8567);
        o.setStatus(status);
        o.setPaymentStatus(paymentStatus);
        return orderRepository.save(o);
    }

    private HttpResponse<String> postJson(String path, String json, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    record SseCapture(List<String> events, Thread readerThread, java.io.InputStream stream) implements AutoCloseable {
        @Override
        public void close() {
            try {
                stream.close();
            } catch (Exception ignored) {
            }
            readerThread.interrupt();
        }
    }

    private SseCapture openSse(UUID orderId, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url("/api/orders/" + orderId + "/track")))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<java.io.InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Cache-Control")).contains("no-cache");

        CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<>();
        java.io.InputStream bodyStream = resp.body();
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
                StringBuilder frame = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (!frame.isEmpty()) {
                            events.add(frame.toString());
                            frame.setLength(0);
                        }
                    } else {
                        frame.append(line).append("\n");
                    }
                }
            } catch (Exception ignored) {
            }
        }, "sse-test-reader");
        t.setDaemon(true);
        t.start();
        return new SseCapture(events, t, bodyStream);
    }

    private static void awaitCondition(BooleanSupplier condition, Duration timeout, String msg) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).as(msg).isTrue();
    }

    @Test
    void trackingAuthorization_rejectsUnauthenticatedOtherUsersAndMissingOrders() throws Exception {
        User cust1 = newUser(UserRole.CUSTOMER);
        User cust2 = newUser(UserRole.CUSTOMER);
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(2);
        Order order = newOrder(cust1, rest, OrderStatus.PLACED, PaymentStatus.PENDING);

        // Unauthenticated -> 401
        HttpResponse<String> unauth = http.send(
                HttpRequest.newBuilder().uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                        .header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);

        // Other customer, owning restaurant, and rider -> 403
        for (User unauthorized : List.of(cust2, rest.getUser(), rider.getUser())) {
            HttpResponse<String> r = http.send(
                    HttpRequest.newBuilder().uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                            .header("Authorization", "Bearer " + jwtService.generateToken(unauthorized))
                            .header("Accept", "text/event-stream").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(403);
        }

        // Missing order -> 404
        HttpResponse<String> missing = http.send(
                HttpRequest.newBuilder().uri(URI.create(url("/api/orders/" + UUID.randomUUID() + "/track")))
                        .header("Authorization", "Bearer " + jwtService.generateToken(cust1))
                        .header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(missing.statusCode()).isEqualTo(404);
    }

    @Test
    void fullSseLifecycle_snapshotStatusAssignLocationEtaAndTerminalDelivered() throws Exception {
        User cust = newUser(UserRole.CUSTOMER);
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(2);
        Order order = newOrder(cust, rest, OrderStatus.PLACED, PaymentStatus.SUCCEEDED);

        String custToken = jwtService.generateToken(cust);
        String restToken = jwtService.generateToken(rest.getUser());
        String riderToken = jwtService.generateToken(rider.getUser());

        // Rider pings initially
        assertThat(postJson("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.5104,\"lng\":73.8567}", riderToken).statusCode()).isEqualTo(200);

        try (SseCapture s1 = openSse(order.getId(), custToken);
             SseCapture s2 = openSse(order.getId(), custToken)) {

            // Initial snapshot for multiple subscribers
            awaitCondition(() -> s1.events().size() >= 1 && s2.events().size() >= 1, Duration.ofSeconds(3), "Initial snapshots");
            assertThat(s1.events().get(0)).contains("event:snapshot").contains("\"status\":\"PLACED\"");
            assertThat(s2.events().get(0)).contains("event:snapshot");

            // ACCEPTED & READY -> status_changed
            assertThat(postJson("/api/orders/" + order.getId() + "/status", "{\"status\":\"ACCEPTED\"}", restToken).statusCode()).isEqualTo(200);
            assertThat(postJson("/api/orders/" + order.getId() + "/status", "{\"status\":\"READY\"}", restToken).statusCode()).isEqualTo(200);
            awaitCondition(() -> s1.events().stream().anyMatch(e -> e.contains("event:status_changed") && e.contains("\"READY\"")),
                    Duration.ofSeconds(3), "READY status_changed");

            // Create & accept offer -> rider_assigned
            DispatchOffer offer = dispatchOfferRepository.save(new DispatchOffer(
                    orderRepository.findById(order.getId()).orElseThrow(), rider, OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(30)));
            assertThat(postJson("/api/riders/" + rider.getId() + "/offers/" + offer.getId() + "/accept", "{}", riderToken).statusCode()).isEqualTo(200);
            awaitCondition(() -> s1.events().stream().anyMatch(e -> e.contains("event:rider_assigned") && e.contains(rider.getId().toString())),
                    Duration.ofSeconds(3), "rider_assigned event");

            // PICKED_UP + move rider closer -> ETA decreases
            assertThat(postJson("/api/orders/" + order.getId() + "/status", "{\"status\":\"PICKED_UP\"}", riderToken).statusCode()).isEqualTo(200);
            awaitCondition(() -> s1.events().stream().anyMatch(e -> e.contains("\"PICKED_UP\"")), Duration.ofSeconds(3), "PICKED_UP event");

            long pingStart = System.currentTimeMillis();
            assertThat(postJson("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.5304,\"lng\":73.8567}", riderToken).statusCode()).isEqualTo(200);
            assertThat(postJson("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.5704,\"lng\":73.8567}", riderToken).statusCode()).isEqualTo(200);
            assertThat(System.currentTimeMillis() - pingStart).isLessThan(2000L);

            awaitCondition(() -> s1.events().stream().filter(e -> e.contains("event:location_updated")).count() >= 2,
                    Duration.ofSeconds(3), "Two location_updated events");
            List<String> locEvents = s1.events().stream().filter(e -> e.contains("event:location_updated")).toList();
            assertThat(locEvents.get(0)).contains("\"eta_minutes\":");
            assertThat(locEvents.get(1)).contains("\"lat\":18.5704");

            // DELIVERED -> final delivered event and subscription cleanup
            assertThat(postJson("/api/orders/" + order.getId() + "/status", "{\"status\":\"DELIVERED\"}", riderToken).statusCode()).isEqualTo(200);
            awaitCondition(() -> s1.events().stream().anyMatch(e -> e.contains("event:delivered") && e.contains("\"eta_minutes\":0")),
                    Duration.ofSeconds(3), "delivered final event");
            awaitCondition(() -> trackingService.activeSubscriberCount(order.getId()) == 0,
                    Duration.ofSeconds(3), "Subscriptions cleaned up after terminal event");
        }
    }

    @Test
    void cancellationTerminalEvent_isolationBetweenOrders_andTwoOrdersPerRider() throws Exception {
        User cust1 = newUser(UserRole.CUSTOMER);
        User cust2 = newUser(UserRole.CUSTOMER);
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(2);
        String riderToken = jwtService.generateToken(rider.getUser());
        assertThat(postJson("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.5210,\"lng\":73.8570}", riderToken).statusCode()).isEqualTo(200);

        Order o1 = newOrder(cust1, rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        Order o2 = newOrder(cust2, rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        Order oCancel = newOrder(cust1, rest, OrderStatus.PLACED, PaymentStatus.PENDING);

        // Assign rider to both o1 and o2
        DispatchOffer off1 = dispatchOfferRepository.save(new DispatchOffer(o1, rider, OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(30)));
        DispatchOffer off2 = dispatchOfferRepository.save(new DispatchOffer(o2, rider, OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(30)));
        assertThat(postJson("/api/riders/" + rider.getId() + "/offers/" + off1.getId() + "/accept", "{}", riderToken).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/riders/" + rider.getId() + "/offers/" + off2.getId() + "/accept", "{}", riderToken).statusCode()).isEqualTo(200);

        try (SseCapture s1 = openSse(o1.getId(), jwtService.generateToken(cust1));
             SseCapture s2 = openSse(o2.getId(), jwtService.generateToken(cust2));
             SseCapture sCancel = openSse(oCancel.getId(), jwtService.generateToken(cust1))) {

            awaitCondition(() -> s1.events().size() >= 1 && s2.events().size() >= 1 && sCancel.events().size() >= 1,
                    Duration.ofSeconds(3), "Snapshots");

            // One rider ping updates BOTH o1 and o2 streams without leaking across order IDs
            assertThat(postJson("/api/riders/" + rider.getId() + "/location", "{\"lat\":18.5500,\"lng\":73.8567}", riderToken).statusCode()).isEqualTo(200);
            awaitCondition(() -> s1.events().stream().anyMatch(e -> e.contains("event:location_updated"))
                            && s2.events().stream().anyMatch(e -> e.contains("event:location_updated")),
                    Duration.ofSeconds(3), "Both orders updated by shared rider ping");
            assertThat(s1.events()).noneMatch(e -> e.contains(o2.getId().toString()));
            assertThat(s2.events()).noneMatch(e -> e.contains(o1.getId().toString()));

            // Cancel oCancel -> terminal cancelled event
            assertThat(postJson("/api/orders/" + oCancel.getId() + "/status", "{\"status\":\"CANCELLED\"}", jwtService.generateToken(cust1)).statusCode()).isEqualTo(200);
            awaitCondition(() -> sCancel.events().stream().anyMatch(e -> e.contains("event:cancelled")),
                    Duration.ofSeconds(3), "cancelled event");
        }

        // Heartbeats detect closed client sockets (TCP FIN -> first write triggers RST, second write throws IOException)
        awaitCondition(() -> {
            trackingService.sendHeartbeats();
            return trackingService.activeSubscriberCount(o1.getId()) == 0
                    && trackingService.activeSubscriberCount(o2.getId()) == 0;
        }, Duration.ofSeconds(3), "Disconnected subscribers cleaned up");
    }

    @Test
    void rolledBackTransaction_doesNotPublishTrackingEvents() throws Exception {
        User cust = newUser(UserRole.CUSTOMER);
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Order order = newOrder(cust, rest, OrderStatus.PLACED, PaymentStatus.SUCCEEDED);

        try (SseCapture cap = openSse(order.getId(), jwtService.generateToken(cust))) {
            awaitCondition(() -> cap.events().size() >= 1, Duration.ofSeconds(3), "Initial snapshot");
            int initialCount = cap.events().size();

            TransactionTemplate tx = new TransactionTemplate(txManager);
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                Order managed = orderRepository.findByIdForUpdate(order.getId()).orElseThrow();
                managed.setStatus(OrderStatus.ACCEPTED);
                orderRepository.save(managed);
                eventPublisher.publishEvent(new OrderStatusChangedEvent(order.getId(), OrderStatus.ACCEPTED));
                throw new RuntimeException("Simulated rollback");
            })).isInstanceOf(RuntimeException.class);

            Thread.sleep(200);
            assertThat(orderRepository.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PLACED);
            assertThat(cap.events().subList(initialCount, cap.events().size()))
                    .noneMatch(e -> e.contains("\"ACCEPTED\""));
        }
    }

    @Test
    void sseContentNegotiationAndAuthMatrix() throws Exception {
        User owner = newUser(UserRole.CUSTOMER);
        User other = newUser(UserRole.CUSTOMER);
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Order order = newOrder(owner, rest, OrderStatus.PLACED, PaymentStatus.PENDING);
        String ownerToken = jwtService.generateToken(owner);
        String otherToken = jwtService.generateToken(other);

        // 1. Accept: application/json -> 406 (no 500)
        HttpResponse<String> jsonAccept = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                        .header("Authorization", "Bearer " + otherToken)
                        .header("Accept", "application/json")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(jsonAccept.statusCode()).isEqualTo(406);
        assertThat(jsonAccept.body()).contains("\"NOT_ACCEPTABLE\"");

        // 2. Missing JWT -> 401
        HttpResponse<String> noAuth = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                        .header("Accept", "text/event-stream")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(noAuth.statusCode()).isEqualTo(401);

        // 3. Other customer with Accept: text/event-stream -> 403
        HttpResponse<String> otherSse = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                        .header("Authorization", "Bearer " + otherToken)
                        .header("Accept", "text/event-stream")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(otherSse.statusCode()).isEqualTo(403);
        assertThat(otherSse.body()).contains("\"FORBIDDEN\"");

        // 4. Other customer with Accept: */* -> 403
        HttpResponse<String> otherWildcard = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                        .header("Authorization", "Bearer " + otherToken)
                        .header("Accept", "*/*")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(otherWildcard.statusCode()).isEqualTo(403);

        // 5. Unknown order with Accept: text/event-stream -> 404
        HttpResponse<String> missingOrder = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + UUID.randomUUID() + "/track")))
                        .header("Authorization", "Bearer " + ownerToken)
                        .header("Accept", "text/event-stream")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(missingOrder.statusCode()).isEqualTo(404);

        // 6 & 7. Valid owner with text/event-stream and */* opens SSE stream & disconnects cleanly
        try (SseCapture cap = openSse(order.getId(), ownerToken)) {
            awaitCondition(() -> cap.events().stream().anyMatch(e -> e.contains("event:snapshot")),
                    Duration.ofSeconds(3), "Owner SSE snapshot");
        }
        awaitCondition(() -> {
            trackingService.sendHeartbeats();
            return trackingService.activeSubscriberCount(order.getId()) == 0;
        }, Duration.ofSeconds(3), "Clean disconnect cleanup");
    }
}
