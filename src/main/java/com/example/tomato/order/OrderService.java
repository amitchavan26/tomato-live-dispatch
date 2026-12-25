package com.example.tomato.order;

import com.example.tomato.auth.AuthenticatedUser;
import com.example.tomato.auth.SecurityUtils;
import com.example.tomato.auth.User;
import com.example.tomato.auth.UserRepository;
import com.example.tomato.common.ConflictException;
import com.example.tomato.common.ForbiddenException;
import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.dispatch.DispatchOfferRepository;
import com.example.tomato.dispatch.OfferStatus;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final ApplicationEventPublisher eventPublisher;

    public OrderService(
            OrderRepository orderRepository,
            OrderStatusHistoryRepository historyRepository,
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository dispatchOfferRepository,
            ApplicationEventPublisher eventPublisher) {
        this.orderRepository = orderRepository;
        this.historyRepository = historyRepository;
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.eventPublisher = eventPublisher;
    }

    public record CreateOrderResult(OrderResponse order, boolean created) {}

    @Transactional
    public CreateOrderResult createOrder(CreateOrderRequest request, String rawIdempotencyKey) {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        if (actor.role() != UserRole.CUSTOMER) {
            throw new ForbiddenException("Only customers can create orders");
        }

        if (rawIdempotencyKey == null || rawIdempotencyKey.isBlank() || rawIdempotencyKey.length() > 255) {
            throw new IllegalArgumentException("Idempotency-Key header must be non-blank and at most 255 characters");
        }
        String idempotencyKey = rawIdempotencyKey.trim();

        if (!Double.isFinite(request.deliveryLat()) || !Double.isFinite(request.deliveryLng())) {
            throw new IllegalArgumentException("Delivery coordinates must be finite numbers");
        }

        Restaurant restaurant = restaurantRepository.findById(request.restaurantId())
                .orElseThrow(() -> new ResourceNotFoundException("Restaurant not found"));
        if (restaurant.getLatitude() == null || restaurant.getLongitude() == null
                || !Double.isFinite(restaurant.getLatitude()) || !Double.isFinite(restaurant.getLongitude())) {
            throw new ConflictException("Restaurant does not have valid pickup coordinates");
        }

        // Lock customer row to serialize concurrent idempotent order creation for this customer.
        User customer = userRepository.findByIdForUpdate(actor.userId())
                .orElseThrow(() -> new ResourceNotFoundException("Customer not found"));

        BigDecimal normalizedTotal = request.total().setScale(2, RoundingMode.UNNECESSARY);
        String requestHash = fingerprint(request.restaurantId(), normalizedTotal, request.deliveryLat(), request.deliveryLng());

        Optional<Order> existing = orderRepository.findByCustomerAndIdempotencyKey(customer, idempotencyKey);
        if (existing.isPresent()) {
            Order order = existing.get();
            if (!requestHash.equals(order.getRequestHash())) {
                throw new ConflictException("Idempotency-Key already used with a different request");
            }
            return new CreateOrderResult(OrderResponse.from(order), false);
        }

        Order order = new Order(customer, restaurant, normalizedTotal, idempotencyKey);
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setCustomerLatitude(request.deliveryLat());
        order.setCustomerLongitude(request.deliveryLng());
        order.setRequestHash(requestHash);
        order = orderRepository.save(order);

        historyRepository.save(new OrderStatusHistory(
                order, null, OrderStatus.PLACED, customer, "Order placed"));

        return new CreateOrderResult(OrderResponse.from(order), true);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(UUID orderId) {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));

        if (!canViewOrder(actor, order)) {
            throw new ForbiddenException("Access denied to order");
        }
        return OrderResponse.from(order);
    }

    @Transactional
    public OrderResponse updateStatus(UUID orderId, UpdateOrderStatusRequest request) {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));

        OrderStatus current = order.getStatus();
        OrderStatus target = request.status();

        // Always verify authorization before exposing order state/transition errors.
        if (!canViewOrder(actor, order)) {
            throw new ForbiddenException("Access denied to order");
        }
        authorizeStatusTarget(actor, order, current, target);

        if (current == target) {
            throw new ConflictException("Order is already in status " + current);
        }
        if (current == OrderStatus.DELIVERED || current == OrderStatus.CANCELLED) {
            throw new ConflictException("Cannot transition from terminal status " + current);
        }

        switch (target) {
            case ACCEPTED -> {
                if (current != OrderStatus.PLACED) {
                    throw new ConflictException("Illegal status transition from " + current + " to ACCEPTED");
                }
                if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                    throw new ConflictException("Payment must succeed before accepting order");
                }
            }
            case READY -> {
                if (current != OrderStatus.ACCEPTED) {
                    throw new ConflictException("Illegal status transition from " + current + " to READY");
                }
            }
            case PICKED_UP -> {
                if (current != OrderStatus.READY) {
                    throw new ConflictException("Illegal status transition from " + current + " to PICKED_UP");
                }
                if (order.getRider() == null) {
                    throw new ConflictException("Order must have an assigned rider before pickup");
                }
            }
            case DELIVERED -> {
                if (current != OrderStatus.PICKED_UP) {
                    throw new ConflictException("Illegal status transition from " + current + " to DELIVERED");
                }
                releaseRiderCapacity(order);
                invalidatePendingOffer(order.getId());
                order.setNextDispatchAt(null);
            }
            case CANCELLED -> {
                if (current == OrderStatus.PICKED_UP) {
                    throw new ConflictException("Cannot cancel order after pickup");
                }
                releaseRiderCapacity(order);
                invalidatePendingOffer(order.getId());
                order.setNextDispatchAt(null);
            }
            case PLACED -> throw new ConflictException("Illegal status transition to PLACED");
        }

        User actorUser = userRepository.getReferenceById(actor.userId());
        order.setStatus(target);
        order = orderRepository.save(order);

        historyRepository.save(new OrderStatusHistory(
                order, current, target, actorUser, request.reason()));

        if (target == OrderStatus.READY) {
            eventPublisher.publishEvent(new OrderReadyEvent(order.getId()));
        }
        eventPublisher.publishEvent(new OrderStatusChangedEvent(order.getId(), target));

        return OrderResponse.from(order);
    }

    private void authorizeStatusTarget(AuthenticatedUser actor, Order order, OrderStatus current, OrderStatus target) {
        switch (target) {
            case ACCEPTED, READY -> requireRestaurantOrAdmin(actor, order);
            case PICKED_UP, DELIVERED -> requireAssignedRiderOrAdmin(actor, order);
            case CANCELLED -> {
                if (current == OrderStatus.PLACED) {
                    requireCustomerRestaurantOrAdmin(actor, order);
                } else if (actor.role() == UserRole.CUSTOMER) {
                    throw new ForbiddenException("Customer can only cancel while order is PLACED");
                } else if (actor.role() == UserRole.RIDER) {
                    throw new ForbiddenException("Riders cannot cancel orders");
                } else {
                    requireRestaurantOrAdmin(actor, order);
                }
            }
            case PLACED -> {
                if (actor.role() != UserRole.ADMIN) {
                    throw new ForbiddenException("Insufficient permissions");
                }
            }
        }
    }

    private void releaseRiderCapacity(Order order) {
        if (order.getRider() == null) {
            return;
        }
        Rider rider = riderRepository.findByIdForUpdate(order.getRider().getId())
                .orElseThrow(() -> new ResourceNotFoundException("Rider not found"));
        if (rider.getActiveOrders() <= 0) {
            throw new IllegalStateException("Inconsistent rider active_orders (" + rider.getActiveOrders() + ") when releasing capacity for order " + order.getId());
        }
        rider.setActiveOrders(rider.getActiveOrders() - 1);
        riderRepository.save(rider);
    }

    private void invalidatePendingOffer(UUID orderId) {
        dispatchOfferRepository.findPendingByOrderIdForUpdate(orderId).ifPresent(offer -> {
            offer.setStatus(OfferStatus.CANCELLED);
            dispatchOfferRepository.save(offer);
        });
    }

    private static boolean canViewOrder(AuthenticatedUser actor, Order order) {
        if (actor.role() == UserRole.ADMIN) {
            return true;
        }
        if (order.getCustomer().getId().equals(actor.userId())) {
            return true;
        }
        if (order.getRestaurant().getUser().getId().equals(actor.userId())) {
            return true;
        }
        return order.getRider() != null && order.getRider().getUser().getId().equals(actor.userId());
    }

    private static void requireRestaurantOrAdmin(AuthenticatedUser actor, Order order) {
        if (actor.role() == UserRole.ADMIN) {
            return;
        }
        if (actor.role() != UserRole.RESTAURANT
                || !order.getRestaurant().getUser().getId().equals(actor.userId())) {
            throw new ForbiddenException("Only the owning restaurant or an admin can perform this action");
        }
    }

    private static void requireAssignedRiderOrAdmin(AuthenticatedUser actor, Order order) {
        if (actor.role() == UserRole.ADMIN) {
            return;
        }
        if (actor.role() != UserRole.RIDER
                || order.getRider() == null
                || !order.getRider().getUser().getId().equals(actor.userId())) {
            throw new ForbiddenException("Only the assigned rider or an admin can perform this action");
        }
    }

    private static void requireCustomerRestaurantOrAdmin(AuthenticatedUser actor, Order order) {
        if (actor.role() == UserRole.ADMIN) {
            return;
        }
        boolean isCustomer = actor.role() == UserRole.CUSTOMER
                && order.getCustomer().getId().equals(actor.userId());
        boolean isRestaurant = actor.role() == UserRole.RESTAURANT
                && order.getRestaurant().getUser().getId().equals(actor.userId());
        if (!isCustomer && !isRestaurant) {
            throw new ForbiddenException("Access denied to cancel this order");
        }
    }

    private static String fingerprint(UUID restaurantId, BigDecimal total, Double lat, Double lng) {
        String raw = restaurantId + "|" + total.toPlainString() + "|" + lat + "|" + lng;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
