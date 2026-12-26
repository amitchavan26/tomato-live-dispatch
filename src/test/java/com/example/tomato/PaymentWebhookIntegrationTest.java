package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.order.*;
import com.example.tomato.payment.PaymentEventRepository;
import com.example.tomato.payment.WebhookSignatureVerifier;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class PaymentWebhookIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    WebApplicationContext wac;

    @Autowired
    UserRepository userRepository;

    @Autowired
    RestaurantRepository restaurantRepository;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    PaymentEventRepository paymentEventRepository;

    @Autowired
    WebhookSignatureVerifier signatureVerifier;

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
    }

    private Order createPlacedOrder(String total) {
        User customer = userRepository.save(new User(
                "cust-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.CUSTOMER));
        User restOwner = userRepository.save(new User(
                "rest-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.RESTAURANT));
        Restaurant restaurant = new Restaurant(restOwner, "Rest");
        restaurant.setLatitude(18.52);
        restaurant.setLongitude(73.85);
        restaurant = restaurantRepository.save(restaurant);

        Order order = new Order(customer, restaurant, new BigDecimal(total), "idem-" + UUID.randomUUID());
        order.setCustomerLatitude(18.53);
        order.setCustomerLongitude(73.86);
        return orderRepository.save(order);
    }

    private String webhookBody(String eventId, UUID orderId, String amount) {
        return """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(eventId, orderId, amount).trim();
    }

    private String sign(long timestamp, String body) {
        byte[] mac = signatureVerifier.computeHmacSha256(timestamp, body.getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac);
    }

    @Test
    void validWebhook_marksPaymentSucceeded_andAllowsRestaurantAccept() throws Exception {
        Order order = createPlacedOrder("299.00");
        String eventId = "evt_" + UUID.randomUUID();
        String body = webhookBody(eventId, order.getId(), "299.00");
        String sig = sign(Instant.now().getEpochSecond(), body);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.event_id").value(eventId))
                .andExpect(jsonPath("$.order_id").value(order.getId().toString()));

        Order updated = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(updated.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(updated.getStatus()).isEqualTo(OrderStatus.PLACED); // does not auto-accept

        // Restaurant can now accept
        String restToken = jwtService.generateToken(order.getRestaurant().getUser());
        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    @Test
    void invalidMissingMalformedExpiredFutureAndTamperedSignatures_rejectedWithoutChangingOrder() throws Exception {
        Order order = createPlacedOrder("150.00");
        String body = webhookBody("evt_" + UUID.randomUUID(), order.getId(), "150.00");
        long now = Instant.now().getEpochSecond();

        // Missing X-Signature
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // Malformed X-Signature
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "invalid-format")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());

        // Invalid signature hex
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + now + ",v1=" + "0".repeat(64))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());

        // Modified body after signing
        String validSig = sign(now, body);
        String tamperedBody = webhookBody("evt_" + UUID.randomUUID(), order.getId(), "1.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tamperedBody))
                .andExpect(status().isUnauthorized());

        // Expired timestamp (older than 300s)
        long expiredTs = now - 600;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(expiredTs, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());

        // Future timestamp outside tolerance
        long futureTs = now + 600;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(futureTs, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void replayAndConflictingEventId_handledCorrectly() throws Exception {
        Order order1 = createPlacedOrder("200.00");
        Order order2 = createPlacedOrder("200.00");
        String eventId = "evt_replay_" + UUID.randomUUID();
        String body1 = webhookBody(eventId, order1.getId(), "200.00");
        long now = Instant.now().getEpochSecond();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(now, body1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        // Identical replay -> 409 CONFLICT (rejected)
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(now, body1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // Conflicting reuse of same event ID for order2 -> 409 CONFLICT
        String conflictingBody = webhookBody(eventId, order2.getId(), "200.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(now, conflictingBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictingBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(orderRepository.findById(order2.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void concurrentDuplicateWebhookDelivery_recordsSingleEvent() throws Exception {
        Order order = createPlacedOrder("320.00");
        String eventId = "evt_conc_" + UUID.randomUUID();
        String body = webhookBody(eventId, order.getId(), "320.00");
        String sig = sign(Instant.now().getEpochSecond(), body);

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(post("/api/payments/webhook")
                                .header("X-Signature", sig)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andReturn().getResponse().getStatus();
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        int okCount = 0;
        int conflictCount = 0;
        for (Future<Integer> f : futures) {
            int code = f.get(10, TimeUnit.SECONDS);
            if (code == 200) okCount++;
            else if (code == 409) conflictCount++;
        }
        pool.shutdown();

        assertThat(okCount).isEqualTo(1);
        assertThat(conflictCount).isEqualTo(threads - 1);
        assertThat(paymentEventRepository.findByEventId(eventId)).isPresent();
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.SUCCEEDED);
    }

    @Test
    void wrongAmount_unknownOrder_andCancelledOrder_rejectedWithoutChangingState() throws Exception {
        Order order = createPlacedOrder("299.00");
        long now = Instant.now().getEpochSecond();

        // Wrong amount
        String wrongAmountBody = webhookBody("evt_amt_" + UUID.randomUUID(), order.getId(), "199.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(now, wrongAmountBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(wrongAmountBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);

        // Unknown order ID
        String unknownOrderBody = webhookBody("evt_unk_" + UUID.randomUUID(), UUID.randomUUID(), "299.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(now, unknownOrderBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unknownOrderBody))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        // Cancelled order
        order.setStatus(OrderStatus.CANCELLED);
        orderRepository.save(order);

        String cancelledBody = webhookBody("evt_can_" + UUID.randomUUID(), order.getId(), "299.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(now, cancelledBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cancelledBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void deterministicInteroperabilitySignatureFixture_matchesPythonHmacSha256() {
        String rawJson = "{\"id\":\"evt_interop_001\",\"type\":\"payment.succeeded\","
                + "\"data\":{\"order_id\":\"11111111-1111-1111-1111-111111111111\",\"amount\":250}}";
        byte[] rawBytes = rawJson.getBytes(StandardCharsets.UTF_8);
        java.time.Clock fixedClock = java.time.Clock.fixed(
                Instant.ofEpochSecond(1766700000L), java.time.ZoneOffset.UTC);
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier("whsec_aiopen_r2_test", 300L, fixedClock);
        String header = "t=1766700000,v1=fa630868637cc15668cce41ce8d453976b29cf210fc200a7c20e6f53ed364512";

        verifier.verify(header, rawBytes);
    }
}
