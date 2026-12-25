package com.example.tomato;

import com.example.tomato.auth.User;
import com.example.tomato.support.DelayClassificationResult;
import com.example.tomato.support.DelayClassificationService;
import com.example.tomato.support.DelayReason;
import com.example.tomato.common.ServiceUnavailableException;
import com.example.tomato.dispatch.DispatchOffer;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.OfferStatus;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.order.OrderStatusHistory;
import com.example.tomato.order.OrderStatusHistoryRepository;
import com.example.tomato.order.PaymentStatus;
import com.example.tomato.order.UserRole;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DelayClassificationTest {

    private static final Instant NOW_INSTANT = Instant.parse("2026-12-25T10:00:00Z");
    private static final OffsetDateTime NOW = OffsetDateTime.ofInstant(NOW_INSTANT, ZoneOffset.UTC);

    @Mock OrderStatusHistoryRepository historyRepository;
    @Mock DispatchOfferRepository offerRepository;
    @Mock RiderLocationService locationService;

    private DelayClassificationService service;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(NOW_INSTANT, ZoneOffset.UTC);
        service = new DelayClassificationService(
                historyRepository, offerRepository, locationService,
                20, 5, 10, 30, fixedClock
        );
    }

    @Test
    void placedWithPendingPaymentIsClassifiedAsPaymentPending() {
        Order order = createOrder(OrderStatus.PLACED, PaymentStatus.PENDING, null);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, null, OrderStatus.PLACED, NOW.minusMinutes(10))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.PAYMENT_PENDING);
        assertThat(result.delayed()).isFalse();
    }

    @Test
    void acceptedExceedingThresholdIsRestaurantDelay() {
        Order order = createOrder(OrderStatus.ACCEPTED, PaymentStatus.SUCCEEDED, null);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.PLACED, OrderStatus.ACCEPTED, NOW.minusMinutes(25))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.RESTAURANT_DELAY);
        assertThat(result.delayed()).isTrue();
        assertThat(result.minutesInCurrentState()).isEqualTo(25);
    }

    @Test
    void readyWithActivePendingOfferIsWaitingForRiderAcceptance() {
        Order order = createOrder(OrderStatus.READY, PaymentStatus.SUCCEEDED, null);
        Rider rider = createRider();
        DispatchOffer pending = new DispatchOffer(order, rider, NOW.plusSeconds(20));
        ReflectionTestUtils.setField(pending, "id", UUID.randomUUID());

        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.ACCEPTED, OrderStatus.READY, NOW.minusMinutes(1))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of(pending));

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.WAITING_FOR_RIDER_ACCEPTANCE);
        assertThat(result.delayed()).isFalse();
    }

    @Test
    void readyWithoutEligibleRidersIsNoAvailableRider() {
        Order order = createOrder(OrderStatus.READY, PaymentStatus.SUCCEEDED, null);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.ACCEPTED, OrderStatus.READY, NOW.minusMinutes(6))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());
        when(locationService.findNearestEligibleRiders(18.5204, 73.8567)).thenReturn(List.of());

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.NO_AVAILABLE_RIDER);
        assertThat(result.delayed()).isTrue();
    }

    @Test
    void readyWithAssignedOfflineRiderIsRiderOffline() {
        Rider rider = createRider();
        Order order = createOrder(OrderStatus.READY, PaymentStatus.SUCCEEDED, rider);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.ACCEPTED, OrderStatus.READY, NOW.minusMinutes(4))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());
        when(locationService.isOnline(rider.getId())).thenReturn(false);

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.RIDER_OFFLINE);
        assertThat(result.delayed()).isTrue();
    }

    @Test
    void readyWithAssignedOnlineRiderExceedingPickupThresholdIsPickupDelay() {
        Rider rider = createRider();
        Order order = createOrder(OrderStatus.READY, PaymentStatus.SUCCEEDED, rider);
        DispatchOffer acceptedOffer = new DispatchOffer(order, rider, NOW.minusMinutes(10));
        acceptedOffer.setStatus(OfferStatus.ACCEPTED);
        ReflectionTestUtils.setField(acceptedOffer, "updatedAt", NOW.minusMinutes(12));

        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.ACCEPTED, OrderStatus.READY, NOW.minusMinutes(13))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of(acceptedOffer));
        when(locationService.isOnline(rider.getId())).thenReturn(true);

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.PICKUP_DELAY);
        assertThat(result.delayed()).isTrue();
    }

    @Test
    void pickedUpWithinThresholdAndOnlineIsOnTime() {
        Rider rider = createRider();
        Order order = createOrder(OrderStatus.PICKED_UP, PaymentStatus.SUCCEEDED, rider);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.READY, OrderStatus.PICKED_UP, NOW.minusMinutes(8))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());
        when(locationService.isOnline(rider.getId())).thenReturn(true);

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.ON_TIME);
        assertThat(result.delayed()).isFalse();
    }

    @Test
    void pickedUpExceedingThresholdIsDeliveryDelay() {
        Rider rider = createRider();
        Order order = createOrder(OrderStatus.PICKED_UP, PaymentStatus.SUCCEEDED, rider);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.READY, OrderStatus.PICKED_UP, NOW.minusMinutes(35))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());
        when(locationService.isOnline(rider.getId())).thenReturn(true);

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.DELIVERY_DELAY);
        assertThat(result.delayed()).isTrue();
    }

    @Test
    void deliveredAndCancelledReturnTerminalCategories() {
        Order delivered = createOrder(OrderStatus.DELIVERED, PaymentStatus.SUCCEEDED, createRider());
        when(historyRepository.findByOrderOrderByCreatedAtAsc(delivered)).thenReturn(List.of(
                history(delivered, OrderStatus.PICKED_UP, OrderStatus.DELIVERED, NOW.minusMinutes(5))
        ));
        when(offerRepository.findByOrder(delivered)).thenReturn(List.of());

        assertThat(service.classify(delivered).delayReason()).isEqualTo(DelayReason.DELIVERED);

        Order cancelled = createOrder(OrderStatus.CANCELLED, PaymentStatus.PENDING, null);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(cancelled)).thenReturn(List.of(
                history(cancelled, OrderStatus.PLACED, OrderStatus.CANCELLED, NOW.minusMinutes(2))
        ));
        when(offerRepository.findByOrder(cancelled)).thenReturn(List.of());

        DelayClassificationResult cancelledRes = service.classify(cancelled);
        assertThat(cancelledRes.delayReason()).isEqualTo(DelayReason.CANCELLED);
        assertThat(cancelledRes.cancellationReason()).isNull();
    }

    @Test
    void cancelledWithCustomerVisibleAndInternalReasonsFiltersSafely() {
        Order cancelled = createOrder(OrderStatus.CANCELLED, PaymentStatus.SUCCEEDED, null);
        OrderStatusHistory internalOnly = history(cancelled, OrderStatus.PLACED, OrderStatus.CANCELLED, NOW.minusMinutes(1));
        ReflectionTestUtils.setField(internalOnly, "reason", "[INTERNAL] restaurant api token expired");
        when(historyRepository.findByOrderOrderByCreatedAtAsc(cancelled)).thenReturn(List.of(internalOnly));
        when(offerRepository.findByOrder(cancelled)).thenReturn(List.of());

        assertThat(service.classify(cancelled).cancellationReason()).isNull();

        OrderStatusHistory customerVisible = history(cancelled, OrderStatus.PLACED, OrderStatus.CANCELLED, NOW.minusMinutes(1));
        ReflectionTestUtils.setField(customerVisible, "reason", "restaurant was unable to fulfil the order\n\t");
        when(historyRepository.findByOrderOrderByCreatedAtAsc(cancelled)).thenReturn(List.of(customerVisible));

        assertThat(service.classify(cancelled).cancellationReason())
                .isEqualTo("restaurant was unable to fulfil the order");
    }

    @Test
    void readyWithAssignedRiderUsesFactualAssignmentWordingWithoutUnsupportedMovement() {
        Rider rider = createRider();
        Order order = createOrder(OrderStatus.READY, PaymentStatus.SUCCEEDED, rider);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.ACCEPTED, OrderStatus.READY, NOW.minusMinutes(2))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());
        when(locationService.isOnline(rider.getId())).thenReturn(true);

        DelayClassificationResult result = service.classify(order);
        assertThat(result.summary()).contains("assigned for pickup");
        assertThat(result.summary().toLowerCase()).doesNotContain("heading");
    }

    @Test
    void redisUnavailableReturnsUnknownWhenEvidenceIsInsufficient() {
        Order order = createOrder(OrderStatus.READY, PaymentStatus.SUCCEEDED, null);
        when(historyRepository.findByOrderOrderByCreatedAtAsc(order)).thenReturn(List.of(
                history(order, OrderStatus.ACCEPTED, OrderStatus.READY, NOW.minusMinutes(2))
        ));
        when(offerRepository.findByOrder(order)).thenReturn(List.of());
        when(locationService.findNearestEligibleRiders(18.5204, 73.8567))
                .thenThrow(new ServiceUnavailableException("Redis down", new RuntimeException("conn")));

        DelayClassificationResult result = service.classify(order);

        assertThat(result.delayReason()).isEqualTo(DelayReason.UNKNOWN);
        assertThat(result.delayed()).isFalse();
    }

    private Order createOrder(OrderStatus status, PaymentStatus paymentStatus, Rider rider) {
        User customer = new User("c@test.com", "hash", UserRole.CUSTOMER);
        ReflectionTestUtils.setField(customer, "id", UUID.randomUUID());

        User restUser = new User("r@test.com", "hash", UserRole.RESTAURANT);
        ReflectionTestUtils.setField(restUser, "id", UUID.randomUUID());

        Restaurant restaurant = new Restaurant(restUser, "Spice Kitchen");
        ReflectionTestUtils.setField(restaurant, "id", UUID.randomUUID());
        restaurant.setLatitude(18.5204);
        restaurant.setLongitude(73.8567);

        Order order = new Order(customer, restaurant, new BigDecimal("250.00"), "key-1");
        ReflectionTestUtils.setField(order, "id", UUID.randomUUID());
        order.setStatus(status);
        order.setPaymentStatus(paymentStatus);
        order.setRider(rider);
        order.setCustomerLatitude(18.5300);
        order.setCustomerLongitude(73.8600);
        return order;
    }

    private Rider createRider() {
        User riderUser = new User("rider@test.com", "hash", UserRole.RIDER);
        ReflectionTestUtils.setField(riderUser, "id", UUID.randomUUID());
        Rider rider = new Rider(riderUser, 2);
        ReflectionTestUtils.setField(rider, "id", UUID.randomUUID());
        return rider;
    }

    private OrderStatusHistory history(Order order, OrderStatus from, OrderStatus to, OffsetDateTime at) {
        OrderStatusHistory item = new OrderStatusHistory(order, from, to, null, null);
        ReflectionTestUtils.setField(item, "createdAt", at);
        return item;
    }
}
