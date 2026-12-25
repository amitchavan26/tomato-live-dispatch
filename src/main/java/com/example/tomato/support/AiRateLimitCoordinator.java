package com.example.tomato.support;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Coordinates single-instance AI concurrency limits, per-minute provider call budgets,
 * and rate-limit cooldown windows without holding any database locks.
 */
@Component
public class AiRateLimitCoordinator {

    private final Semaphore concurrencySemaphore;
    private final int maxProviderRequestsPerMinute;
    private final long acquireTimeoutMs;
    private final long defaultCooldownSeconds;
    private final Clock clock;

    private final Deque<Instant> providerCallTimestamps = new ArrayDeque<>();
    private Instant cooldownUntil = Instant.EPOCH;

    @Autowired
    public AiRateLimitCoordinator(
            @Value("${ai.max-concurrent-requests:2}") int maxConcurrentRequests,
            @Value("${ai.max-provider-requests-per-minute:10}") int maxProviderRequestsPerMinute,
            @Value("${ai.acquire-timeout-ms:250}") long acquireTimeoutMs,
            @Value("${ai.rate-limit-cooldown-seconds:60}") long defaultCooldownSeconds) {
        this(maxConcurrentRequests, maxProviderRequestsPerMinute, acquireTimeoutMs, defaultCooldownSeconds, Clock.systemUTC());
    }

    public AiRateLimitCoordinator(
            int maxConcurrentRequests,
            int maxProviderRequestsPerMinute,
            long acquireTimeoutMs,
            long defaultCooldownSeconds,
            Clock clock) {
        this.concurrencySemaphore = new Semaphore(Math.max(1, maxConcurrentRequests), true);
        this.maxProviderRequestsPerMinute = Math.max(1, maxProviderRequestsPerMinute);
        this.acquireTimeoutMs = Math.max(1L, acquireTimeoutMs);
        this.defaultCooldownSeconds = Math.max(1L, defaultCooldownSeconds);
        this.clock = clock;
    }

    public boolean tryAcquireSupportSlot() {
        try {
            return concurrencySemaphore.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void releaseSupportSlot() {
        concurrencySemaphore.release();
    }

    public synchronized void acquireProviderBudgetOrThrow() {
        Instant now = clock.instant();
        if (now.isBefore(cooldownUntil)) {
            throw new AiProviderException("AI provider is in rate-limit cooldown");
        }
        Instant windowStart = now.minusSeconds(60);
        while (!providerCallTimestamps.isEmpty() && providerCallTimestamps.peekFirst().isBefore(windowStart)) {
            providerCallTimestamps.pollFirst();
        }
        if (providerCallTimestamps.size() >= maxProviderRequestsPerMinute) {
            throw new AiProviderException("Configured AI provider per-minute budget exhausted");
        }
        providerCallTimestamps.addLast(now);
    }

    public synchronized void triggerCooldown(Long retryAfterSeconds) {
        long seconds = retryAfterSeconds != null && retryAfterSeconds > 0
                ? Math.min(retryAfterSeconds, 300L)
                : defaultCooldownSeconds;
        Instant candidate = clock.instant().plusSeconds(seconds);
        if (candidate.isAfter(cooldownUntil)) {
            cooldownUntil = candidate;
        }
    }

    public synchronized boolean isInCooldown() {
        return clock.instant().isBefore(cooldownUntil);
    }

    public synchronized void reset() {
        providerCallTimestamps.clear();
        cooldownUntil = Instant.EPOCH;
    }
}
