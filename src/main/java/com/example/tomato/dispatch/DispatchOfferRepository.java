package com.example.tomato.dispatch;

import com.example.tomato.order.Order;
import com.example.tomato.rider.Rider;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, UUID> {
    List<DispatchOffer> findByOrder(Order order);
    List<DispatchOffer> findByRider(Rider rider);
    List<DispatchOffer> findByStatus(OfferStatus status);
    
    @Query("SELECT o FROM DispatchOffer o WHERE o.order = :order AND o.status = :status")
    Optional<DispatchOffer> findByOrderAndStatus(Order order, OfferStatus status);
    
    @Query("SELECT o FROM DispatchOffer o WHERE o.rider = :rider AND o.status = :status")
    List<DispatchOffer> findByRiderAndStatus(Rider rider, OfferStatus status);
}