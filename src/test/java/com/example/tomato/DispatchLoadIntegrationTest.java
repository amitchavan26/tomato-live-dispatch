package com.example.tomato;

import com.example.tomato.dispatch.DispatchOffer;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.OfferStatus;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderRepository;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.payment.WebhookSignatureVerifier;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderRepository;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "dispatch.no-rider-backoff-ms=300",
                "dispatch.recovery-poll-ms=500",
                "dispatch.recovery-grace-ms=300",
                "dispatch.expiration-poll-ms=500"
        }
)
@TestPropertySource(properties = "eval.mode=true")
class DispatchLoadIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(DispatchLoadIntegrationTest.class);

    @LocalServerPort
    int port;

    @Autowired ObjectMapper objectMapper;
    @Autowired WebhookSignatureVerifier signatureVerifier;
    @Autowired OrderRepository orderRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired DispatchOfferRepository dispatchOfferRepository;
    @Autowired StringRedisTemplate redisTemplate;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpResponse<String> postJson(String path, String json, String token, Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Content-Type", "application/json");
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(b::header);
        }
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void endToEndLoadTest_10Riders_25Orders_capacity2_zeroDoubleAssignmentOrCapacityViolation() throws Exception {
        redisTemplate.delete(List.of(RiderLocationService.GEO_KEY, RiderLocationService.LAST_SEEN_KEY));

        // 1. Seed 10 riders (capacity 2), 2 restaurants, 5 customers via /api/eval/actors
        HttpResponse<String> evalResp = postJson(
                "/api/eval/actors",
                "{\"riders\":10,\"restaurants\":2,\"customers\":5,\"near\":{\"lat\":18.5204,\"lng\":73.8567},\"rider_capacity\":2}",
                null, null);
        assertThat(evalResp.statusCode()).isEqualTo(200);
        JsonNode actors = objectMapper.readTree(evalResp.body());

        record Actor(UUID id, String token) {}
        List<Actor> riders = new ArrayList<>();
        for (JsonNode n : actors.get("riders")) {
            riders.add(new Actor(UUID.fromString(n.get("id").asText()), n.get("token").asText()));
        }
        List<Actor> restaurants = new ArrayList<>();
        for (JsonNode n : actors.get("restaurants")) {
            restaurants.add(new Actor(UUID.fromString(n.get("id").asText()), n.get("token").asText()));
        }
        List<Actor> customers = new ArrayList<>();
        for (JsonNode n : actors.get("customers")) {
            customers.add(new Actor(UUID.fromString(n.get("id").asText()), n.get("token").asText()));
        }

        AtomicInteger httpFailures = new AtomicInteger();

        // 2. All 10 riders send location pings near (18.5204, 73.8567)
        for (int i = 0; i < riders.size(); i++) {
            Actor r = riders.get(i);
            double lat = 18.5204 + (i * 0.0005);
            double lng = 73.8567 + (i * 0.0005);
            HttpResponse<String> locResp = postJson(
                    "/api/riders/" + r.id() + "/location",
                    "{\"lat\":" + lat + ",\"lng\":" + lng + "}",
                    r.token(), null);
            if (locResp.statusCode() != 200) httpFailures.incrementAndGet();
        }

        // 3. Create 25 orders, pay via signed webhook, accept, and mark READY
        int totalOrders = 25;
        List<UUID> orderIds = new ArrayList<>();
        Map<UUID, Actor> orderRestaurant = new ConcurrentHashMap<>();
        Map<UUID, Long> readyTimeMs = new ConcurrentHashMap<>();
        Set<UUID> deliveredOrders = ConcurrentHashMap.newKeySet();

        for (int i = 0; i < totalOrders; i++) {
            Actor cust = customers.get(i % customers.size());
            Actor rest = restaurants.get(i % restaurants.size());

            HttpResponse<String> createResp = postJson(
                    "/api/orders",
                    "{\"restaurant_id\":\"" + rest.id() + "\",\"total\":249.00,\"delivery_lat\":18.5300,\"delivery_lng\":73.8600}",
                    cust.token(),
                    Map.of("Idempotency-Key", "load-" + i + "-" + UUID.randomUUID()));
            if (createResp.statusCode() != 201) {
                httpFailures.incrementAndGet();
                continue;
            }
            UUID orderId = UUID.fromString(objectMapper.readTree(createResp.body()).get("id").asText());
            orderIds.add(orderId);
            orderRestaurant.put(orderId, rest);

            // Signed payment webhook
            String webhookPayload = "{\"id\":\"evt_load_" + i + "_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":249.00}}";
            long ts = Instant.now().getEpochSecond();
            String sig = "t=" + ts + ",v1=" + HexFormat.of().formatHex(
                    signatureVerifier.computeHmacSha256(ts, webhookPayload.getBytes(StandardCharsets.UTF_8)));
            HttpResponse<String> payResp = postJson("/api/payments/webhook", webhookPayload, null, Map.of("X-Signature", sig));
            if (payResp.statusCode() != 200) httpFailures.incrementAndGet();

            // ACCEPTED -> READY
            HttpResponse<String> accResp = postJson("/api/orders/" + orderId + "/status", "{\"status\":\"ACCEPTED\"}", rest.token(), null);
            if (accResp.statusCode() != 200) httpFailures.incrementAndGet();

            readyTimeMs.put(orderId, System.currentTimeMillis());
            HttpResponse<String> rdyResp = postJson("/api/orders/" + orderId + "/status", "{\"status\":\"READY\"}", rest.token(), null);
            if (rdyResp.statusCode() != 200) httpFailures.incrementAndGet();
        }

        assertThat(orderIds).hasSize(totalOrders);

        // 4. Rider loop: poll offers, accept, pick up, deliver, and keep refreshing locations until all 25 delivered
        Map<UUID, Long> firstOfferLatencyMs = new ConcurrentHashMap<>();
        long deadline = System.currentTimeMillis() + 30_000;
        AtomicInteger maxObservedActiveOrders = new AtomicInteger(0);

        while (deliveredOrders.size() < totalOrders && System.currentTimeMillis() < deadline) {
            for (int i = 0; i < riders.size(); i++) {
                Actor r = riders.get(i);
                HttpResponse<String> offersResp = get("/api/riders/" + r.id() + "/offers", r.token());
                if (offersResp.statusCode() != 200) {
                    httpFailures.incrementAndGet();
                    continue;
                }
                JsonNode offers = objectMapper.readTree(offersResp.body()).get("offers");
                for (JsonNode offerNode : offers) {
                    UUID offerId = UUID.fromString(offerNode.get("offer_id").asText());
                    UUID orderId = UUID.fromString(offerNode.get("order_id").asText());

                    firstOfferLatencyMs.putIfAbsent(orderId,
                            System.currentTimeMillis() - readyTimeMs.getOrDefault(orderId, System.currentTimeMillis()));

                    HttpResponse<String> acceptResp = postJson(
                            "/api/riders/" + r.id() + "/offers/" + offerId + "/accept", "{}", r.token(), null);
                    if (acceptResp.statusCode() != 200) {
                        httpFailures.incrementAndGet();
                        continue;
                    }

                    Rider dbRider = riderRepository.findById(r.id()).orElseThrow();
                    maxObservedActiveOrders.accumulateAndGet(dbRider.getActiveOrders(), Math::max);
                    assertThat(dbRider.getActiveOrders()).isLessThanOrEqualTo(dbRider.getCapacity());

                    HttpResponse<String> pickResp = postJson(
                            "/api/orders/" + orderId + "/status", "{\"status\":\"PICKED_UP\"}", r.token(), null);
                    if (pickResp.statusCode() != 200) httpFailures.incrementAndGet();

                    HttpResponse<String> delResp = postJson(
                            "/api/orders/" + orderId + "/status", "{\"status\":\"DELIVERED\"}", r.token(), null);
                    if (delResp.statusCode() != 200) {
                        httpFailures.incrementAndGet();
                    } else {
                        deliveredOrders.add(orderId);
                    }
                }
            }
            if (deliveredOrders.size() < totalOrders) {
                Thread.sleep(100);
            }
        }

        // 5. Verify invariants & compute metrics
        List<Order> dbOrders = orderRepository.findAllById(orderIds);
        long assignedCount = dbOrders.stream().filter(o -> o.getRider() != null).count();
        long deliveredCount = dbOrders.stream().filter(o -> o.getStatus() == OrderStatus.DELIVERED).count();

        int duplicateAssignments = 0;
        for (UUID oid : orderIds) {
            long acceptedOffers = dispatchOfferRepository.findByOrder(orderRepository.getReferenceById(oid))
                    .stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();
            if (acceptedOffers > 1) {
                duplicateAssignments++;
            }
        }

        int capacityViolations = 0;
        for (Actor r : riders) {
            Rider dbRider = riderRepository.findById(r.id()).orElseThrow();
            if (dbRider.getActiveOrders() < 0 || dbRider.getActiveOrders() > dbRider.getCapacity()) {
                capacityViolations++;
            }
        }

        long expiredOffers = dispatchOfferRepository.findByStatus(OfferStatus.EXPIRED).size();
        double avgLatencyMs = firstOfferLatencyMs.values().stream().mapToLong(Long::longValue).average().orElse(0);
        long maxLatencyMs = firstOfferLatencyMs.values().stream().mapToLong(Long::longValue).max().orElse(0);

        log.info("LOAD TEST RESULTS: created={}, assigned={}, delivered={}, avgReadyToOfferMs={}, maxReadyToOfferMs={}, duplicateAssignments={}, capacityViolations={}, maxObservedActiveOrders={}, expiredOffers={}, httpFailures={}",
                orderIds.size(), assignedCount, deliveredCount,
                String.format("%.1f", avgLatencyMs), maxLatencyMs,
                duplicateAssignments, capacityViolations, maxObservedActiveOrders.get(),
                expiredOffers, httpFailures.get());

        assertThat(httpFailures.get()).isZero();
        assertThat(assignedCount).isEqualTo(totalOrders);
        assertThat(deliveredCount).isEqualTo(totalOrders);
        assertThat(duplicateAssignments).isZero();
        assertThat(capacityViolations).isZero();
    }
}
