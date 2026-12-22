package com.example.tomato.order;

import com.example.tomato.auth.User;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.Rider;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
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
}