package com.example.tomato.dispatch;

import jakarta.annotation.PreDestroy;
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
public class OfferExpirationService {

    private static final int BATCH_SIZE = 50;

    private final DispatchOfferRepository dispatchOfferRepository;
    private final DispatchService dispatchService;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private Clock clock = Clock.systemUTC();

    public OfferExpirationService(
            DispatchOfferRepository dispatchOfferRepository,
            DispatchService dispatchService) {
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.dispatchService = dispatchService;
    }

    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    @PreDestroy
    public void shutdown() {
        active.set(false);
    }

    @Scheduled(fixedDelayString = "${dispatch.expiration-poll-ms:1000}")
    public void sweepExpiredOffers() {
        if (!active.get()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        List<UUID> expiredIds = dispatchOfferRepository
                .findExpiredPendingOfferIds(now, PageRequest.of(0, BATCH_SIZE));
        for (UUID offerId : expiredIds) {
            if (!active.get()) {
                break;
            }
            dispatchService.expireOfferIfDue(offerId);
        }
    }
}
