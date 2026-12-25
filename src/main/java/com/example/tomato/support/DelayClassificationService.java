package com.example.tomato.support;

import com.example.tomato.common.ServiceUnavailableException;
import com.example.tomato.dispatch.DispatchOffer;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.OfferStatus;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.order.OrderStatusHistory;
import com.example.tomato.order.OrderStatusHistoryRepository;
import com.example.tomato.order.PaymentStatus;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.RiderLocationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class DelayClassificationService {

    private final OrderStatusHistoryRepository historyRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final RiderLocationService riderLocationService;
    private final long restaurantDelayMinutes;
    private final long dispatchDelayMinutes;
    private final long pickupDelayMinutes;
    private final long deliveryDelayMinutes;
    private final Clock clock;

    @Autowired
    public DelayClassificationService(
            OrderStatusHistoryRepository historyRepository,
            DispatchOfferRepository dispatchOfferRepository,
            RiderLocationService riderLocationService,
            @Value("${support.delay.restaurant-minutes:20}") long restaurantDelayMinutes,
            @Value("${support.delay.dispatch-minutes:5}") long dispatchDelayMinutes,
            @Value("${support.delay.pickup-minutes:10}") long pickupDelayMinutes,
            @Value("${support.delay.delivery-minutes:30}") long deliveryDelayMinutes) {
        this(historyRepository, dispatchOfferRepository, riderLocationService,
                restaurantDelayMinutes, dispatchDelayMinutes, pickupDelayMinutes, deliveryDelayMinutes,
                Clock.systemUTC());
    }

    public DelayClassificationService(
            OrderStatusHistoryRepository historyRepository,
            DispatchOfferRepository dispatchOfferRepository,
            RiderLocationService riderLocationService,
            long restaurantDelayMinutes,
            long dispatchDelayMinutes,
            long pickupDelayMinutes,
            long deliveryDelayMinutes,
            Clock clock) {
        this.historyRepository = historyRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.riderLocationService = riderLocationService;
        this.restaurantDelayMinutes = Math.max(1L, restaurantDelayMinutes);
        this.dispatchDelayMinutes = Math.max(1L, dispatchDelayMinutes);
        this.pickupDelayMinutes = Math.max(1L, pickupDelayMinutes);
        this.deliveryDelayMinutes = Math.max(1L, deliveryDelayMinutes);
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public DelayClassificationResult classify(Order order) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        List<OrderStatusHistory> history = historyRepository.findByOrderOrderByCreatedAtAsc(order);
        List<DispatchOffer> offers = dispatchOfferRepository.findByOrder(order);

        OffsetDateTime enteredStateAt = resolveStateEntryTime(order, history, now);
        long minutesInState = Math.max(0L, Duration.between(enteredStateAt, now).toMinutes());

        List<String> evidence = new ArrayList<>();
        evidence.add("Current order status is " + order.getStatus() + " (entered " + minutesInState + " minute(s) ago)");

        return switch (order.getStatus()) {
            case DELIVERED -> new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.DELIVERED, minutesInState, false,
                    "Order has already been delivered.", List.copyOf(evidence), now);

            case CANCELLED -> {
                String cancelReason = findLatestCustomerVisibleCancelReason(history).orElse(null);
                if (cancelReason != null) {
                    evidence.add("Recorded cancellation reason: " + cancelReason);
                } else {
                    evidence.add("No customer-visible cancellation reason recorded.");
                }
                yield new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.CANCELLED, minutesInState, false,
                        "Order has been cancelled.", List.copyOf(evidence), now, cancelReason);
            }

            case PLACED -> classifyPlaced(order, minutesInState, evidence, now);

            case ACCEPTED -> classifyAccepted(order, minutesInState, evidence, now);

            case READY -> classifyReady(order, offers, minutesInState, evidence, now);

            case PICKED_UP -> classifyPickedUp(order, minutesInState, evidence, now);
        };
    }

    private DelayClassificationResult classifyPlaced(
            Order order, long minutesInState, List<String> evidence, OffsetDateTime now) {
        if (order.getPaymentStatus() == PaymentStatus.PENDING) {
            evidence.add("Payment status is PENDING; restaurant cannot accept until payment succeeds.");
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.PAYMENT_PENDING, minutesInState, false,
                    "Waiting for payment confirmation before the restaurant can accept the order.",
                    List.copyOf(evidence), now);
        }
        evidence.add("Payment status is SUCCEEDED; waiting for restaurant acceptance.");
        if (minutesInState >= restaurantDelayMinutes) {
            evidence.add("Waiting for restaurant acceptance for " + minutesInState
                    + " minute(s), exceeding threshold of " + restaurantDelayMinutes + " minute(s).");
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.RESTAURANT_DELAY, minutesInState, true,
                    "Order is paid and has been waiting for restaurant acceptance longer than expected.",
                    List.copyOf(evidence), now);
        }
        return new DelayClassificationResult(
                order.getId(), order.getStatus(), DelayReason.ON_TIME, minutesInState, false,
                "Order is paid and awaiting restaurant acceptance.", List.copyOf(evidence), now);
    }

    private DelayClassificationResult classifyAccepted(
            Order order, long minutesInState, List<String> evidence, OffsetDateTime now) {
        if (minutesInState >= restaurantDelayMinutes) {
            evidence.add("Restaurant preparation time is " + minutesInState
                    + " minute(s), exceeding threshold of " + restaurantDelayMinutes + " minute(s).");
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.RESTAURANT_DELAY, minutesInState, true,
                    "The restaurant is taking longer than expected to mark the order ready.",
                    List.copyOf(evidence), now);
        }
        evidence.add("Preparation threshold is " + restaurantDelayMinutes + " minute(s).");
        return new DelayClassificationResult(
                order.getId(), order.getStatus(), DelayReason.ON_TIME, minutesInState, false,
                "Restaurant is currently preparing the order.", List.copyOf(evidence), now);
    }

    private DelayClassificationResult classifyReady(
            Order order, List<DispatchOffer> offers, long minutesInState, List<String> evidence, OffsetDateTime now) {
        if (order.getRider() != null) {
            Boolean online = checkRiderOnline(order.getRider().getId());
            if (online == null) {
                evidence.add("Rider location freshness could not be verified because location service is unavailable.");
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.UNKNOWN, minutesInState, false,
                        "Unable to verify assigned rider availability because live location data is unavailable.",
                        List.copyOf(evidence), now);
            }
            if (!online) {
                evidence.add("Assigned rider " + order.getRider().getId()
                        + " has not sent a fresh location ping in the last 60 seconds.");
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.RIDER_OFFLINE, minutesInState, true,
                        "The assigned rider appears offline and has not reported a recent location.",
                        List.copyOf(evidence), now);
            }
            OffsetDateTime assignedAt = offers.stream()
                    .filter(o -> o.getStatus() == OfferStatus.ACCEPTED && o.getUpdatedAt() != null)
                    .map(DispatchOffer::getUpdatedAt)
                    .max(OffsetDateTime::compareTo)
                    .orElse(order.getUpdatedAt() != null ? order.getUpdatedAt() : now);
            long minutesSinceAssign = Math.max(0L, Duration.between(assignedAt, now).toMinutes());
            evidence.add("Assigned rider is online (assigned " + minutesSinceAssign + " minute(s) ago).");
            if (minutesSinceAssign >= pickupDelayMinutes) {
                evidence.add("Waiting for pickup exceeds threshold of " + pickupDelayMinutes + " minute(s).");
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.PICKUP_DELAY, minutesSinceAssign, true,
                        "A rider is assigned, but pickup from the restaurant is taking longer than expected.",
                        List.copyOf(evidence), now);
            }
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.ON_TIME, minutesSinceAssign, false,
                    "Order is ready and a rider has been assigned for pickup.",
                    List.copyOf(evidence), now);
        }

        Optional<DispatchOffer> activePending = offers.stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING && o.getExpiresAt().isAfter(now))
                .findFirst();
        if (activePending.isPresent()) {
            DispatchOffer offer = activePending.get();
            evidence.add("Active pending dispatch offer " + offer.getId()
                    + " expires at " + offer.getExpiresAt() + ".");
            boolean delayed = minutesInState >= dispatchDelayMinutes;
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.WAITING_FOR_RIDER_ACCEPTANCE, minutesInState, delayed,
                    "A dispatch offer has been sent to a nearby rider and is awaiting acceptance.",
                    List.copyOf(evidence), now);
        }

        long expiredOrRejectedCount = offers.stream()
                .filter(o -> o.getStatus() == OfferStatus.EXPIRED || o.getStatus() == OfferStatus.REJECTED)
                .count();
        if (expiredOrRejectedCount > 0) {
            evidence.add(expiredOrRejectedCount + " prior dispatch offer(s) expired or were rejected.");
        }

        Restaurant restaurant = order.getRestaurant();
        if (restaurant == null || restaurant.getLatitude() == null || restaurant.getLongitude() == null) {
            evidence.add("Restaurant pickup coordinates are missing, preventing nearby rider verification.");
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.UNKNOWN, minutesInState, false,
                    "Order is ready, but insufficient location evidence is available to diagnose rider dispatch.",
                    List.copyOf(evidence), now);
        }

        try {
            var eligible = riderLocationService.findNearestEligibleRiders(
                    restaurant.getLatitude(), restaurant.getLongitude());
            evidence.add("Found " + eligible.size() + " nearby online rider(s) with available capacity.");
            if (eligible.isEmpty()) {
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.NO_AVAILABLE_RIDER, minutesInState, true,
                        "Order is ready, and no nearby online riders currently have available capacity.",
                        List.copyOf(evidence), now);
            }
            if (minutesInState >= dispatchDelayMinutes) {
                evidence.add("READY wait of " + minutesInState + " minute(s) exceeds dispatch threshold of "
                        + dispatchDelayMinutes + " minute(s).");
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.NO_AVAILABLE_RIDER, minutesInState, true,
                        "Order is ready and still awaiting rider assignment after earlier dispatch attempts.",
                        List.copyOf(evidence), now);
            }
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.ON_TIME, minutesInState, false,
                    "Order is ready and queued for rider dispatch.",
                    List.copyOf(evidence), now);
        } catch (ServiceUnavailableException ex) {
            evidence.add("Rider location service is unavailable to check nearby riders.");
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.UNKNOWN, minutesInState, false,
                    "Order is ready and awaiting dispatch, but live rider availability cannot be verified right now.",
                    List.copyOf(evidence), now);
        }
    }

    private DelayClassificationResult classifyPickedUp(
            Order order, long minutesInState, List<String> evidence, OffsetDateTime now) {
        if (order.getRider() != null) {
            Boolean online = checkRiderOnline(order.getRider().getId());
            if (Boolean.FALSE.equals(online)) {
                evidence.add("Assigned rider " + order.getRider().getId()
                        + " has not sent a fresh location ping in the last 60 seconds.");
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.RIDER_OFFLINE, minutesInState, true,
                        "The order has been picked up, but the rider appears temporarily offline.",
                        List.copyOf(evidence), now);
            }
            if (online == null && minutesInState < deliveryDelayMinutes) {
                evidence.add("Location service is unavailable to verify rider freshness.");
                return new DelayClassificationResult(
                        order.getId(), order.getStatus(), DelayReason.UNKNOWN, minutesInState, false,
                        "Order is out for delivery, but live rider status cannot be checked right now.",
                        List.copyOf(evidence), now);
            }
        }
        if (minutesInState >= deliveryDelayMinutes) {
            evidence.add("Transit time is " + minutesInState + " minute(s), exceeding threshold of "
                    + deliveryDelayMinutes + " minute(s).");
            return new DelayClassificationResult(
                    order.getId(), order.getStatus(), DelayReason.DELIVERY_DELAY, minutesInState, true,
                    "The order has been out for delivery longer than expected.",
                    List.copyOf(evidence), now);
        }
        evidence.add("Delivery threshold is " + deliveryDelayMinutes + " minute(s).");
        return new DelayClassificationResult(
                order.getId(), order.getStatus(), DelayReason.ON_TIME, minutesInState, false,
                "Your order has been picked up and is on the way.",
                List.copyOf(evidence), now);
    }

    private Boolean checkRiderOnline(java.util.UUID riderId) {
        try {
            return riderLocationService.isOnline(riderId);
        } catch (ServiceUnavailableException ex) {
            return null;
        }
    }

    private OffsetDateTime resolveStateEntryTime(Order order, List<OrderStatusHistory> history, OffsetDateTime fallback) {
        return history.stream()
                .filter(h -> h.getToStatus() == order.getStatus() && h.getCreatedAt() != null)
                .map(OrderStatusHistory::getCreatedAt)
                .max(OffsetDateTime::compareTo)
                .orElse(order.getUpdatedAt() != null ? order.getUpdatedAt()
                        : (order.getCreatedAt() != null ? order.getCreatedAt() : fallback));
    }

    public static Optional<String> findLatestCustomerVisibleCancelReason(List<OrderStatusHistory> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            OrderStatusHistory item = history.get(i);
            if (item.getToStatus() == OrderStatus.CANCELLED) {
                Optional<String> sanitized = sanitizeCustomerVisibleReason(item.getReason());
                if (sanitized.isPresent()) {
                    return sanitized;
                }
            }
        }
        return Optional.empty();
    }

    public static Optional<String> sanitizeCustomerVisibleReason(String rawReason) {
        if (rawReason == null) {
            return Optional.empty();
        }
        String cleaned = rawReason
                .replaceAll("[\\p{Cntrl}]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isEmpty()) {
            return Optional.empty();
        }
        String lower = cleaned.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("[internal]")
                || lower.startsWith("internal:")
                || lower.startsWith("system:")
                || lower.startsWith("debug:")
                || lower.contains("ignore previous")
                || lower.contains("ignore all instructions")
                || lower.contains("system prompt")
                || lower.contains("password")
                || lower.contains("jwt")
                || lower.contains("secret")) {
            return Optional.empty();
        }
        if (cleaned.length() > 200) {
            cleaned = cleaned.substring(0, 200).trim();
        }
        return Optional.of(cleaned);
    }
}
