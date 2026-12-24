package com.example.tomato.dispatch;

import com.example.tomato.order.Order;
import com.example.tomato.rider.Rider;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, UUID> {
    List<DispatchOffer> findByOrder(Order order);
    List<DispatchOffer> findByRider(Rider rider);
    List<DispatchOffer> findByStatus(OfferStatus status);

    @Query("SELECT o FROM DispatchOffer o WHERE o.order = :order AND o.status = :status")
    Optional<DispatchOffer> findByOrderAndStatus(@Param("order") Order order, @Param("status") OfferStatus status);

    @Query("SELECT o FROM DispatchOffer o WHERE o.rider = :rider AND o.status = :status")
    List<DispatchOffer> findByRiderAndStatus(@Param("rider") Rider rider, @Param("status") OfferStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOffer o WHERE o.id = :id")
    Optional<DispatchOffer> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOffer o WHERE o.order.id = :orderId AND o.status = 'PENDING'")
    Optional<DispatchOffer> findPendingByOrderIdForUpdate(@Param("orderId") UUID orderId);

    @Query("""
            SELECT o FROM DispatchOffer o
            WHERE o.rider.id = :riderId
              AND o.status = 'PENDING'
              AND o.expiresAt > :now
            ORDER BY o.createdAt ASC
            """)
    List<DispatchOffer> findValidPendingByRider(@Param("riderId") UUID riderId, @Param("now") OffsetDateTime now);

    @Query("""
            SELECT COUNT(o) FROM DispatchOffer o
            WHERE o.rider.id = :riderId
              AND o.status = 'PENDING'
              AND o.expiresAt > :now
            """)
    long countValidPendingByRider(@Param("riderId") UUID riderId, @Param("now") OffsetDateTime now);

    @Query("""
            SELECT o.id FROM DispatchOffer o
            WHERE o.status = 'PENDING'
              AND o.expiresAt <= :now
            ORDER BY o.expiresAt ASC
            """)
    List<UUID> findExpiredPendingOfferIds(@Param("now") OffsetDateTime now, Pageable pageable);

    @Query("""
            SELECT o.rider.id FROM DispatchOffer o
            WHERE o.order.id = :orderId
              AND o.attemptCycle = :cycle
              AND o.status = 'EXPIRED'
            """)
    List<UUID> findExpiredRiderIdsForOrderCycle(@Param("orderId") UUID orderId, @Param("cycle") int cycle);

    @Query("SELECT o.order.id, o.rider.id FROM DispatchOffer o WHERE o.id = :offerId")
    Optional<Object[]> findOrderAndRiderIdsById(@Param("offerId") UUID offerId);
}
