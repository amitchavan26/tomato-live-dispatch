package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.dispatch.DispatchOffer;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.OfferStatus;
import com.example.tomato.order.*;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderRepository;
import com.example.tomato.rider.UpdateLocationRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "dispatch.consumer.enabled=false",
                "dispatch.expiration-poll-ms=60000",
                "dispatch.recovery-poll-ms=60000",
                "ai.enabled=false"
        }
)
class SupportIntegrationTest extends AbstractIntegrationTest {

    @LocalServerPort int port;
    @Autowired UserRepository userRepository;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired OrderStatusHistoryRepository historyRepository;
    @Autowired DispatchOfferRepository dispatchOfferRepository;
    @Autowired RiderLocationService locationService;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JwtService jwtService;
    @Autowired ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void setUp() {
        locationService.setClock(Clock.systemUTC());
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushDb();
    }

    @Test
    void supportsAllLifecycleStatesAndDelayReasonsInFactualFallbackMode() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User customer = userRepository.save(new User("scust-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.CUSTOMER));
        User restUser = userRepository.save(new User("srest-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RESTAURANT));
        Restaurant rest = new Restaurant(restUser, "Support Rest");
        rest.setLatitude(18.5204);
        rest.setLongitude(73.8567);
        rest = restaurantRepository.save(rest);

        User riderUser = userRepository.save(new User("srider-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RIDER));
        Rider rider = riderRepository.save(new Rider(riderUser, 2));
        String token = jwtService.generateToken(customer);

        // 1. PLACED with pending payment
        Order order = createOrder(customer, rest, OrderStatus.PLACED, PaymentStatus.PENDING, null, "k1-" + suffix);
        JsonNode placed = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(placed.get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(placed.get("status").asText()).isEqualTo("PLACED");
        assertThat(placed.get("delay_reason").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(placed.get("eta_minutes").isNull()).isTrue();

        // 2. ACCEPTED
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.setStatus(OrderStatus.ACCEPTED);
        order = orderRepository.save(order);
        JsonNode accepted = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(accepted.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(accepted.get("delay_reason").asText()).isEqualTo("ON_TIME");
        assertThat(accepted.get("eta_minutes").isNull()).isTrue();

        // 3. READY without rider and no online riders
        order.setStatus(OrderStatus.READY);
        order = orderRepository.save(order);
        JsonNode readyNoRider = askSuccess(token, order.getId(), "Why is my order late?");
        assertThat(readyNoRider.get("status").asText()).isEqualTo("READY");
        assertThat(readyNoRider.get("delay_reason").asText()).isEqualTo("NO_AVAILABLE_RIDER");

        // 4. READY with active pending offer
        DispatchOffer offer = dispatchOfferRepository.save(
                new DispatchOffer(order, rider, OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(25)));
        JsonNode readyPendingOffer = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(readyPendingOffer.get("delay_reason").asText()).isEqualTo("WAITING_FOR_RIDER_ACCEPTANCE");

        // 5. READY with assigned rider (missing Redis location -> offline)
        offer.setStatus(OfferStatus.ACCEPTED);
        dispatchOfferRepository.save(offer);
        order.setRider(rider);
        order = orderRepository.save(order);
        JsonNode readyOffline = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(readyOffline.get("delay_reason").asText()).isEqualTo("RIDER_OFFLINE");
        assertThat(readyOffline.get("eta_minutes").isNull()).isTrue();

        // 6. READY with online rider -> valid ETA and factual assignment wording
        String riderToken = jwtService.generateToken(riderUser);
        HttpRequest locReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/riders/" + rider.getId() + "/location"))
                .header("Authorization", "Bearer " + riderToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"lat\":18.5150,\"lng\":73.8500}"))
                .build();
        assertThat(http.send(locReq, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        JsonNode readyOnline = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(readyOnline.get("delay_reason").asText()).isEqualTo("ON_TIME");
        assertThat(readyOnline.get("eta_minutes").asInt()).isPositive();
        assertThat(readyOnline.get("answer").asText()).contains("assigned for pickup");
        assertThat(readyOnline.get("answer").asText().toLowerCase()).doesNotContain("heading");

        // 7. PICKED_UP with online rider -> valid ETA
        order.setStatus(OrderStatus.PICKED_UP);
        order = orderRepository.save(order);
        JsonNode pickedUp = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(pickedUp.get("status").asText()).isEqualTo("PICKED_UP");
        assertThat(pickedUp.get("eta_minutes").asInt()).isPositive();

        // 8. DELIVERED -> ETA 0, no invented future ETA
        order.setStatus(OrderStatus.DELIVERED);
        order = orderRepository.save(order);
        JsonNode delivered = askSuccess(token, order.getId(), "Where is my order?");
        assertThat(delivered.get("status").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.get("delay_reason").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.get("eta_minutes").asInt()).isZero();

        // 9. CANCELLED without recorded reason -> states reason not recorded; with recorded reason -> includes it
        Order cancelledOrder = createOrder(customer, rest, OrderStatus.CANCELLED, PaymentStatus.PENDING, null, "k2-" + suffix);
        JsonNode cancelled = askSuccess(token, cancelledOrder.getId(), "Why is my order cancelled?");
        assertThat(cancelled.get("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.get("delay_reason").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.get("eta_minutes").isNull()).isTrue();
        assertThat(cancelled.get("answer").asText()).contains("A cancellation reason was not recorded");

        historyRepository.save(new OrderStatusHistory(
                cancelledOrder, OrderStatus.PLACED, OrderStatus.CANCELLED, restUser,
                "because the restaurant was unable to fulfil the order"));
        JsonNode cancelledWithReason = askSuccess(token, cancelledOrder.getId(), "Why is my order cancelled?");
        assertThat(cancelledWithReason.get("answer").asText())
                .contains("because the restaurant was unable to fulfil the order");
    }

    @Test
    void handlesUnrelatedQuestionsMissingCoordinatesAndSecurityConstraints() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User owner = userRepository.save(new User("owner-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.CUSTOMER));
        User other = userRepository.save(new User("other-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.CUSTOMER));
        User admin = userRepository.save(new User("admin-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.ADMIN));
        User restUser = userRepository.save(new User("srest2-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RESTAURANT));
        Restaurant rest = restaurantRepository.save(new Restaurant(restUser, "No Coords Rest"));

        Order order = new Order(owner, rest, new BigDecimal("120.00"), "k3-" + suffix);
        order.setStatus(OrderStatus.READY);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order = orderRepository.save(order);

        String ownerToken = jwtService.generateToken(owner);
        String otherToken = jwtService.generateToken(other);
        String adminToken = jwtService.generateToken(admin);

        // Missing location/coordinates -> UNKNOWN & null ETA
        JsonNode unrelated = askSuccess(ownerToken, order.getId(), "What is the weather like today?");
        assertThat(unrelated.get("answer").asText()).contains("Tomato Live order");
        assertThat(unrelated.get("delay_reason").asText()).isEqualTo("UNKNOWN");
        assertThat(unrelated.get("eta_minutes").isNull()).isTrue();

        // 401 unauthenticated
        assertThat(sendRaw(null, "{\"order_id\":\"" + order.getId() + "\",\"question\":\"Where?\"}").statusCode())
                .isEqualTo(401);

        // 403 unrelated customer
        assertThat(sendRaw(otherToken, "{\"order_id\":\"" + order.getId() + "\",\"question\":\"Where?\"}").statusCode())
                .isEqualTo(403);

        // 404 unknown order
        assertThat(sendRaw(ownerToken, "{\"order_id\":\"" + UUID.randomUUID() + "\",\"question\":\"Where?\"}").statusCode())
                .isEqualTo(404);

        // 400 validation errors: blank question, overly long question, malformed UUID
        assertThat(sendRaw(ownerToken, "{\"order_id\":\"" + order.getId() + "\",\"question\":\"   \"}").statusCode())
                .isEqualTo(400);
        String longQuestion = "a".repeat(501);
        assertThat(sendRaw(ownerToken, objectMapper.writeValueAsString(Map.of(
                "order_id", order.getId().toString(),
                "question", longQuestion
        ))).statusCode()).isEqualTo(400);
        assertThat(sendRaw(ownerToken, "{\"order_id\":\"not-a-uuid\",\"question\":\"Where?\"}").statusCode())
                .isEqualTo(400);

        // Admin ops endpoint access check
        HttpResponse<String> customerOps = getOps(ownerToken, order.getId());
        assertThat(customerOps.statusCode()).isEqualTo(403);
        HttpResponse<String> adminOps = getOps(adminToken, order.getId());
        assertThat(adminOps.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(adminOps.body()).get("order_id").asText())
                .isEqualTo(order.getId().toString());
    }

    private JsonNode askSuccess(String token, UUID orderId, String question) throws Exception {
        HttpResponse<String> resp = sendRaw(token, objectMapper.writeValueAsString(Map.of(
                "order_id", orderId.toString(),
                "question", question
        )));
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readTree(resp.body());
    }

    private HttpResponse<String> sendRaw(String token, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/support/ask"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getOps(String token, UUID orderId) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/support/ops/orders/" + orderId + "/delay"))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private Order createOrder(
            User customer, Restaurant rest, OrderStatus status, PaymentStatus paymentStatus, Rider rider, String key) {
        Order order = new Order(customer, rest, new BigDecimal("250.00"), key);
        order.setStatus(status);
        order.setPaymentStatus(paymentStatus);
        order.setRider(rider);
        order.setCustomerLatitude(18.5300);
        order.setCustomerLongitude(73.8600);
        return orderRepository.save(order);
    }
}
