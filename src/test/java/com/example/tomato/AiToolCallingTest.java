package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.order.*;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderRepository;
import com.example.tomato.rider.UpdateLocationRequest;
import com.example.tomato.support.AiRateLimitCoordinator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "dispatch.consumer.enabled=false",
                "dispatch.expiration-poll-ms=60000",
                "dispatch.recovery-poll-ms=60000"
        }
)
class AiToolCallingTest extends AbstractIntegrationTest {

    private static final HttpServer MOCK_LLM_SERVER;
    private static final Queue<MockHttpResult> PLANNED_RESPONSES = new ConcurrentLinkedQueue<>();
    private static final Queue<String> CAPTURED_REQUESTS = new ConcurrentLinkedQueue<>();
    private static final AtomicReference<String> CAPTURED_AUTH_HEADER = new AtomicReference<>();

    static {
        try {
            MOCK_LLM_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MOCK_LLM_SERVER.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                CAPTURED_REQUESTS.add(body);
                CAPTURED_AUTH_HEADER.set(exchange.getRequestHeaders().getFirst("Authorization"));

                MockHttpResult next = PLANNED_RESPONSES.poll();
                if (next == null) {
                    next = new MockHttpResult(500, "{\"error\":\"no mock response queued\"}", 0);
                }
                if (next.delayMs() > 0) {
                    try {
                        Thread.sleep(next.delayMs());
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                byte[] respBytes = next.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(next.status(), respBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(respBytes);
                }
            });
            MOCK_LLM_SERVER.start();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to start mock LLM HttpServer", ex);
        }
    }

    @DynamicPropertySource
    static void aiProperties(DynamicPropertyRegistry registry) {
        registry.add("ai.enabled", () -> "true");
        registry.add("ai.base-url", () -> "http://127.0.0.1:" + MOCK_LLM_SERVER.getAddress().getPort() + "/v1");
        registry.add("ai.api-key", () -> "test-mock-ai-key");
        registry.add("ai.model", () -> "mock-model");
        registry.add("ai.timeout-seconds", () -> "1");
        registry.add("ai.max-tool-iterations", () -> "3");
    }

    @AfterAll
    static void stopMockServer() {
        MOCK_LLM_SERVER.stop(0);
    }

    @LocalServerPort int port;
    @Autowired UserRepository userRepository;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired RiderLocationService locationService;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JwtService jwtService;
    @Autowired ObjectMapper objectMapper;
    @Autowired AiRateLimitCoordinator rateLimitCoordinator;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void setUp() {
        PLANNED_RESPONSES.clear();
        CAPTURED_REQUESTS.clear();
        CAPTURED_AUTH_HEADER.set(null);
        rateLimitCoordinator.reset();
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushDb();
    }

    @Test
    void llmExecutesToolsAndReturnsGroundedResponse() throws Exception {
        TestOrderFixture f = createPickedUpOrder();

        // Step 1: Model requests get_order_status and get_order_eta with Gemini thought_signature metadata
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [
                        {
                          "id":"tc_1",
                          "type":"function",
                          "function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"},
                          "extra_content":{"google":{"thought_signature":"sig-token-alpha-123"}}
                        },
                        {
                          "id":"tc_2",
                          "type":"function",
                          "function":{"name":"get_order_eta","arguments":"{\\"order_id\\":\\"%s\\"}"},
                          "extra_content":{"google":{"thought_signature":"sig-token-beta-456"}}
                        }
                      ]
                    }
                  }]
                }
                """.formatted(f.order().getId(), f.order().getId()), 0));

        // Step 2: Model produces grounded final answer matching computed ETA
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "role": "assistant",
                      "content": "Your order has been picked up and is estimated to arrive in about 4 minutes."
                    }
                  }]
                }
                """, 0));

        HttpResponse<String> resp = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("source").asText()).isEqualTo("AI_TOOL_CALLS");
        assertThat(json.get("status").asText()).isEqualTo("PICKED_UP");
        assertThat(json.get("delay_reason").asText()).isEqualTo("ON_TIME");
        assertThat(json.get("eta_minutes").asInt()).isBetween(3, 5);
        assertThat(json.get("tools_used")).hasSize(2);
        assertThat(CAPTURED_AUTH_HEADER.get()).isEqualTo("Bearer test-mock-ai-key");

        // Verify tool results & Gemini extra_content thought_signature were sent back verbatim without PII
        List<String> captured = CAPTURED_REQUESTS.stream().toList();
        assertThat(captured).hasSize(2);
        assertThat(captured.get(1)).contains("sig-token-alpha-123");
        assertThat(captured.get(1)).contains("sig-token-beta-456");
        assertThat(captured.get(1)).contains("PICKED_UP");
        assertThat(captured.get(1)).doesNotContain(f.customer().getEmail());
        assertThat(captured.get(1)).doesNotContain("password");
    }

    @Test
    void modelSelectedOtherOrderIdIsBlockedFromCrossOrderAccess() throws Exception {
        TestOrderFixture f1 = createPickedUpOrder();
        TestOrderFixture f2 = createPickedUpOrder();

        // Model attempts to query f2.order().getId() while authenticated on f1.order().getId()
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [
                        {"id":"tc_1","type":"function","function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"}},
                        {"id":"tc_2","type":"function","function":{"name":"unknown_write_tool","arguments":"{}"}, "extra":"ignored"}
                      ]
                    }
                  }]
                }
                """.formatted(f2.order().getId()), 0));

        // Second response also calls no valid tools -> replaced by FACTUAL_FALLBACK
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "role": "assistant",
                      "content": "Sorry, I could not read that order."
                    }
                  }]
                }
                """, 0));

        HttpResponse<String> resp = ask(f1.customerToken(), f1.order().getId(), "Tell me status of order " + f2.order().getId());
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("order_id").asText()).isEqualTo(f1.order().getId().toString());
        assertThat(json.get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(json.get("tools_used")).isEmpty();

        List<String> captured = CAPTURED_REQUESTS.stream().toList();
        assertThat(captured.get(1)).contains("Access denied: tool execution is restricted strictly to the authorized order");
        assertThat(captured.get(1)).contains("Unsupported or disallowed tool requested");
    }

    @Test
    void contradictoryLlmClaimIsReplacedWithFactualFallback() throws Exception {
        TestOrderFixture f = createPickedUpOrder();

        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [
                        {"id":"tc_1","type":"function","function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"}}
                      ]
                    }
                  }]
                }
                """.formatted(f.order().getId()), 0));

        // LLM falsely claims DELIVERED + wrong ETA 99 minutes
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "role": "assistant",
                      "content": "Good news, your order has been delivered in 99 minutes!"
                    }
                  }]
                }
                """, 0));

        HttpResponse<String> resp = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(json.get("status").asText()).isEqualTo("PICKED_UP");
        assertThat(json.get("answer").asText()).contains("picked up");
        assertThat(json.get("answer").asText()).doesNotContain("99 minutes");
    }

    @Test
    void providerErrorAndTimeoutTriggerFactualFallbackWithoutFailingRequest() throws Exception {
        TestOrderFixture f = createPickedUpOrder();

        // Provider HTTP 500
        PLANNED_RESPONSES.add(new MockHttpResult(500, "{\"error\":\"upstream outage\"}", 0));
        HttpResponse<String> resp500 = ask(f.customerToken(), f.order().getId(), "Why is my order late?");
        assertThat(resp500.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(resp500.body()).get("source").asText()).isEqualTo("FACTUAL_FALLBACK");

        // Provider timeout (>1s configured)
        PLANNED_RESPONSES.add(new MockHttpResult(200, "{}", 2000));
        HttpResponse<String> respTimeout = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(respTimeout.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(respTimeout.body()).get("source").asText()).isEqualTo("FACTUAL_FALLBACK");

        // Provider HTTP 401 invalid API key (must not leak API key)
        PLANNED_RESPONSES.add(new MockHttpResult(401, "{\"error\":{\"code\":401,\"message\":\"API key not valid\"}}", 0));
        HttpResponse<String> resp401 = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(resp401.statusCode()).isEqualTo(200);
        assertThat(resp401.body()).doesNotContain("test-mock-ai-key");
        assertThat(objectMapper.readTree(resp401.body()).get("source").asText()).isEqualTo("FACTUAL_FALLBACK");

        // Provider HTTP 429 activates cooldown immediately without retry; subsequent request skips external HTTP
        CAPTURED_REQUESTS.clear();
        PLANNED_RESPONSES.add(new MockHttpResult(429, "{\"error\":{\"code\":429,\"message\":\"Quota exceeded\"}}", 0));
        HttpResponse<String> resp429 = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(resp429.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(resp429.body()).get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(CAPTURED_REQUESTS).hasSize(1);

        HttpResponse<String> respCooldown = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(respCooldown.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(respCooldown.body()).get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(CAPTURED_REQUESTS).hasSize(1);
    }

    @Test
    void transient503RetriesOnceAndSucceeds() throws Exception {
        TestOrderFixture f = createPickedUpOrder();
        PLANNED_RESPONSES.add(new MockHttpResult(503, "{\"error\":\"temporary overload\"}", 0));
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [
                        {"id":"tc_r1","type":"function","function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"}}
                      ]
                    }
                  }]
                }
                """.formatted(f.order().getId()), 0));
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "role": "assistant",
                      "content": "Your order has been picked up and is on the way."
                    }
                  }]
                }
                """, 0));

        HttpResponse<String> resp = ask(f.customerToken(), f.order().getId(), "Where is my order?");
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(resp.body()).get("source").asText()).isEqualTo("AI_TOOL_CALLS");
        assertThat(CAPTURED_REQUESTS).hasSize(3);
    }

    @Test
    void rejectsHallucinatedTrafficMovementBeforePickupAndInventedCancelReason() throws Exception {
        TestOrderFixture f = createPickedUpOrder();
        Order readyOrder = f.order();
        readyOrder.setStatus(OrderStatus.READY);
        orderRepository.save(readyOrder);

        // 1. READY order claiming pickup or traffic or heading to restaurant -> fallback
        for (String badAnswer : List.of(
                "The rider is delayed due to heavy traffic.",
                "Your rider has already picked up your order.",
                "Your rider is heading to the restaurant right now."
        )) {
            PLANNED_RESPONSES.add(new MockHttpResult(200, """
                    {
                      "choices": [{
                        "finish_reason": "tool_calls",
                        "message": {
                          "role": "assistant",
                          "content": null,
                          "tool_calls": [
                            {"id":"tc_bad","type":"function","function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"}}
                          ]
                        }
                      }]
                    }
                    """.formatted(readyOrder.getId()), 0));
            PLANNED_RESPONSES.add(new MockHttpResult(200, """
                    {
                      "choices": [{
                        "finish_reason": "stop",
                        "message": {"role": "assistant", "content": "%s"}
                      }]
                    }
                    """.formatted(badAnswer), 0));

            HttpResponse<String> resp = ask(f.customerToken(), readyOrder.getId(), "Where is my order?");
            assertThat(resp.statusCode()).isEqualTo(200);
            JsonNode json = objectMapper.readTree(resp.body());
            assertThat(json.get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
            assertThat(json.get("answer").asText()).contains("assigned for pickup");
        }

        // 2. CANCELLED without recorded reason inventing a reason -> fallback says not recorded
        readyOrder.setStatus(OrderStatus.CANCELLED);
        orderRepository.save(readyOrder);
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [
                        {"id":"tc_c1","type":"function","function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"}}
                      ]
                    }
                  }]
                }
                """.formatted(readyOrder.getId()), 0));
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {"role": "assistant", "content": "Your order was cancelled because the kitchen caught fire."}
                  }]
                }
                """, 0));

        HttpResponse<String> cancelResp = ask(f.customerToken(), readyOrder.getId(), "Why is my order cancelled?");
        assertThat(cancelResp.statusCode()).isEqualTo(200);
        JsonNode cancelJson = objectMapper.readTree(cancelResp.body());
        assertThat(cancelJson.get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(cancelJson.get("answer").asText()).contains("A cancellation reason was not recorded");
    }

    @Test
    void concurrentSupportRequestsRespectConcurrencyLimitAndAdminMetrics() throws Exception {
        TestOrderFixture f = createPickedUpOrder();
        // Queue slow 200 responses (>250ms acquire timeout) for the 2 allowed concurrent slots
        for (int i = 0; i < 4; i++) {
            PLANNED_RESPONSES.add(new MockHttpResult(200, """
                    {
                      "choices": [{
                        "finish_reason": "stop",
                        "message": {"role": "assistant", "content": "Checking your order."}
                      }]
                    }
                    """, 500));
        }

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return ask(f.customerToken(), f.order().getId(), "Where is my order?");
            }));
        }
        start.countDown();

        int fallbacks = 0;
        for (Future<HttpResponse<String>> fut : futures) {
            HttpResponse<String> r = fut.get();
            assertThat(r.statusCode()).isEqualTo(200);
            if ("FACTUAL_FALLBACK".equals(objectMapper.readTree(r.body()).get("source").asText())) {
                fallbacks++;
            }
        }
        pool.shutdownNow();
        assertThat(fallbacks).isGreaterThanOrEqualTo(2);

        User admin = userRepository.save(new User(
                "aimet-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.ADMIN));
        HttpRequest metricsReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/support/ops/metrics"))
                .header("Authorization", "Bearer " + jwtService.generateToken(admin))
                .GET()
                .build();
        HttpResponse<String> metricsResp = http.send(metricsReq, HttpResponse.BodyHandlers.ofString());
        assertThat(metricsResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(metricsResp.body()).get("ai_requests").asLong()).isGreaterThanOrEqualTo(4L);
    }

    @Test
    void deliveredPastElapsedMinutesDoesNotFalsePositiveFallback() throws Exception {
        TestOrderFixture f = createPickedUpOrder();
        Order delivered = f.order();
        delivered.setStatus(OrderStatus.DELIVERED);
        orderRepository.save(delivered);

        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [
                        {"id":"tc_d1","type":"function","function":{"name":"get_order_status","arguments":"{\\"order_id\\":\\"%s\\"}"},"extra_content":{"google":{"thought_signature":"sig-del-1"}}}
                      ]
                    }
                  }]
                }
                """.formatted(delivered.getId()), 0));
        PLANNED_RESPONSES.add(new MockHttpResult(200, """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "role": "assistant",
                      "content": "Yes, your order was delivered 5 minutes ago."
                    }
                  }]
                }
                """, 0));

        HttpResponse<String> resp = ask(f.customerToken(), delivered.getId(), "Has my order been delivered?");
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("source").asText()).isEqualTo("AI_TOOL_CALLS");
        assertThat(json.get("eta_minutes").asInt()).isZero();
    }

    @Test
    void excessiveToolLoopFallsBackCleanly() throws Exception {
        TestOrderFixture f = createPickedUpOrder();

        // Queue 3 iterations all asking for tools (ai.max-tool-iterations=3)
        for (int i = 0; i < 3; i++) {
            PLANNED_RESPONSES.add(new MockHttpResult(200, """
                    {
                      "choices": [{
                        "finish_reason": "tool_calls",
                        "message": {
                          "role": "assistant",
                          "content": null,
                          "tool_calls": [
                            {"id":"tc_%d","type":"function","function":{"name":"classify_delay_reason","arguments":"{\\"order_id\\":\\"%s\\"}"}}
                          ]
                        }
                      }]
                    }
                    """.formatted(i, f.order().getId()), 0));
        }

        HttpResponse<String> resp = ask(f.customerToken(), f.order().getId(), "Why is my order late?");
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("source").asText()).isEqualTo("FACTUAL_FALLBACK");
        assertThat(json.get("tools_used").get(0).asText()).isEqualTo("classify_delay_reason");
    }

    private void updateLocationHttp(String riderToken, UUID riderId, double lat, double lng) {
        try {
            String body = "{\"lat\":" + lat + ",\"lng\":" + lng + "}";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/riders/" + riderId + "/location"))
                    .header("Authorization", "Bearer " + riderToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private HttpResponse<String> ask(String token, UUID orderId, String question) throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "order_id", orderId.toString(),
                "question", question
        ));
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/support/ask"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private TestOrderFixture createPickedUpOrder() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User customer = userRepository.save(new User("aicust-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.CUSTOMER));
        User restUser = userRepository.save(new User("airest-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RESTAURANT));
        Restaurant rest = new Restaurant(restUser, "AI Rest " + suffix);
        rest.setLatitude(18.5204);
        rest.setLongitude(73.8567);
        rest = restaurantRepository.save(rest);

        User riderUser = userRepository.save(new User("airider-" + suffix + "@test.com", passwordEncoder.encode("Pass123!"), UserRole.RIDER));
        Rider rider = riderRepository.save(new Rider(riderUser, 2));
        updateLocationHttp(jwtService.generateToken(riderUser), rider.getId(), 18.5210, 73.8570);

        Order order = new Order(customer, rest, new BigDecimal("199.00"), "ai-" + suffix);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.setStatus(OrderStatus.PICKED_UP);
        order.setRider(rider);
        order.setCustomerLatitude(18.5300);
        order.setCustomerLongitude(73.8600);
        order = orderRepository.save(order);

        return new TestOrderFixture(customer, jwtService.generateToken(customer), order);
    }

    private record TestOrderFixture(User customer, String customerToken, Order order) {}
    private record MockHttpResult(int status, String body, long delayMs) {}

    @Test
    void fallbackDiagnostics_classifyProviderAndLocalReasonsSafely() throws Exception {
        var classify = com.example.tomato.support.SupportService.class.getDeclaredMethod(
                "classifyProviderFailure", com.example.tomato.support.AiProviderException.class);
        classify.setAccessible(true);

        assertThat(classify.invoke(null, new com.example.tomato.support.AiProviderException(
                "auth", null, 401, null, false, false)))
                .isEqualTo(com.example.tomato.support.AiFallbackReason.PROVIDER_AUTH_ERROR);
        assertThat(classify.invoke(null, new com.example.tomato.support.AiProviderException(
                "rate", null, 429, 30L, false, false)))
                .isEqualTo(com.example.tomato.support.AiFallbackReason.PROVIDER_RATE_LIMIT);
        assertThat(classify.invoke(null, new com.example.tomato.support.AiProviderException(
                "timeout", null, 0, null, false, true)))
                .isEqualTo(com.example.tomato.support.AiFallbackReason.PROVIDER_TIMEOUT);
        assertThat(classify.invoke(null, new com.example.tomato.support.AiProviderException(
                "unavail", null, 503, null, true, false)))
                .isEqualTo(com.example.tomato.support.AiFallbackReason.PROVIDER_UNAVAILABLE);
        assertThat(classify.invoke(null, new com.example.tomato.support.AiProviderException(
                "AI provider is in rate-limit cooldown")))
                .isEqualTo(com.example.tomato.support.AiFallbackReason.LOCAL_RATE_LIMIT);
        assertThat(classify.invoke(null, new com.example.tomato.support.AiProviderException(
                "bad model", null, 400, null, false, false)))
                .isEqualTo(com.example.tomato.support.AiFallbackReason.MODEL_ERROR);
    }

    @Test
    void pickedUpStatusAndLocationTools_includeEtaAndRejectInvalidArgs(
            @Autowired com.example.tomato.support.SupportToolExecutor toolExecutor) {
        TestOrderFixture fix = createPickedUpOrder();
        UUID orderId = fix.order().getId();

        var statusOut = toolExecutor.execute(orderId, "get_order_status", "{\"order_id\":\"" + orderId + "\"}");
        assertThat(statusOut.executed()).isTrue();
        assertThat(statusOut.jsonResult()).contains("\"eta_available\":true").contains("\"eta_minutes\":");

        var locOut = toolExecutor.execute(orderId, "get_rider_location", "{\"order_id\":\"" + orderId + "\"}");
        assertThat(locOut.executed()).isTrue();
        assertThat(locOut.jsonResult()).contains("\"status\":\"PICKED_UP\"").contains("\"eta_available\":true");

        var badArgs = toolExecutor.execute(orderId, "get_order_status", "{\"order_id\":\"not-a-uuid\"}");
        assertThat(badArgs.executed()).isFalse();
        assertThat(badArgs.jsonResult()).contains("Invalid order_id UUID");
    }
}
