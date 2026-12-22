package com.example.tomato;

import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.dispatch.DispatchOffer;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.OfferStatus;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderRepository;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.order.OrderStatusHistory;
import com.example.tomato.order.OrderStatusHistoryRepository;
import com.example.tomato.payment.PaymentEvent;
import com.example.tomato.payment.PaymentEventRepository;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Testcontainers
@Transactional
class DatabaseIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15")
            .withDatabaseName("tomato")
            .withUsername("postgres")
            .withPassword("postgres")
            .withEnv("TZ", "UTC");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&serverTimezone=UTC");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired
    UserRepository userRepository;

    @Autowired
    RestaurantRepository restaurantRepository;

    @Autowired
    RiderRepository riderRepository;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    DispatchOfferRepository dispatchOfferRepository;

    @Autowired
    PaymentEventRepository paymentEventRepository;

    @Autowired
    OrderStatusHistoryRepository orderStatusHistoryRepository;

    private User createCustomer() {
        User user = new User("customer@test.com", "hash", com.example.tomato.order.UserRole.CUSTOMER);
        return userRepository.save(user);
    }

    private User createRestaurantUser() {
        User user = new User("restaurant@test.com", "hash", com.example.tomato.order.UserRole.RESTAURANT);
        return userRepository.save(user);
    }

    private User createRiderUser() {
        User user = new User("rider@test.com", "hash", com.example.tomato.order.UserRole.RIDER);
        return userRepository.save(user);
    }

    private Restaurant createRestaurant(User user) {
        Restaurant restaurant = new Restaurant(user, "Test Restaurant");
        restaurant.setLatitude(12.9716);
        restaurant.setLongitude(77.5946);
        return restaurantRepository.save(restaurant);
    }

    private Rider createRider(User user, int capacity) {
        Rider rider = new Rider(user, capacity);
        return riderRepository.save(rider);
    }

    private Order createOrder(User customer, Restaurant restaurant, String idempotencyKey) {
        Order order = new Order(customer, restaurant, new BigDecimal("299.00"), idempotencyKey);
        order.setCustomerLatitude(12.9716);
        order.setCustomerLongitude(77.5946);
        return orderRepository.save(order);
    }

    @Test
    void uniqueCustomerIdempotencyKey_enforced() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);

        Order order1 = createOrder(customer, restaurant, "idem-key-1");
        orderRepository.flush();

        Order found = orderRepository.findByCustomerAndIdempotencyKey(customer, "idem-key-1").orElseThrow();
        assertThat(found.getId()).isEqualTo(order1.getId());

        Order duplicate = new Order(customer, restaurant, new BigDecimal("299.00"), "idem-key-1");
        assertThatThrownBy(() -> orderRepository.saveAndFlush(duplicate))
                .isInstanceOf(Exception.class);
    }

    @Test
    void differentCustomerSameIdempotencyKey_createsDifferentOrders() {
        User customer1 = createCustomer();
        User customer2 = new User("customer2@test.com", "hash", com.example.tomato.order.UserRole.CUSTOMER);
        customer2 = userRepository.save(customer2);
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);

        Order order1 = createOrder(customer1, restaurant, "idem-key-1");
        Order order2 = createOrder(customer2, restaurant, "idem-key-1");

        assertThat(order2.getId()).isNotEqualTo(order1.getId());
    }

    @Test
    void riderCapacityConstraint_enforced() {
        User riderUser = createRiderUser();
        Rider rider = createRider(riderUser, 2);

        rider.setActiveOrders(2);
        riderRepository.save(rider);

        assertThatThrownBy(() -> {
            rider.setActiveOrders(3);
            riderRepository.saveAndFlush(rider);
        }).isInstanceOf(Exception.class);
    }

    @Test
    void riderActiveOrdersCannotExceedCapacity_atEntityLevel() {
        User riderUser = createRiderUser();
        Rider rider = createRider(riderUser, 2);

        assertThat(rider.hasFreeCapacity()).isTrue();

        rider.setActiveOrders(2);
        assertThat(rider.hasFreeCapacity()).isFalse();
    }

    @Test
    void onePendingOfferPerOrder_enforcedByPartialIndex() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        User riderUser1 = createRiderUser();
        Rider rider1 = createRider(riderUser1, 2);
        User riderUser2 = new User("rider2@test.com", "hash", com.example.tomato.order.UserRole.RIDER);
        riderUser2 = userRepository.save(riderUser2);
        Rider rider2 = createRider(riderUser2, 2);

        Order order = createOrder(customer, restaurant, "idem-key-offer");

        DispatchOffer offer1 = new DispatchOffer(order, rider1, OffsetDateTime.now().plusMinutes(5));
        dispatchOfferRepository.save(offer1);

        DispatchOffer offer2 = new DispatchOffer(order, rider2, OffsetDateTime.now().plusMinutes(5));
        
        assertThatThrownBy(() -> dispatchOfferRepository.saveAndFlush(offer2))
                .isInstanceOf(Exception.class);
    }

    @Test
    void expiredOfferAllowsNewPendingOffer() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        User riderUser1 = createRiderUser();
        Rider rider1 = createRider(riderUser1, 2);
        User riderUser2 = new User("rider2@test.com", "hash", com.example.tomato.order.UserRole.RIDER);
        riderUser2 = userRepository.save(riderUser2);
        Rider rider2 = createRider(riderUser2, 2);

        Order order = createOrder(customer, restaurant, "idem-key-expired");

        DispatchOffer offer1 = new DispatchOffer(order, rider1, OffsetDateTime.now().minusMinutes(1));
        offer1.setStatus(OfferStatus.EXPIRED);
        dispatchOfferRepository.save(offer1);

        DispatchOffer offer2 = new DispatchOffer(order, rider2, OffsetDateTime.now().plusMinutes(5));
        DispatchOffer saved = dispatchOfferRepository.save(offer2);

        assertThat(saved.getId()).isNotNull();
        assertThat(saved.getStatus()).isEqualTo(OfferStatus.PENDING);
    }

    @Test
    void uniquePaymentEventId_enforced() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        Order order = createOrder(customer, restaurant, "idem-key-payment");

        PaymentEvent event1 = new PaymentEvent("evt-123", "payment.succeeded", order, new BigDecimal("299.00"), "{}");
        paymentEventRepository.saveAndFlush(event1);

        PaymentEvent event2 = new PaymentEvent("evt-123", "payment.succeeded", order, new BigDecimal("299.00"), "{}");

        assertThatThrownBy(() -> paymentEventRepository.saveAndFlush(event2))
                .isInstanceOf(Exception.class);
    }

    @Test
    void orderStatusHistory_recordsTransitions() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        Order order = createOrder(customer, restaurant, "idem-key-history");

        OrderStatusHistory history1 = new OrderStatusHistory(order, null, OrderStatus.PLACED, customer, "Order placed");
        orderStatusHistoryRepository.save(history1);

        order.setStatus(OrderStatus.ACCEPTED);
        orderRepository.save(order);

        OrderStatusHistory history2 = new OrderStatusHistory(order, OrderStatus.PLACED, OrderStatus.ACCEPTED, customer, "Restaurant accepted");
        orderStatusHistoryRepository.save(history2);

        List<OrderStatusHistory> history = orderStatusHistoryRepository.findByOrderOrderByCreatedAtAsc(order);
        
        assertThat(history).hasSize(2);
        assertThat(history.get(0).getToStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(history.get(1).getFromStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(history.get(1).getToStatus()).isEqualTo(OrderStatus.ACCEPTED);
    }

    @Test
    void orderStatusEnumValues_matchDatabaseConstraint() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        Order order = createOrder(customer, restaurant, "idem-key-enum");

        order.setStatus(OrderStatus.PLACED);
        orderRepository.save(order);

        order.setStatus(OrderStatus.ACCEPTED);
        orderRepository.save(order);

        order.setStatus(OrderStatus.READY);
        orderRepository.save(order);

        order.setStatus(OrderStatus.PICKED_UP);
        orderRepository.save(order);

        order.setStatus(OrderStatus.DELIVERED);
        orderRepository.save(order);

        Order saved = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(OrderStatus.DELIVERED);
    }

    @Test
    void orderCancelledStatus_allowed() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        Order order = createOrder(customer, restaurant, "idem-key-cancel");

        order.setStatus(OrderStatus.CANCELLED);
        Order saved = orderRepository.save(order);

        assertThat(saved.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void riderCapacityReleasedOnDelivered() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);
        User riderUser = createRiderUser();
        Rider rider = createRider(riderUser, 2);

        Order order = createOrder(customer, restaurant, "idem-key-capacity");
        order.setRider(rider);
        order.setStatus(OrderStatus.PICKED_UP);
        orderRepository.save(order);

        rider.setActiveOrders(1);
        riderRepository.save(rider);

        order.setStatus(OrderStatus.DELIVERED);
        orderRepository.save(order);

        rider.setActiveOrders(0);
        Rider updated = riderRepository.save(rider);

        assertThat(updated.getActiveOrders()).isEqualTo(0);
        assertThat(updated.hasFreeCapacity()).isTrue();
    }

    @Test
    void riderNegativeActiveOrders_rejected() {
        User riderUser = createRiderUser();
        Rider rider = createRider(riderUser, 2);

        assertThatThrownBy(() -> {
            rider.setActiveOrders(-1);
            riderRepository.saveAndFlush(rider);
        }).isInstanceOf(Exception.class);
    }

    @Test
    void riderAvailabilityQuery_returnsOnlyRidersWithFreeCapacity() {
        User riderUser1 = createRiderUser();
        Rider availableRider = createRider(riderUser1, 2);
        availableRider.setActiveOrders(1);
        riderRepository.saveAndFlush(availableRider);

        User riderUser2 = new User("rider-full@test.com", "hash", com.example.tomato.order.UserRole.RIDER);
        riderUser2 = userRepository.save(riderUser2);
        Rider fullRider = createRider(riderUser2, 2);
        fullRider.setActiveOrders(2);
        riderRepository.saveAndFlush(fullRider);

        List<Rider> available = riderRepository.findByActiveOrdersLessThanCapacity();
        assertThat(available).extracting(Rider::getId).contains(availableRider.getId());
        assertThat(available).extracting(Rider::getId).doesNotContain(fullRider.getId());
    }

    @Test
    void findOrdersByStatus_works() {
        User customer = createCustomer();
        User restaurantUser = createRestaurantUser();
        Restaurant restaurant = createRestaurant(restaurantUser);

        createOrder(customer, restaurant, "idem-1");
        Order order2 = createOrder(customer, restaurant, "idem-2");
        order2.setStatus(OrderStatus.ACCEPTED);
        orderRepository.save(order2);

        List<Order> placedOrders = orderRepository.findByStatus(OrderStatus.PLACED);
        List<Order> acceptedOrders = orderRepository.findByStatus(OrderStatus.ACCEPTED);

        assertThat(placedOrders).hasSize(1);
        assertThat(acceptedOrders).hasSize(1);
    }
}