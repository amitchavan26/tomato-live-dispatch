package com.example.tomato.order;

import com.example.tomato.auth.User;
import com.example.tomato.restaurant.Restaurant;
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
public interface OrderRepository extends JpaRepository<Order, UUID> {
    List<Order> findByCustomer(User customer);
    List<Order> findByRestaurant(Restaurant restaurant);
    List<Order> findByRider(Rider rider);
    List<Order> findByStatus(OrderStatus status);
    Optional<Order> findByCustomerAndIdempotencyKey(User customer, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    record PickupCoords(Double latitude, Double longitude) {}

    @Query("""
            SELECT new com.example.tomato.order.OrderRepository$PickupCoords(
                o.restaurant.latitude, o.restaurant.longitude
            )
            FROM Order o
            WHERE o.id = :id
              AND o.status = 'READY'
              AND o.paymentStatus = 'SUCCEEDED'
              AND o.rider IS NULL
            """)
    Optional<PickupCoords> findPickupCoordinatesIfDispatchable(@Param("id") UUID id);

    @Query("""
            SELECT o FROM Order o
            JOIN FETCH o.customer
            JOIN FETCH o.restaurant
            LEFT JOIN FETCH o.rider
            WHERE o.id = :id
            """)
    Optional<Order> findByIdWithDetails(@Param("id") UUID id);

    @Query("""
            SELECT o.id FROM Order o
            WHERE o.status = 'READY'
              AND o.paymentStatus = 'SUCCEEDED'
              AND o.rider IS NULL
              AND (o.nextDispatchAt IS NULL OR o.nextDispatchAt <= :now)
              AND o.updatedAt <= :staleCutoff
              AND NOT EXISTS (
                  SELECT 1 FROM DispatchOffer d
                  WHERE d.order = o
                    AND d.status = 'PENDING'
                    AND d.expiresAt > :now
              )
            ORDER BY o.createdAt ASC
            """)
    List<UUID> findReadyUnassignedOrderIdsForRecovery(
            @Param("now") OffsetDateTime now,
            @Param("staleCutoff") OffsetDateTime staleCutoff,
            Pageable pageable);
}