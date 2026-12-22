package com.example.tomato.rider;

import com.example.tomato.auth.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface RiderRepository extends JpaRepository<Rider, UUID> {
    Optional<Rider> findByUser(User user);

    @Query("SELECT r FROM Rider r WHERE r.activeOrders < r.capacity")
    List<Rider> findByActiveOrdersLessThanCapacity();
}