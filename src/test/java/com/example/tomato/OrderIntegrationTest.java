package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.order.*;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class OrderIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    WebApplicationContext wac;

    @Autowired
    UserRepository userRepository;

    @Autowired
    RestaurantRepository restaurantRepository;

    @Autowired
    RiderRepository riderRepository;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    OrderStatusHistoryRepository historyRepository;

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

    private User newUser(UserRole role) {
        return userRepository.save(new User(
                role.name().toLowerCase() + "-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                role));
    }

    private Restaurant newRestaurant() {
        User owner = newUser(UserRole.RESTAURANT);
        Restaurant r = new Restaurant(owner, "Rest-" + UUID.randomUUID().toString().substring(0, 6));
        r.setLatitude(18.5204);
        r.setLongitude(73.8567);
        return restaurantRepository.save(r);
    }

    private Rider newRider() {
        User owner = newUser(UserRole.RIDER);
        return riderRepository.save(new Rider(owner, 2));
    }

    private String createOrderJson(UUID restaurantId, String total) {
        return """
                {"restaurant_id":"%s","total":%s,"delivery_lat":18.5300,"delivery_lng":73.8600}
                """.formatted(restaurantId, total);
    }

    private UUID extractId(String json) {
        return UUID.fromString(json.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1"));
    }

    @Test
    void createOrder_success_andHistoryRecorded() throws Exception {
        User customer = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        String token = jwtService.generateToken(customer);

        MvcResult result = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "key-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "299.00")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.payment_status").value("PENDING"))
                .andExpect(jsonPath("$.total").value(299.00))
                .andExpect(jsonPath("$.customer_id").value(customer.getId().toString()))
                .andExpect(jsonPath("$.restaurant_id").value(restaurant.getId().toString()))
                .andReturn();

        UUID orderId = extractId(result.getResponse().getContentAsString());
        Order order = orderRepository.findById(orderId).orElseThrow();
        List<OrderStatusHistory> history = historyRepository.findByOrderOrderByCreatedAtAsc(order);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).getFromStatus()).isNull();
        assertThat(history.get(0).getToStatus()).isEqualTo(OrderStatus.PLACED);
    }

    @Test
    void createOrder_invalidDataAndMissingIdempotencyKey() throws Exception {
        User customer = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        String token = jwtService.generateToken(customer);

        // Missing Idempotency-Key
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "299.00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Negative total and out-of-range coordinates
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "key-invalid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"restaurant_id":"%s","total":-10.00,"delivery_lat":100.0,"delivery_lng":73.85}
                                """.formatted(restaurant.getId())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details.total").exists())
                .andExpect(jsonPath("$.details.deliveryLat").exists());

        // Non-customer role rejected
        String restToken = jwtService.generateToken(restaurant.getUser());
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + restToken)
                        .header("Idempotency-Key", "key-role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "100.00")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void idempotentOrderCreation_samePayloadReturnsSameId_differentPayloadReturns409_differentCustomerAllowed() throws Exception {
        User customer1 = newUser(UserRole.CUSTOMER);
        User customer2 = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        String token1 = jwtService.generateToken(customer1);
        String token2 = jwtService.generateToken(customer2);
        String key = "idem-" + UUID.randomUUID();

        String first = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token1)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "299.00")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID firstId = extractId(first);

        // Repeat with normalized equivalent total (299.0)
        String replay = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token1)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "299.0")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(extractId(replay)).isEqualTo(firstId);

        // Same customer, same key, different payload -> 409
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token1)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "350.00")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // Different customer, same key -> creates separate order
        String other = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token2)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "299.00")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(extractId(other)).isNotEqualTo(firstId);
    }

    @Test
    void concurrentOrderCreation_sameKey_createsSingleOrderAndSingleHistory() throws Exception {
        User customer = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        String token = jwtService.generateToken(customer);
        String key = "conc-" + UUID.randomUUID();

        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<UUID>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                String body = mockMvc.perform(post("/api/orders")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", key)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(createOrderJson(restaurant.getId(), "199.00")))
                        .andReturn().getResponse().getContentAsString();
                return extractId(body);
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        List<UUID> ids = new ArrayList<>();
        for (Future<UUID> f : futures) {
            ids.add(f.get(10, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(ids).hasSize(threads);
        assertThat(ids.stream().distinct().count()).isEqualTo(1);

        Order order = orderRepository.findById(ids.get(0)).orElseThrow();
        assertThat(historyRepository.findByOrderOrderByCreatedAtAsc(order)).hasSize(1);
    }

    @Test
    void getOrder_authorizationEnforced() throws Exception {
        User customer = newUser(UserRole.CUSTOMER);
        User otherCustomer = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        User admin = newUser(UserRole.ADMIN);

        String resp = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + jwtService.generateToken(customer))
                        .header("Idempotency-Key", "get-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "150.00")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId = extractId(resp);

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + jwtService.generateToken(customer)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + jwtService.generateToken(restaurant.getUser())))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + jwtService.generateToken(admin)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + jwtService.generateToken(otherCustomer)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void stateMachine_paymentGating_transitions_andIllegalTransitions() throws Exception {
        User customer = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        Rider rider = newRider();
        String custToken = jwtService.generateToken(customer);
        String restToken = jwtService.generateToken(restaurant.getUser());
        String riderToken = jwtService.generateToken(rider.getUser());

        String resp = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "sm-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "250.00")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId = extractId(resp);

        // Payment gating: PLACED -> ACCEPTED before payment fails with 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // Skip transition PLACED -> READY fails with 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict());

        // Simulate payment succeeded
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        orderRepository.save(order);

        // Customer cannot accept
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isForbidden());

        // Restaurant accepts -> ACCEPTED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // Restaurant marks READY
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // Pickup without assigned rider fails with 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isForbidden()); // not assigned yet

        // Assign rider (simulating M4 dispatch)
        order = orderRepository.findById(orderId).orElseThrow();
        order.setRider(rider);
        orderRepository.save(order);
        rider.setActiveOrders(1);
        riderRepository.save(rider);

        // Assigned rider picks up -> PICKED_UP
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        // Cancellation after pickup rejected
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isConflict());

        // Assigned rider delivers -> DELIVERED (releases capacity)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(0);

        // History has PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED
        List<OrderStatusHistory> history = historyRepository.findByOrderOrderByCreatedAtAsc(order);
        assertThat(history).hasSize(5);
        assertThat(history).extracting(OrderStatusHistory::getToStatus)
                .containsExactly(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY,
                        OrderStatus.PICKED_UP, OrderStatus.DELIVERED);
    }

    @Test
    void cancellationRules_andConcurrentStatusUpdates() throws Exception {
        User customer = newUser(UserRole.CUSTOMER);
        Restaurant restaurant = newRestaurant();
        String custToken = jwtService.generateToken(customer);
        String restToken = jwtService.generateToken(restaurant.getUser());

        // Customer cancels while PLACED
        String resp1 = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "cancel1-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "120.00")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId1 = extractId(resp1);

        mockMvc.perform(post("/api/orders/" + orderId1 + "/status")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\",\"reason\":\"Changed mind\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Concurrent status updates on an ACCEPTED order (READY vs CANCELLED) - only one succeeds
        String resp2 = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "conc-sm-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderJson(restaurant.getId(), "180.00")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId2 = extractId(resp2);

        Order o2 = orderRepository.findById(orderId2).orElseThrow();
        o2.setPaymentStatus(PaymentStatus.SUCCEEDED);
        orderRepository.save(o2);

        mockMvc.perform(post("/api/orders/" + orderId2 + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());

        // Customer cannot cancel after ACCEPTED
        mockMvc.perform(post("/api/orders/" + orderId2 + "/status")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isForbidden());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Integer> f1 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return mockMvc.perform(post("/api/orders/" + orderId2 + "/status")
                            .header("Authorization", "Bearer " + restToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"READY\"}"))
                    .andReturn().getResponse().getStatus();
        });
        Future<Integer> f2 = pool.submit(() -> {
            ready.countDown();
            go.await();
            return mockMvc.perform(post("/api/orders/" + orderId2 + "/status")
                            .header("Authorization", "Bearer " + restToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"CANCELLED\"}"))
                    .andReturn().getResponse().getStatus();
        });

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        int s1 = f1.get(10, TimeUnit.SECONDS);
        int s2 = f2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        // Either READY wins and CANCELLED also succeeds (since READY -> CANCELLED is legal),
        // or CANCELLED wins and READY fails with 409. Both must never leave an inconsistent state.
        Order finalOrder = orderRepository.findById(orderId2).orElseThrow();
        if (s1 == 200 && s2 == 409) {
            assertThat(finalOrder.getStatus()).isEqualTo(OrderStatus.READY);
        } else {
            assertThat(finalOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        }
    }
}
