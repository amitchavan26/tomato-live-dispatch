package com.example.tomato.dispatch;

import com.example.tomato.auth.AuthenticatedUser;
import com.example.tomato.auth.SecurityUtils;
import com.example.tomato.common.ConflictException;
import com.example.tomato.common.ForbiddenException;
import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.order.*;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderCandidate;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final RiderLocationService riderLocationService;
    private final ApplicationEventPublisher eventPublisher;
    private final long offerTtlSeconds;
    private final long noRiderBackoffMs;
    private Clock clock = Clock.systemUTC();

    public DispatchService(
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository dispatchOfferRepository,
            RiderLocationService riderLocationService,
            ApplicationEventPublisher eventPublisher,
            @Value("${dispatch.offer-ttl-seconds:30}") long offerTtlSeconds,
            @Value("${dispatch.no-rider-backoff-ms:3000}") long noRiderBackoffMs) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.riderLocationService = riderLocationService;
        this.eventPublisher = eventPublisher;
        this.offerTtlSeconds = offerTtlSeconds;
        this.noRiderBackoffMs = noRiderBackoffMs;
    }

    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    @Transactional
    public Optional<UUID> dispatchOrder(UUID orderId) {
        // Lock Order first (global lock order: Order -> Rider -> DispatchOffer)
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            return Optional.empty();
        }
        if (order.getStatus() != OrderStatus.READY
                || order.getPaymentStatus() != PaymentStatus.SUCCEEDED
                || order.getRider() != null) {
            return Optional.empty();
        }

        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);

        Optional<DispatchOffer> existingPending = dispatchOfferRepository.findPendingByOrderIdForUpdate(orderId);
        if (existingPending.isPresent()) {
            DispatchOffer pending = existingPending.get();
            if (!pending.isExpiredAt(now)) {
                return Optional.empty();
            }
            // Expired pending offer not yet swept: mark EXPIRED before creating next offer.
            pending.setStatus(OfferStatus.EXPIRED);
            dispatchOfferRepository.saveAndFlush(pending);
        }

        Restaurant restaurant = order.getRestaurant();
        if (restaurant.getLatitude() == null || restaurant.getLongitude() == null) {
            log.warn("Cannot dispatch order {}: restaurant {} missing coordinates", orderId, restaurant.getId());
            return Optional.empty();
        }

        List<RiderCandidate> candidates = riderLocationService.findNearestEligibleRiders(
                restaurant.getLatitude(), restaurant.getLongitude());

        Set<UUID> timedOutInCycle = new HashSet<>(
                dispatchOfferRepository.findExpiredRiderIdsForOrderCycle(orderId, order.getDispatchCycle()));

        List<RiderCandidate> freshCandidates = candidates.stream()
                .filter(c -> !timedOutInCycle.contains(c.riderId()))
                .toList();

        for (RiderCandidate candidate : freshCandidates) {
            if (!riderLocationService.isOnline(candidate.riderId())) {
                continue;
            }
            Rider rider = riderRepository.findByIdForUpdate(candidate.riderId()).orElse(null);
            if (rider == null) {
                continue;
            }
            long pendingForRider = dispatchOfferRepository.countValidPendingByRider(rider.getId(), now);
            int availableSlots = rider.getCapacity() - rider.getActiveOrders() - (int) pendingForRider;
            if (availableSlots <= 0) {
                continue;
            }

            OffsetDateTime expiresAt = now.plusSeconds(offerTtlSeconds);
            DispatchOffer offer = new DispatchOffer(order, rider, expiresAt, order.getDispatchCycle());
            offer = dispatchOfferRepository.saveAndFlush(offer);
            order.setNextDispatchAt(null);
            orderRepository.save(order);
            return Optional.of(offer.getId());
        }

        // No offer issued: if all nearby candidates already timed out this cycle, advance cycle for bounded retry.
        if (!candidates.isEmpty() && freshCandidates.isEmpty()) {
            order.setDispatchCycle(order.getDispatchCycle() + 1);
        }
        order.setNextDispatchAt(now.plusNanos(noRiderBackoffMs * 1_000_000L));
        orderRepository.save(order);
        return Optional.empty();
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getRiderOffers(UUID riderId) {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        if (actor.role() != UserRole.RIDER) {
            throw new ForbiddenException("Only riders can view rider offers");
        }
        Rider rider = riderRepository.findById(riderId)
                .orElseThrow(() -> new ResourceNotFoundException("Rider not found"));
        if (!rider.getUser().getId().equals(actor.userId())) {
            throw new ForbiddenException("Cannot view offers for another rider");
        }

        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        List<RiderOffersResponse.OfferItem> items = dispatchOfferRepository.findValidPendingByRider(riderId, now)
                .stream()
                .map(o -> new RiderOffersResponse.OfferItem(o.getId(), o.getOrder().getId(), o.getExpiresAt()))
                .toList();
        return new RiderOffersResponse(items);
    }

    @Transactional
    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId) {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        if (actor.role() != UserRole.RIDER) {
            throw new ForbiddenException("Only riders can accept dispatch offers");
        }

        // Scalar lookups avoid hydrating Rider/Order/DispatchOffer into Hibernate's L1 cache before locking.
        UUID riderOwnerUserId = riderRepository.findOwnerUserIdByRiderId(riderId)
                .orElseThrow(() -> new ResourceNotFoundException("Rider not found"));
        if (!riderOwnerUserId.equals(actor.userId())) {
            throw new ForbiddenException("Cannot accept offers for another rider");
        }

        Object[] ids = dispatchOfferRepository.findOrderAndRiderIdsById(offerId)
                .orElseThrow(() -> new ResourceNotFoundException("Dispatch offer not found"));
        if (ids.length == 1 && ids[0] instanceof Object[] nested) {
            ids = nested;
        }
        UUID orderId = (UUID) ids[0];
        UUID offerRiderId = (UUID) ids[1];
        if (!offerRiderId.equals(riderId)) {
            throw new ForbiddenException("Offer does not belong to this rider");
        }

        // Acquire locks in strict global order: Order -> Rider -> DispatchOffer
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
        Rider rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new ResourceNotFoundException("Rider not found"));
        DispatchOffer offer = dispatchOfferRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ResourceNotFoundException("Dispatch offer not found"));

        // Capture real wall-clock time AFTER lock acquisition (never transaction-start NOW()).
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);

        if (!offer.getRider().getId().equals(rider.getId())) {
            throw new ForbiddenException("Offer does not belong to this rider");
        }
        if (!offer.getOrder().getId().equals(order.getId())) {
            throw new ConflictException("Offer does not match order");
        }
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ConflictException("Offer is no longer pending (status: " + offer.getStatus() + ")");
        }
        if (offer.isExpiredAt(now)) {
            throw new ConflictException("Offer has expired");
        }
        if (order.getStatus() != OrderStatus.READY) {
            throw new ConflictException("Order is not READY for assignment (status: " + order.getStatus() + ")");
        }
        if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw new ConflictException("Order payment has not succeeded");
        }
        if (order.getRider() != null) {
            throw new ConflictException("Order already has an assigned rider");
        }
        if (!riderLocationService.isOnline(rider.getId())) {
            throw new ConflictException("Rider must be online to accept an offer");
        }
        if (rider.getActiveOrders() >= rider.getCapacity()) {
            throw new ConflictException("Rider has no available capacity");
        }

        order.setRider(rider);
        order.setNextDispatchAt(null);
        rider.setActiveOrders(rider.getActiveOrders() + 1);
        offer.setStatus(OfferStatus.ACCEPTED);

        orderRepository.save(order);
        riderRepository.save(rider);
        dispatchOfferRepository.save(offer);

        eventPublisher.publishEvent(new RiderAssignedEvent(order.getId(), rider.getId()));

        return new AcceptOfferResponse(
                offer.getId(),
                order.getId(),
                rider.getId(),
                offer.getStatus().name(),
                order.getStatus().name()
        );
    }

    @Transactional
    public boolean expireOfferIfDue(UUID offerId) {
        Optional<Object[]> rawIds = dispatchOfferRepository.findOrderAndRiderIdsById(offerId);
        if (rawIds.isEmpty()) {
            return false;
        }
        Object[] ids = rawIds.get();
        if (ids.length == 1 && ids[0] instanceof Object[] nested) {
            ids = nested;
        }
        UUID orderId = (UUID) ids[0];
        UUID riderId = (UUID) ids[1];

        // Global lock order: Order -> Rider -> DispatchOffer
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            return false;
        }
        riderRepository.findByIdForUpdate(riderId);
        DispatchOffer offer = dispatchOfferRepository.findByIdForUpdate(offerId).orElse(null);
        if (offer == null || offer.getStatus() != OfferStatus.PENDING) {
            return false;
        }

        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        if (!offer.isExpiredAt(now)) {
            return false;
        }

        offer.setStatus(OfferStatus.EXPIRED);
        dispatchOfferRepository.saveAndFlush(offer);

        if (order.getStatus() == OrderStatus.READY
                && order.getRider() == null
                && order.getPaymentStatus() == PaymentStatus.SUCCEEDED) {
            eventPublisher.publishEvent(new OrderReadyEvent(order.getId()));
        }
        return true;
    }
}
