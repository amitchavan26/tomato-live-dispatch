package com.example.tomato.dispatch;

import com.example.tomato.order.OrderReadyEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
public class DispatchJobPublisher {

    private static final Logger log = LoggerFactory.getLogger(DispatchJobPublisher.class);

    private final StringRedisTemplate redisTemplate;
    private final String streamKey;
    private Clock clock = Clock.systemUTC();

    public DispatchJobPublisher(
            StringRedisTemplate redisTemplate,
            @Value("${dispatch.stream-key:tomato:dispatch:jobs}") String streamKey) {
        this.redisTemplate = redisTemplate;
        this.streamKey = streamKey;
    }

    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderReady(OrderReadyEvent event) {
        publishDispatchJob(event.orderId(), "order_ready");
    }

    public RecordId publishDispatchJob(UUID orderId, String source) {
        try {
            Map<String, String> payload = Map.of(
                    "order_id", orderId.toString(),
                    "enqueued_at", String.valueOf(clock.millis()),
                    "source", source
            );
            return redisTemplate.opsForStream()
                    .add(StreamRecords.string(payload).withStreamKey(streamKey));
        } catch (Exception ex) {
            // Never propagate Redis failure to an already-committed DB transaction; recovery scheduler will pick it up.
            log.error("Failed to publish dispatch job for order {} (source={}); will rely on DB recovery",
                    orderId, source, ex);
            return null;
        }
    }
}
