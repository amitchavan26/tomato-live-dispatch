package com.example.tomato.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

@Component
public class AiSupportMetrics {

    private final AtomicLong aiRequests = new AtomicLong();
    private final AtomicLong aiSuccesses = new AtomicLong();
    private final AtomicLong providerCalls = new AtomicLong();
    private final AtomicLong http429Count = new AtomicLong();
    private final AtomicLong http503Count = new AtomicLong();
    private final AtomicLong timeoutCount = new AtomicLong();
    private final AtomicLong fallbackCount = new AtomicLong();
    private final AtomicLong totalLatencyMs = new AtomicLong();

    public void recordRequest() {
        aiRequests.incrementAndGet();
    }

    public void recordSuccess(long latencyMs) {
        aiSuccesses.incrementAndGet();
        totalLatencyMs.addAndGet(Math.max(0L, latencyMs));
    }

    public void recordFallback(long latencyMs) {
        fallbackCount.incrementAndGet();
        totalLatencyMs.addAndGet(Math.max(0L, latencyMs));
    }

    public void recordProviderCall() {
        providerCalls.incrementAndGet();
    }

    public void recordProviderFailure(AiProviderException ex) {
        if (ex.isTimeout()) {
            timeoutCount.incrementAndGet();
        }
        if (ex.getStatusCode() == 429) {
            http429Count.incrementAndGet();
        } else if (ex.getStatusCode() == 503) {
            http503Count.incrementAndGet();
        }
    }

    public Snapshot snapshot() {
        long requests = aiRequests.get();
        long successes = aiSuccesses.get();
        long fallbacks = fallbackCount.get();
        long completed = successes + fallbacks;
        double avgLatencyMs = completed > 0 ? Math.round((totalLatencyMs.get() * 10.0) / completed) / 10.0 : 0.0;
        return new Snapshot(
                requests,
                successes,
                providerCalls.get(),
                http429Count.get(),
                http503Count.get(),
                timeoutCount.get(),
                fallbacks,
                avgLatencyMs
        );
    }

    public record Snapshot(
            @JsonProperty("ai_requests") long aiRequests,
            @JsonProperty("ai_successes") long aiSuccesses,
            @JsonProperty("provider_calls") long providerCalls,
            @JsonProperty("http_429_count") long http429Count,
            @JsonProperty("http_503_count") long http503Count,
            @JsonProperty("timeout_count") long timeoutCount,
            @JsonProperty("fallback_count") long fallbackCount,
            @JsonProperty("average_latency_ms") double averageLatencyMs
    ) {
    }
}
