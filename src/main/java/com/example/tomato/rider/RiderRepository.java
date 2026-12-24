package com.example.tomato.rider;

import com.example.tomato.auth.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface RiderRepository extends JpaRepository<Rider, UUID> {
    Optional<Rider> findByUser(User user);

    @Query("SELECT r FROM Rider r WHERE r.activeOrders < r.capacity")
    List<Rider> findByActiveOrdersLessThanCapacity();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Rider r WHERE r.id = :id")
    Optional<Rider> findByIdForUpdate(@Param("id") UUID id);

    @Query("SELECT r FROM Rider r WHERE r.id IN :ids AND r.activeOrders < r.capacity")
    List<Rider> findAvailableByIds(@Param("ids") List<UUID> ids);

    @Query("SELECT r.user.id FROM Rider r WHERE r.id = :riderId")
    Optional<UUID> findOwnerUserIdByRiderId(@Param("riderId") UUID riderId);
}