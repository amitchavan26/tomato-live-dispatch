package com.example.tomato.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class DispatchStreamConsumer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchStreamConsumer.class);
    private static final int MAX_DELIVERY_ATTEMPTS = 5;

    private final StringRedisTemplate redisTemplate;
    private final DispatchService dispatchService;
    private final String streamKey;
    private final String consumerGroup;
    private final String consumerName;
    private final long pendingClaimIdleMs;
    private final boolean enabled;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean groupInitialized = new AtomicBoolean(false);
    private ExecutorService workerExecutor;
    private long lastPendingCheckMs = 0L;

    public DispatchStreamConsumer(
            StringRedisTemplate redisTemplate,
            DispatchService dispatchService,
            @Value("${dispatch.stream-key:tomato:dispatch:jobs}") String streamKey,
            @Value("${dispatch.consumer-group:tomato-dispatch-workers}") String consumerGroup,
            @Value("${dispatch.pending-claim-idle-ms:10000}") long pendingClaimIdleMs,
            @Value("${dispatch.consumer.enabled:true}") boolean enabled) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.streamKey = streamKey;
        this.consumerGroup = consumerGroup;
        this.consumerName = "worker-" + UUID.randomUUID().toString().substring(0, 8);
        this.pendingClaimIdleMs = pendingClaimIdleMs;
        this.enabled = enabled;
    }

    @Override
    public void start() {
        if (!enabled || !running.compareAndSet(false, true)) {
            return;
        }
        workerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dispatch-stream-consumer");
            t.setDaemon(true);
            return t;
        });
        workerExecutor.submit(this::consumeLoop);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (workerExecutor != null) {
            workerExecutor.shutdown();
            try {
                if (!workerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    workerExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                workerExecutor.shutdownNow();
            }
        }
    }

    @Override
    public int getPhase() {
        // Start last and stop first so DB/Redis pools remain open until the worker finishes.
        return Integer.MAX_VALUE;
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    public boolean ensureConsumerGroup() {
        if (groupInitialized.get()) {
            return true;
        }
        try {
            redisTemplate.execute((RedisCallback<Void>) connection -> {
                byte[] keyBytes = redisTemplate.getStringSerializer().serialize(streamKey);
                connection.streamCommands().xGroupCreate(keyBytes, consumerGroup, ReadOffset.from("0-0"), true);
                return null;
            });
            groupInitialized.set(true);
            return true;
        } catch (Exception ex) {
            String msg = ex.getMessage();
            Throwable cause = ex.getCause();
            if ((msg != null && msg.contains("BUSYGROUP"))
                    || (cause != null && cause.getMessage() != null && cause.getMessage().contains("BUSYGROUP"))) {
                groupInitialized.set(true);
                return true;
            }
            log.debug("Redis consumer group initialization deferred: {}", ex.getMessage());
            return false;
        }
    }

    private void consumeLoop() {
        while (running.get()) {
            try {
                if (!ensureConsumerGroup()) {
                    sleepQuietly(500);
                    continue;
                }

                List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                        Consumer.from(consumerGroup, consumerName),
                        StreamReadOptions.empty().count(10).block(Duration.ofMillis(250)),
                        StreamOffset.create(streamKey, ReadOffset.lastConsumed())
                );

                if (records != null && !records.isEmpty()) {
                    for (MapRecord<String, Object, Object> record : records) {
                        if (!running.get()) {
                            break;
                        }
                        processAndAcknowledge(record);
                    }
                }

                long now = System.currentTimeMillis();
                if (now - lastPendingCheckMs >= Math.min(pendingClaimIdleMs, 2000L)) {
                    lastPendingCheckMs = now;
                    reclaimAbandonedPending(Duration.ofMillis(pendingClaimIdleMs));
                }
            } catch (Exception ex) {
                if (running.get()) {
                    String msg = ex.getMessage();
                    if (msg != null && msg.contains("NOGROUP")) {
                        groupInitialized.set(false);
                    }
                    log.warn("Error in dispatch stream consumer loop: {}", ex.getMessage());
                    sleepQuietly(500);
                }
            }
        }
    }

    public void processAndAcknowledge(MapRecord<String, Object, Object> record) {
        Map<Object, Object> body = record.getValue();
        Object rawOrderId = body.get("order_id");
        if (rawOrderId == null) {
            log.warn("Acknowledging malformed dispatch message {} missing order_id", record.getId());
            redisTemplate.opsForStream().acknowledge(streamKey, consumerGroup, record.getId());
            return;
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(rawOrderId.toString());
        } catch (IllegalArgumentException ex) {
            log.warn("Acknowledging dispatch message {} with invalid order_id {}", record.getId(), rawOrderId);
            redisTemplate.opsForStream().acknowledge(streamKey, consumerGroup, record.getId());
            return;
        }

        // Only acknowledge AFTER the transactional database operation completes cleanly.
        dispatchService.dispatchOrder(orderId);
        redisTemplate.opsForStream().acknowledge(streamKey, consumerGroup, record.getId());
    }

    public int reclaimAbandonedPending(Duration minIdleTime) {
        if (!ensureConsumerGroup()) {
            return 0;
        }
        PendingMessages pending = redisTemplate.opsForStream()
                .pending(streamKey, consumerGroup, Range.unbounded(), 10);
        if (pending == null || pending.isEmpty()) {
            return 0;
        }

        int processed = 0;
        for (PendingMessage msg : pending) {
            if (msg.getElapsedTimeSinceLastDelivery().compareTo(minIdleTime) < 0) {
                continue;
            }
            if (msg.getTotalDeliveryCount() > MAX_DELIVERY_ATTEMPTS) {
                log.error("Dropping poison dispatch message {} after {} delivery attempts",
                        msg.getIdAsString(), msg.getTotalDeliveryCount());
                redisTemplate.opsForStream().acknowledge(streamKey, consumerGroup, msg.getId());
                continue;
            }

            List<MapRecord<String, Object, Object>> claimed = redisTemplate.opsForStream()
                    .claim(streamKey, consumerGroup, consumerName, minIdleTime, msg.getId());
            if (claimed != null) {
                for (MapRecord<String, Object, Object> record : claimed) {
                    processAndAcknowledge(record);
                    processed++;
                }
            }
        }
        return processed;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
