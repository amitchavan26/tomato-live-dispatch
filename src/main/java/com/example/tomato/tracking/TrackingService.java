package com.example.tomato.tracking;

import com.example.tomato.auth.SecurityUtils;
import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderRepository;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationResponse;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.rider.RiderLocationUpdatedEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;

@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderRepository orderRepository;
    private final RiderLocationService riderLocationService;
    private final EtaService etaService;
    private final TransactionTemplate readOnlyTx;
    private final ObjectMapper objectMapper;
    private final long sseTimeoutMs;

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> orderSubscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TrackingSnapshot> trackedContexts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> riderOrdersIndex = new ConcurrentHashMap<>();

    // Bounded async fan-out executor so slow SSE clients never block ingestion/dispatch.
    private final ExecutorService deliveryExecutor = new ThreadPoolExecutor(
            2, 4, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(512),
            r -> {
                Thread t = new Thread(r, "sse-tracking-fanout");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy()
    );

    public TrackingService(
            OrderRepository orderRepository,
            RiderLocationService riderLocationService,
            EtaService etaService,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper,
            @Value("${tracking.sse-timeout-ms:1800000}") long sseTimeoutMs) {
        this.orderRepository = orderRepository;
        this.riderLocationService = riderLocationService;
        this.etaService = etaService;
        this.readOnlyTx = new TransactionTemplate(transactionManager);
        this.readOnlyTx.setReadOnly(true);
        this.objectMapper = objectMapper;
        this.sseTimeoutMs = sseTimeoutMs;
    }

    public SseEmitter subscribe(UUID orderId) {
        // Load snapshot & verify ownership inside a short read-only transaction before opening SSE stream.
        TrackingSnapshot snapshot = loadAuthorizedSnapshot(orderId);

        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        CopyOnWriteArrayList<SseEmitter> list = orderSubscribers
                .computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        registerContext(orderId, snapshot);

        Runnable cleanup = () -> removeSubscriber(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        // Send initial snapshot immediately on the request thread so client receives it right away.
        if (!sendSync(orderId, emitter, "snapshot", snapshot.event())) {
            return emitter;
        }

        if (snapshot.status() == OrderStatus.DELIVERED) {
            sendSync(orderId, emitter, "delivered", snapshot.event());
            cleanup.run();
            emitter.complete();
        } else if (snapshot.status() == OrderStatus.CANCELLED) {
            sendSync(orderId, emitter, "cancelled", snapshot.event());
            cleanup.run();
            emitter.complete();
        }

        return emitter;
    }

    private TrackingSnapshot loadAuthorizedSnapshot(UUID orderId) {
        return readOnlyTx.execute(status -> {
            Order order = orderRepository.findById(orderId)
                    .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
            SecurityUtils.requireCustomerOwnerOrAdmin(order);
            return buildSnapshot(order);
        });
    }

    private TrackingSnapshot loadSnapshotUnchecked(UUID orderId) {
        return readOnlyTx.execute(status ->
                orderRepository.findById(orderId).map(this::buildSnapshot).orElse(null));
    }

    private TrackingSnapshot buildSnapshot(Order order) {
        Rider rider = order.getRider();
        UUID riderId = rider != null ? rider.getId() : null;
        Restaurant restaurant = order.getRestaurant();
        Double restLat = restaurant != null ? restaurant.getLatitude() : null;
        Double restLng = restaurant != null ? restaurant.getLongitude() : null;
        Double custLat = order.getCustomerLatitude();
        Double custLng = order.getCustomerLongitude();

        TrackingEvent.LocationPoint point = null;
        Boolean riderOnline = null;
        if (riderId != null) {
            Optional<RiderLocationResponse> locOpt = riderLocationService.getLatestLocation(riderId);
            if (locOpt.isPresent()) {
                RiderLocationResponse loc = locOpt.get();
                point = new TrackingEvent.LocationPoint(loc.lat(), loc.lng());
                riderOnline = loc.online();
            } else {
                riderOnline = false;
            }
        }

        EtaEstimate eta = etaService.calculateEta(order);
        TrackingEvent event = new TrackingEvent(
                order.getId(),
                order.getStatus(),
                riderId,
                point,
                eta.etaMinutes(),
                eta.reason(),
                riderOnline,
                OffsetDateTime.now(ZoneOffset.UTC)
        );
        return new TrackingSnapshot(event, riderId, order.getStatus(), restLat, restLng, custLat, custLng);
    }

    public void notifyOrderStatusChanged(UUID orderId) {
        if (!orderSubscribers.containsKey(orderId)) {
            return;
        }
        deliveryExecutor.execute(() -> {
            TrackingSnapshot snapshot = loadSnapshotUnchecked(orderId);
            if (snapshot == null) {
                return;
            }
            registerContext(orderId, snapshot);

            if (snapshot.status() == OrderStatus.DELIVERED) {
                broadcastAndClose(orderId, "delivered", snapshot.event());
            } else if (snapshot.status() == OrderStatus.CANCELLED) {
                broadcastAndClose(orderId, "cancelled", snapshot.event());
            } else {
                broadcast(orderId, "status_changed", snapshot.event());
            }
        });
    }

    public void notifyRiderAssigned(UUID orderId) {
        if (!orderSubscribers.containsKey(orderId)) {
            return;
        }
        deliveryExecutor.execute(() -> {
            TrackingSnapshot snapshot = loadSnapshotUnchecked(orderId);
            if (snapshot == null) {
                return;
            }
            registerContext(orderId, snapshot);
            broadcast(orderId, "rider_assigned", snapshot.event());
        });
    }

    public void notifyRiderLocationUpdated(RiderLocationUpdatedEvent locEvent) {
        Set<UUID> activeOrders = riderOrdersIndex.get(locEvent.riderId());
        if (activeOrders == null || activeOrders.isEmpty()) {
            return;
        }

        for (UUID orderId : List.copyOf(activeOrders)) {
            TrackingSnapshot ctx = trackedContexts.get(orderId);
            if (ctx == null || ctx.status() == OrderStatus.DELIVERED || ctx.status() == OrderStatus.CANCELLED) {
                continue;
            }
            if (!orderSubscribers.containsKey(orderId)) {
                continue;
            }

            EtaEstimate eta = etaService.calculateEta(
                    ctx.status(),
                    true,
                    ctx.restaurantLat(),
                    ctx.restaurantLng(),
                    ctx.customerLat(),
                    ctx.customerLng(),
                    locEvent.lat(),
                    locEvent.lng(),
                    locEvent.online()
            );

            TrackingEvent event = new TrackingEvent(
                    orderId,
                    ctx.status(),
                    locEvent.riderId(),
                    new TrackingEvent.LocationPoint(locEvent.lat(), locEvent.lng()),
                    eta.etaMinutes(),
                    eta.reason(),
                    locEvent.online(),
                    OffsetDateTime.ofInstant(locEvent.timestamp(), ZoneOffset.UTC)
            );
            deliveryExecutor.execute(() -> broadcast(orderId, "location_updated", event));
        }
    }

    @Scheduled(fixedDelayString = "${tracking.heartbeat-interval-ms:15000}")
    public void sendHeartbeats() {
        if (orderSubscribers.isEmpty()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        for (Map.Entry<UUID, CopyOnWriteArrayList<SseEmitter>> entry : orderSubscribers.entrySet()) {
            UUID orderId = entry.getKey();
            TrackingSnapshot ctx = trackedContexts.get(orderId);
            OrderStatus status = ctx != null ? ctx.status() : null;
            UUID riderId = ctx != null ? ctx.riderId() : null;
            Boolean riderOnline = riderId != null ? riderLocationService.isOnline(riderId) : null;
            TrackingEvent heartbeat = new TrackingEvent(orderId, status, riderId, null, null, null, riderOnline, now);
            deliveryExecutor.execute(() -> broadcast(orderId, "heartbeat", heartbeat));
        }
    }

    public int activeSubscriberCount(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> list = orderSubscribers.get(orderId);
        return list != null ? list.size() : 0;
    }

    private void registerContext(UUID orderId, TrackingSnapshot snapshot) {
        TrackingSnapshot previous = trackedContexts.put(orderId, snapshot);
        if (previous != null && previous.riderId() != null && !previous.riderId().equals(snapshot.riderId())) {
            Set<UUID> prevSet = riderOrdersIndex.get(previous.riderId());
            if (prevSet != null) {
                prevSet.remove(orderId);
            }
        }
        if (snapshot.riderId() != null
                && snapshot.status() != OrderStatus.DELIVERED
                && snapshot.status() != OrderStatus.CANCELLED) {
            riderOrdersIndex.computeIfAbsent(snapshot.riderId(), k -> ConcurrentHashMap.newKeySet()).add(orderId);
        }
    }

    private void removeSubscriber(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = orderSubscribers.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                orderSubscribers.remove(orderId, list);
                TrackingSnapshot removed = trackedContexts.remove(orderId);
                if (removed != null && removed.riderId() != null) {
                    Set<UUID> set = riderOrdersIndex.get(removed.riderId());
                    if (set != null) {
                        set.remove(orderId);
                    }
                }
            }
        }
    }

    private void broadcast(UUID orderId, String eventName, TrackingEvent event) {
        CopyOnWriteArrayList<SseEmitter> list = orderSubscribers.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String json = toJson(event);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(json));
            } catch (IOException | IllegalStateException ex) {
                removeSubscriber(orderId, emitter);
            }
        }
    }

    private void broadcastAndClose(UUID orderId, String eventName, TrackingEvent event) {
        CopyOnWriteArrayList<SseEmitter> list = orderSubscribers.remove(orderId);
        TrackingSnapshot removed = trackedContexts.remove(orderId);
        if (removed != null && removed.riderId() != null) {
            Set<UUID> set = riderOrdersIndex.get(removed.riderId());
            if (set != null) {
                set.remove(orderId);
            }
        }
        if (list == null || list.isEmpty()) {
            return;
        }
        String json = toJson(event);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(json));
                emitter.complete();
            } catch (IOException | IllegalStateException ex) {
                log.debug("Failed sending terminal SSE event {} for order {}", eventName, orderId);
            }
        }
    }

    private boolean sendSync(UUID orderId, SseEmitter emitter, String eventName, TrackingEvent event) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(toJson(event)));
            return true;
        } catch (IOException | IllegalStateException ex) {
            removeSubscriber(orderId, emitter);
            return false;
        }
    }

    private String toJson(TrackingEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize SSE tracking event", ex);
        }
    }

    @PreDestroy
    public void shutdown() {
        for (CopyOnWriteArrayList<SseEmitter> list : orderSubscribers.values()) {
            for (SseEmitter emitter : list) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
        orderSubscribers.clear();
        trackedContexts.clear();
        riderOrdersIndex.clear();
        deliveryExecutor.shutdownNow();
    }
}
