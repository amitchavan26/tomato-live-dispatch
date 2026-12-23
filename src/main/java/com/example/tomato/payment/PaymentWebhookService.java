package com.example.tomato.payment;

import com.example.tomato.common.ConflictException;
import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderRepository;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.order.PaymentStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class PaymentWebhookService {

    private static final String PAYMENT_SUCCEEDED = "payment.succeeded";

    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;

    public PaymentWebhookService(
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository) {
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
    }

    @Transactional
    public PaymentWebhookResponse processWebhook(PaymentWebhookRequest request, String rawJsonBody) {
        if (!PAYMENT_SUCCEEDED.equals(request.type())) {
            throw new IllegalArgumentException("Unsupported payment event type: " + request.type());
        }

        // Check existing event_id first for fast idempotent replay / conflict detection.
        Optional<PaymentEvent> existingEvent = paymentEventRepository.findByEventId(request.id());
        if (existingEvent.isPresent()) {
            return handleExistingEvent(existingEvent.get(), request);
        }

        // Lock the target order row to serialize concurrent payment deliveries for the same order.
        Order order = orderRepository.findByIdForUpdate(request.data().orderId())
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));

        // Re-check after acquiring the order lock in case a concurrent request just inserted it.
        Optional<PaymentEvent> afterLock = paymentEventRepository.findByEventId(request.id());
        if (afterLock.isPresent()) {
            return handleExistingEvent(afterLock.get(), request);
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            throw new ConflictException("Cannot process payment for a cancelled order");
        }

        if (request.data().amount().compareTo(order.getTotalAmount()) != 0) {
            throw new ConflictException("Payment amount does not match order total");
        }

        if (order.getPaymentStatus() == PaymentStatus.SUCCEEDED) {
            throw new ConflictException("Order has already been paid by a different event");
        }

        PaymentEvent event = new PaymentEvent(
                request.id(),
                request.type(),
                order,
                request.data().amount(),
                rawJsonBody
        );
        paymentEventRepository.save(event);

        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        orderRepository.save(order);

        return new PaymentWebhookResponse("processed", request.id(), order.getId());
    }

    private static PaymentWebhookResponse handleExistingEvent(PaymentEvent existing, PaymentWebhookRequest request) {
        boolean sameOrder = existing.getOrder().getId().equals(request.data().orderId());
        boolean sameAmount = existing.getAmount().compareTo(request.data().amount()) == 0;
        boolean sameType = existing.getEventType().equals(request.type());
        if (!sameOrder || !sameAmount || !sameType) {
            throw new ConflictException("Event ID already used with a different payment payload");
        }
        return new PaymentWebhookResponse("already_processed", existing.getEventId(), existing.getOrder().getId());
    }
}
