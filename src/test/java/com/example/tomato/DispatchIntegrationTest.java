package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.dispatch.*;
import com.example.tomato.order.*;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "dispatch.expiration-poll-ms=60000",
        "dispatch.recovery-poll-ms=60000"
})
class DispatchIntegrationTest extends AbstractIntegrationTest {

    @Autowired WebApplicationContext wac;
    @Autowired UserRepository userRepository;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired DispatchOfferRepository dispatchOfferRepository;
    @Autowired RiderLocationService locationService;
    @Autowired DispatchService dispatchService;
    @Autowired OfferExpirationService expirationService;
    @Autowired DispatchRecoveryService recoveryService;
    @Autowired DispatchJobPublisher jobPublisher;
    @Autowired DispatchStreamConsumer streamConsumer;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JwtService jwtService;

    MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        resetClocks();
        redisTemplate.delete(List.of(RiderLocationService.GEO_KEY, RiderLocationService.LAST_SEEN_KEY));
        // Mark any leftover PENDING offers and READY orders from prior tests inactive so background tasks stay isolated.
        for (DispatchOffer offer : dispatchOfferRepository.findByStatus(OfferStatus.PENDING)) {
            offer.setStatus(OfferStatus.CANCELLED);
            dispatchOfferRepository.save(offer);
        }
        for (Order order : orderRepository.findByStatus(OrderStatus.READY)) {
            order.setStatus(OrderStatus.CANCELLED);
            orderRepository.save(order);
        }
    }

    @AfterEach
    void tearDown() {
        resetClocks();
    }

    private void resetClocks() {
        Clock utc = Clock.systemUTC();
        locationService.setClock(utc);
        dispatchService.setClock(utc);
        expirationService.setClock(utc);
        recoveryService.setClock(utc);
        jobPublisher.setClock(utc);
    }

    private void setAllClocks(Instant instant) {
        Clock fixed = Clock.fixed(instant, ZoneOffset.UTC);
        locationService.setClock(fixed);
        dispatchService.setClock(fixed);
        expirationService.setClock(fixed);
        recoveryService.setClock(fixed);
        jobPublisher.setClock(fixed);
    }

    private Restaurant newRestaurant(double lat, double lng) {
        User owner = userRepository.save(new User(
                "rest-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.RESTAURANT));
        Restaurant r = new Restaurant(owner, "Rest-" + UUID.randomUUID().toString().substring(0, 6));
        r.setLatitude(lat);
        r.setLongitude(lng);
        return restaurantRepository.save(r);
    }

    private Rider newRider(int capacity, int activeOrders) {
        User owner = userRepository.save(new User(
                "rider-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.RIDER));
        Rider rider = new Rider(owner, capacity);
        rider.setActiveOrders(activeOrders);
        return riderRepository.save(rider);
    }

    private User newCustomer() {
        return userRepository.save(new User(
                "cust-" + UUID.randomUUID() + "@test.com",
                passwordEncoder.encode("Pass123!"),
                UserRole.CUSTOMER));
    }

    private Order newOrder(User customer, Restaurant restaurant, OrderStatus status, PaymentStatus paymentStatus) {
        Order o = new Order(customer, restaurant, new BigDecimal("250.00"), "idem-" + UUID.randomUUID());
        o.setCustomerLatitude(18.53);
        o.setCustomerLongitude(73.86);
        o.setStatus(status);
        o.setPaymentStatus(paymentStatus);
        return orderRepository.save(o);
    }

    private void pingRider(Rider rider, double lat, double lng) throws Exception {
        mockMvc.perform(post("/api/riders/" + rider.getId() + "/location")
                        .header("Authorization", "Bearer " + jwtService.generateToken(rider.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}"))
                .andExpect(status().isOk());
    }

    private void markOrderReadyViaHttp(Order order) throws Exception {
        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + jwtService.generateToken(order.getRestaurant().getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk());
    }

    private static void awaitCondition(BooleanSupplier condition, Duration timeout, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).as(message).isTrue();
    }

    @Test
    void readyOrder_triggersAsyncDispatch_andNoDispatchBeforeReady() throws Exception {
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(3, 0);
        pingRider(rider, 18.5210, 73.8570);

        User cust = newCustomer();
        Order order = newOrder(cust, rest, OrderStatus.PLACED, PaymentStatus.SUCCEEDED);

        // PLACED -> ACCEPTED must NOT create an offer
        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + jwtService.generateToken(rest.getUser()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());
        Thread.sleep(200);
        assertThat(dispatchOfferRepository.findByOrder(order)).isEmpty();

        // ACCEPTED -> READY triggers async Redis Streams dispatch
        markOrderReadyViaHttp(order);
        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(order, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected async dispatch offer after READY"
        );
    }

    @Test
    void selectionExcludesOfflineOutsideRadiusFullCapacityAndRespectsPendingReservations() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        setAllClocks(t0);

        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider offlineRider = newRider(2, 0);     // closest, but >60s silent
        Rider outOfRadius = newRider(2, 0);      // 15km away
        Rider fullRider = newRider(2, 2);        // activeOrders == capacity
        Rider reservedRider = newRider(1, 0);    // capacity=1, already has 1 pending offer
        Rider nearestEligible = newRider(2, 0);  // ~0.5km
        Rider fartherEligible = newRider(2, 0);  // ~1.5km

        pingRider(offlineRider, 18.5205, 73.8568);
        setAllClocks(t0.plusSeconds(61)); // offlineRider is now offline

        pingRider(outOfRadius, 18.6600, 73.8567);
        pingRider(fullRider, 18.5206, 73.8568);
        pingRider(reservedRider, 18.5207, 73.8568);
        pingRider(nearestEligible, 18.5240, 73.8567);
        pingRider(fartherEligible, 18.5320, 73.8567);

        // Give reservedRider a valid pending offer on another order
        Order otherOrder = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        dispatchOfferRepository.save(new DispatchOffer(
                otherOrder, reservedRider, OffsetDateTime.ofInstant(t0.plusSeconds(91), ZoneOffset.UTC)));

        Order targetOrder = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        Optional<UUID> offerId = dispatchService.dispatchOrder(targetOrder.getId());
        assertThat(offerId).isPresent();

        DispatchOffer created = dispatchOfferRepository.findById(offerId.orElseThrow()).orElseThrow();
        assertThat(created.getRider().getId()).isEqualTo(nearestEligible.getId());
    }

    @Test
    void duplicateQueueMessages_andParallelWorkers_createAtMostOnePendingOffer() throws Exception {
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(3, 0);
        pingRider(rider, 18.5210, 73.8570);
        Order order = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);

        // Duplicate queue messages
        jobPublisher.publishDispatchJob(order.getId(), "dup-1");
        jobPublisher.publishDispatchJob(order.getId(), "dup-2");

        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(order, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected offer created"
        );
        Thread.sleep(200);
        assertThat(dispatchOfferRepository.findByOrder(order)).hasSize(1);

        // Two workers calling dispatchOrder simultaneously on another READY order
        Order order2 = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Optional<UUID>> f1 = pool.submit(() -> { ready.countDown(); go.await(); return dispatchService.dispatchOrder(order2.getId()); });
        Future<Optional<UUID>> f2 = pool.submit(() -> { ready.countDown(); go.await(); return dispatchService.dispatchOrder(order2.getId()); });
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        List<Optional<UUID>> results = List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS));
        pool.shutdown();

        assertThat(results.stream().filter(Optional::isPresent).count()).isEqualTo(1);
        assertThat(dispatchOfferRepository.findByOrder(order2)).hasSize(1);
    }

    @Test
    void offerApis_authorization_accept_repeatAccept_andExpiredBoundary() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        setAllClocks(t0);

        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider1 = newRider(2, 0);
        Rider rider2 = newRider(2, 0);
        pingRider(rider1, 18.5210, 73.8570);
        pingRider(rider2, 18.5250, 73.8570);

        Order order = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        UUID offerId = dispatchService.dispatchOrder(order.getId()).orElseThrow();

        String r1Token = jwtService.generateToken(rider1.getUser());
        String r2Token = jwtService.generateToken(rider2.getUser());

        // Unauthorized rider cannot view or accept rider1's offer
        mockMvc.perform(get("/api/riders/" + rider1.getId() + "/offers")
                        .header("Authorization", "Bearer " + r2Token))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + r2Token))
                .andExpect(status().isForbidden());

        // Rider1 retrieves offers
        mockMvc.perform(get("/api/riders/" + rider1.getId() + "/offers")
                        .header("Authorization", "Bearer " + r1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers.length()").value(1))
                .andExpect(jsonPath("$.offers[0].offer_id").value(offerId.toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(order.getId().toString()));

        // Valid accept assigns rider, keeps order READY, increments capacity
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + r1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer_status").value("ACCEPTED"))
                .andExpect(jsonPath("$.order_status").value("READY"))
                .andExpect(jsonPath("$.rider_id").value(rider1.getId().toString()));

        Order assigned = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(assigned.getRider().getId()).isEqualTo(rider1.getId());
        assertThat(assigned.getStatus()).isEqualTo(OrderStatus.READY);
        assertThat(riderRepository.findById(rider1.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);

        // Repeat accept returns 409 and never double-increments capacity
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + r1Token))
                .andExpect(status().isConflict());
        assertThat(riderRepository.findById(rider1.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);

        // Exact expiration boundary returns 409 even before sweeper runs, and expiration redispatches to rider2
        Order order2 = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        UUID offer2Id = dispatchService.dispatchOrder(order2.getId()).orElseThrow();
        DispatchOffer offer2 = dispatchOfferRepository.findById(offer2Id).orElseThrow();
        assertThat(offer2.getRider().getId()).isEqualTo(rider1.getId());

        // Advance clock to exact expiresAt (keep riders online by refreshing pings at t0+30s)
        Instant tExp = t0.plusSeconds(30);
        setAllClocks(tExp);
        pingRider(rider1, 18.5210, 73.8570);
        pingRider(rider2, 18.5250, 73.8570);

        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/offers/" + offer2Id + "/accept")
                        .header("Authorization", "Bearer " + r1Token))
                .andExpect(status().isConflict());

        // Sweeper expires offer2 and triggers redispatch to rider2
        expirationService.sweepExpiredOffers();
        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(order2, OfferStatus.PENDING)
                        .map(o -> o.getRider().getId().equals(rider2.getId()))
                        .orElse(false),
                Duration.ofSeconds(5),
                "Expected redispatch to rider2 after rider1 offer expired"
        );
    }

    @Test
    void concurrentAccepts_neverExceedRiderCapacity() throws Exception {
        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(1, 0); // capacity = 1
        pingRider(rider, 18.5210, 73.8570);

        Order o1 = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        Order o2 = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        OffsetDateTime exp = OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(30);
        DispatchOffer offer1 = dispatchOfferRepository.save(new DispatchOffer(o1, rider, exp));
        DispatchOffer offer2 = dispatchOfferRepository.save(new DispatchOffer(o2, rider, exp));

        String token = jwtService.generateToken(rider.getUser());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Integer> f1 = pool.submit(() -> {
            ready.countDown(); go.await();
            return mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer1.getId() + "/accept")
                            .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
        });
        Future<Integer> f2 = pool.submit(() -> {
            ready.countDown(); go.await();
            return mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer2.getId() + "/accept")
                            .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
        });

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        int s1 = f1.get(10, TimeUnit.SECONDS);
        int s2 = f2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(List.of(s1, s2)).containsExactlyInAnyOrder(200, 409);
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);
    }

    @Test
    void concurrentAcceptAndExpiration_andConcurrentAcceptAndCancellation_preserveInvariants() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        setAllClocks(t0);

        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(3, 0);
        pingRider(rider, 18.5210, 73.8570);

        // 1. Concurrent accept vs expiration
        Order o1 = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        DispatchOffer offer1 = dispatchOfferRepository.save(
                new DispatchOffer(o1, rider, OffsetDateTime.ofInstant(t0.plusSeconds(30), ZoneOffset.UTC)));

        setAllClocks(t0.plusSeconds(30));
        pingRider(rider, 18.5210, 73.8570);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch r1 = new CountDownLatch(2);
        CountDownLatch g1 = new CountDownLatch(1);
        Future<Integer> acceptRes = pool.submit(() -> {
            r1.countDown(); g1.await();
            return mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer1.getId() + "/accept")
                    .header("Authorization", "Bearer " + jwtService.generateToken(rider.getUser())))
                    .andReturn().getResponse().getStatus();
        });
        Future<Boolean> expireRes = pool.submit(() -> {
            r1.countDown(); g1.await();
            return dispatchService.expireOfferIfDue(offer1.getId());
        });
        assertThat(r1.await(5, TimeUnit.SECONDS)).isTrue();
        g1.countDown();
        assertThat(acceptRes.get(10, TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(expireRes.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(orderRepository.findById(o1.getId()).orElseThrow().getRider()).isNull();

        // 2. Concurrent accept vs cancellation
        setAllClocks(t0);
        pingRider(rider, 18.5210, 73.8570);
        Order o2 = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        DispatchOffer offer2 = dispatchOfferRepository.save(
                new DispatchOffer(o2, rider, OffsetDateTime.ofInstant(t0.plusSeconds(30), ZoneOffset.UTC)));

        CountDownLatch r2 = new CountDownLatch(2);
        CountDownLatch g2 = new CountDownLatch(1);
        Future<Integer> accept2 = pool.submit(() -> {
            r2.countDown(); g2.await();
            return mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer2.getId() + "/accept")
                    .header("Authorization", "Bearer " + jwtService.generateToken(rider.getUser())))
                    .andReturn().getResponse().getStatus();
        });
        Future<Integer> cancel2 = pool.submit(() -> {
            r2.countDown(); g2.await();
            return mockMvc.perform(post("/api/orders/" + o2.getId() + "/status")
                    .header("Authorization", "Bearer " + jwtService.generateToken(rest.getUser()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"status\":\"CANCELLED\"}"))
                    .andReturn().getResponse().getStatus();
        });
        assertThat(r2.await(5, TimeUnit.SECONDS)).isTrue();
        g2.countDown();
        int a2 = accept2.get(10, TimeUnit.SECONDS);
        int c2 = cancel2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(c2).isEqualTo(200);
        Order finalO2 = orderRepository.findById(o2.getId()).orElseThrow();
        Rider finalRider = riderRepository.findById(rider.getId()).orElseThrow();
        assertThat(finalO2.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(finalRider.getActiveOrders()).isEqualTo(0);
        if (a2 == 409) {
            assertThat(dispatchOfferRepository.findById(offer2.getId()).orElseThrow().getStatus())
                    .isEqualTo(OfferStatus.CANCELLED);
        }

        // Cancelled order is never redispatched
        assertThat(dispatchService.dispatchOrder(o2.getId())).isEmpty();
    }

    @Test
    void deliveryReleasesCapacityOnce_andNoRidersRetriedWhenRiderAppears() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        setAllClocks(t0);

        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Order order = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);

        // Dispatch with no riders available
        assertThat(dispatchService.dispatchOrder(order.getId())).isEmpty();
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getNextDispatchAt()).isNotNull();

        // Now a rider comes online and recovery runs after backoff
        Rider rider = newRider(1, 0);
        pingRider(rider, 18.5210, 73.8570);

        setAllClocks(t0.plusSeconds(10));
        pingRider(rider, 18.5210, 73.8570);
        int recovered = recoveryService.recoverPendingReadyOrders();
        assertThat(recovered).isGreaterThanOrEqualTo(1);

        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(order, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected offer after rider came online and recovery ran"
        );

        UUID offerId = dispatchOfferRepository.findByOrderAndStatus(order, OfferStatus.PENDING)
                .orElseThrow().getId();
        String riderToken = jwtService.generateToken(rider.getUser());

        mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk());
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);

        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(0);

        // Repeated DELIVERED returns 409 and does not decrement below 0
        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isConflict());
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(0);
    }

    @Test
    void lostQueuePublicationRecovered_andUnacknowledgedPendingMessagesReclaimed() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        setAllClocks(t0);

        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(3, 0);
        pingRider(rider, 18.5210, 73.8570);

        // 1. Lost queue publication: order is READY & paid in DB, never published to stream
        Order lostOrder = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        setAllClocks(t0.plusSeconds(10));
        pingRider(rider, 18.5210, 73.8570);

        recoveryService.recoverPendingReadyOrders();
        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(lostOrder, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected recovery scheduler to dispatch lost READY order"
        );

        // 2. Unacknowledged pending stream message left by a crashed consumer
        Order pelOrder = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        streamConsumer.ensureConsumerGroup();
        redisTemplate.opsForStream().add(StreamRecords.string(Map.of(
                "order_id", pelOrder.getId().toString(),
                "enqueued_at", String.valueOf(t0.toEpochMilli()),
                "source", "crash_test"
        )).withStreamKey("tomato:dispatch:jobs"));

        // Read with a simulated crashed consumer that never ACKs
        List<MapRecord<String, Object, Object>> readByDeadConsumer = redisTemplate.opsForStream().read(
                org.springframework.data.redis.connection.stream.Consumer.from("tomato-dispatch-workers", "dead-worker"),
                org.springframework.data.redis.connection.stream.StreamReadOptions.empty().count(10),
                org.springframework.data.redis.connection.stream.StreamOffset.create(
                        "tomato:dispatch:jobs",
                        org.springframework.data.redis.connection.stream.ReadOffset.lastConsumed())
        );

        // If our live consumer already grabbed it, that's also fine; if dead-worker grabbed it, reclaimAbandonedPending(Duration.ZERO) recovers it!
        if (readByDeadConsumer != null && readByDeadConsumer.stream()
                .anyMatch(r -> pelOrder.getId().toString().equals(r.getValue().get("order_id")))) {
            int reclaimed = streamConsumer.reclaimAbandonedPending(Duration.ZERO);
            assertThat(reclaimed).isGreaterThanOrEqualTo(1);
        }

        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(pelOrder, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected pelOrder offer after reclaim/processing"
        );

        // 3. Application/consumer restart recovery for READY order
        streamConsumer.stop();
        assertThat(streamConsumer.isRunning()).isFalse();
        Order restartOrder = newOrder(newCustomer(), rest, OrderStatus.READY, PaymentStatus.SUCCEEDED);
        streamConsumer.start();
        assertThat(streamConsumer.isRunning()).isTrue();
        setAllClocks(t0.plusSeconds(20));
        pingRider(rider, 18.5210, 73.8570);
        recoveryService.recoverPendingReadyOrders();
        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(restartOrder, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected READY order recovered after consumer restart"
        );
    }

    @Test
    void capacityTwoRider_assignsTwoOfThreeSimultaneousOrders_andDispatchesThirdAfterDelivery() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        setAllClocks(t0);

        Restaurant rest = newRestaurant(18.5204, 73.8567);
        Rider rider = newRider(2, 0); // capacity = 2
        pingRider(rider, 18.5210, 73.8570);

        Order o1 = newOrder(newCustomer(), rest, OrderStatus.ACCEPTED, PaymentStatus.SUCCEEDED);
        Order o2 = newOrder(newCustomer(), rest, OrderStatus.ACCEPTED, PaymentStatus.SUCCEEDED);
        Order o3 = newOrder(newCustomer(), rest, OrderStatus.ACCEPTED, PaymentStatus.SUCCEEDED);

        // Mark all 3 READY simultaneously
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch go = new CountDownLatch(1);
        for (Order o : List.of(o1, o2, o3)) {
            pool.submit(() -> {
                ready.countDown();
                go.await();
                markOrderReadyViaHttp(o);
                return null;
            });
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        // Exactly 2 pending offers should be created; 3rd waits
        awaitCondition(
                () -> dispatchOfferRepository.findValidPendingByRider(
                        rider.getId(), OffsetDateTime.ofInstant(t0, ZoneOffset.UTC)).size() == 2,
                Duration.ofSeconds(5),
                "Expected exactly 2 offers for capacity-2 rider"
        );
        Thread.sleep(200);

        List<DispatchOffer> pending = dispatchOfferRepository.findValidPendingByRider(
                rider.getId(), OffsetDateTime.ofInstant(t0, ZoneOffset.UTC));
        assertThat(pending).hasSize(2);

        Set<UUID> offeredOrderIds = new HashSet<>();
        for (DispatchOffer offer : pending) {
            offeredOrderIds.add(offer.getOrder().getId());
        }
        UUID waitingOrderId = List.of(o1.getId(), o2.getId(), o3.getId()).stream()
                .filter(id -> !offeredOrderIds.contains(id))
                .findFirst()
                .orElseThrow();

        // Accept both offers -> rider holds 2 active orders, 3rd still waits
        String riderToken = jwtService.generateToken(rider.getUser());
        for (DispatchOffer offer : pending) {
            mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer.getId() + "/accept")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk());
        }

        Rider afterTwo = riderRepository.findById(rider.getId()).orElseThrow();
        assertThat(afterTwo.getActiveOrders()).isEqualTo(2);
        assertThat(orderRepository.findById(waitingOrderId).orElseThrow().getRider()).isNull();

        // Even if dispatchOrder is called directly for waitingOrderId, rider at capacity 2 cannot take a 3rd
        assertThat(dispatchService.dispatchOrder(waitingOrderId)).isEmpty();
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(2);

        // Deliver one of the first two orders -> releases capacity to 1
        UUID firstAssignedOrderId = pending.get(0).getOrder().getId();
        mockMvc.perform(post("/api/orders/" + firstAssignedOrderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/orders/" + firstAssignedOrderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk());
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(1);

        // Recovery dispatches waiting 3rd order now that capacity is free
        setAllClocks(t0.plusSeconds(10));
        pingRider(rider, 18.5210, 73.8570);
        recoveryService.recoverPendingReadyOrders();

        Order waitingOrder = orderRepository.findById(waitingOrderId).orElseThrow();
        awaitCondition(
                () -> dispatchOfferRepository.findByOrderAndStatus(waitingOrder, OfferStatus.PENDING).isPresent(),
                Duration.ofSeconds(5),
                "Expected waiting 3rd order to receive offer after delivery released capacity"
        );

        UUID thirdOfferId = dispatchOfferRepository.findByOrderAndStatus(waitingOrder, OfferStatus.PENDING)
                .orElseThrow().getId();
        mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + thirdOfferId + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk());

        assertThat(orderRepository.findById(waitingOrderId).orElseThrow().getRider().getId()).isEqualTo(rider.getId());
        assertThat(riderRepository.findById(rider.getId()).orElseThrow().getActiveOrders()).isEqualTo(2);
    }
}
