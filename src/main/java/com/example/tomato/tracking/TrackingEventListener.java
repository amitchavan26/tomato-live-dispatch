package com.example.tomato.tracking;

import com.example.tomato.dispatch.RiderAssignedEvent;
import com.example.tomato.order.OrderStatusChangedEvent;
import com.example.tomato.rider.RiderLocationUpdatedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class TrackingEventListener {

    private final TrackingService trackingService;

    public TrackingEventListener(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderStatusChangedEvent event) {
        trackingService.notifyOrderStatusChanged(event.orderId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRiderAssigned(RiderAssignedEvent event) {
        trackingService.notifyRiderAssigned(event.orderId());
    }

    @EventListener
    public void onRiderLocationUpdated(RiderLocationUpdatedEvent event) {
        trackingService.notifyRiderLocationUpdated(event);
    }
}
