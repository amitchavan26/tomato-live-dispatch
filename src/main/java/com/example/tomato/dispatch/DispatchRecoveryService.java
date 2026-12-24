package com.example.tomato.dispatch;

import com.example.tomato.order.OrderRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class DispatchRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(DispatchRecoveryService.class);
    private static final int BATCH_SIZE = 50;

    private final OrderRepository orderRepository;
    private final DispatchJobPublisher jobPublisher;
    private final long recoveryGraceMs;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private Clock clock = Clock.systemUTC();

    public DispatchRecoveryService(
            OrderRepository orderRepository,
            DispatchJobPublisher jobPublisher,
            @Value("${dispatch.recovery-grace-ms:2000}") long recoveryGraceMs) {
        this.orderRepository = orderRepository;
        this.jobPublisher = jobPublisher;
        this.recoveryGraceMs = recoveryGraceMs;
    }

    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    @PreDestroy
    public void shutdown() {
        active.set(false);
    }

    @Scheduled(fixedDelayString = "${dispatch.recovery-poll-ms:3000}")
    public int recoverPendingReadyOrders() {
        if (!active.get()) {
            return 0;
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        OffsetDateTime staleCutoff = now.minusNanos(recoveryGraceMs * 1_000_000L);
        List<UUID> orderIds = orderRepository.findReadyUnassignedOrderIdsForRecovery(
                now, staleCutoff, PageRequest.of(0, BATCH_SIZE));

        int published = 0;
        for (UUID orderId : orderIds) {
            if (jobPublisher.publishDispatchJob(orderId, "recovery") != null) {
                published++;
            }
        }
        if (published > 0) {
            log.debug("Recovered {} READY unassigned orders for dispatch", published);
        }
        return published;
    }
}
