package com.example.tomato.ratelimit;

import com.example.tomato.common.ServiceUnavailableException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Atomic Redis Lua fixed-window API rate limiter with configurable per-endpoint
 * thresholds, Retry-After support, and fail-open behavior when Redis is unavailable.
 */
@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl < 0 then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
                ttl = tonumber(ARGV[2])
            end
            local limit = tonumber(ARGV[1])
            if current > limit then
                local retryAfter = math.max(1, math.ceil(ttl / 1000))
                return {0, 0, retryAfter}
            end
            return {1, limit - current, 0}
            """,
            List.class
    );

    private final StringRedisTemplate redisTemplate;
    private final boolean enabled;
    private final boolean trustProxyHeaders;
    private final boolean failOpen;
    private final long windowSeconds;
    private final int authLimit;
    private final int ordersLimit;
    private final int supportLimit;
    private final int evalLimit;
    private final int riderOffersLimit;
    private final int riderLocationLimit;
    private final int webhookInvalidLimit;

    @Autowired
    public RateLimitService(
            StringRedisTemplate redisTemplate,
            @Value("${rate-limit.enabled:true}") boolean enabled,
            @Value("${rate-limit.trust-proxy-headers:false}") boolean trustProxyHeaders,
            @Value("${rate-limit.fail-open:true}") boolean failOpen,
            @Value("${rate-limit.window-seconds:60}") long windowSeconds,
            @Value("${rate-limit.auth-per-window:600}") int authLimit,
            @Value("${rate-limit.orders-per-window:120}") int ordersLimit,
            @Value("${rate-limit.support-per-window:30}") int supportLimit,
            @Value("${rate-limit.eval-per-window:30}") int evalLimit,
            @Value("${rate-limit.rider-offers-per-window:300}") int riderOffersLimit,
            @Value("${rate-limit.rider-location-per-window:60}") int riderLocationLimit,
            @Value("${rate-limit.webhook-invalid-per-window:30}") int webhookInvalidLimit) {
        this.redisTemplate = redisTemplate;
        this.enabled = enabled;
        this.trustProxyHeaders = trustProxyHeaders;
        this.failOpen = failOpen;
        this.windowSeconds = Math.max(1L, windowSeconds);
        this.authLimit = authLimit;
        this.ordersLimit = ordersLimit;
        this.supportLimit = supportLimit;
        this.evalLimit = evalLimit;
        this.riderOffersLimit = riderOffersLimit;
        this.riderLocationLimit = riderLocationLimit;
        this.webhookInvalidLimit = webhookInvalidLimit;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getAuthLimit() {
        return authLimit;
    }

    public int getOrdersLimit() {
        return ordersLimit;
    }

    public int getSupportLimit() {
        return supportLimit;
    }

    public int getEvalLimit() {
        return evalLimit;
    }

    public int getRiderOffersLimit() {
        return riderOffersLimit;
    }

    public int getRiderLocationLimit() {
        return riderLocationLimit;
    }

    public RateLimitDecision checkLimit(String bucket, String subjectKey, int limit) {
        if (!enabled || limit <= 0) {
            return new RateLimitDecision(true, Math.max(0, limit), 0L);
        }
        String key = "ratelimit:" + bucket + ":" + subjectKey;
        long windowMs = windowSeconds * 1000L;
        try {
            @SuppressWarnings("unchecked")
            List<Object> res = redisTemplate.execute(
                    RATE_LIMIT_SCRIPT,
                    List.of(key),
                    String.valueOf(limit),
                    String.valueOf(windowMs)
            );
            if (res == null || res.size() < 3) {
                return new RateLimitDecision(true, limit, 0L);
            }
            boolean allowed = toLong(res.get(0)) == 1L;
            long remaining = Math.max(0L, toLong(res.get(1)));
            long retryAfter = Math.max(0L, toLong(res.get(2)));
            return new RateLimitDecision(allowed, remaining, retryAfter);
        } catch (DataAccessException ex) {
            if (failOpen) {
                log.warn("Rate limiter failing open due to Redis unavailability ({}): {}", bucket, ex.getClass().getSimpleName());
                return new RateLimitDecision(true, limit, 0L);
            }
            throw new ServiceUnavailableException("Rate limit service unavailable", ex);
        }
    }

    public void checkInvalidWebhookOrThrow(HttpServletRequest request) {
        if (!enabled || webhookInvalidLimit <= 0) {
            return;
        }
        String clientIp = resolveClientIp(request);
        RateLimitDecision decision = checkLimit("webhook_invalid", "ip:" + clientIp, webhookInvalidLimit);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(
                    "Too many invalid webhook requests. Please retry later.", decision.retryAfterSeconds());
        }
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (trustProxyHeaders) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            if (forwardedFor != null && !forwardedFor.isBlank()) {
                String firstHop = forwardedFor.split(",")[0].trim();
                if (!firstHop.isEmpty() && firstHop.length() <= 64) {
                    return firstHop;
                }
            }
        }
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr != null && !remoteAddr.isBlank() ? remoteAddr : "unknown";
    }

    private static long toLong(Object val) {
        if (val instanceof Number num) {
            return num.longValue();
        }
        return Long.parseLong(String.valueOf(val));
    }

    public record RateLimitDecision(boolean allowed, long remaining, long retryAfterSeconds) {
    }
}
