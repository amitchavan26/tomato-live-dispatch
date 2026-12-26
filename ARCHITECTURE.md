# Tomato Live — Architecture & Design Decisions

## System Overview
Tomato Live is a single-deployable Spring Boot 4.1.3 (Java 21) backend backed by PostgreSQL 15 (Flyway-managed `tomato` schema, V1–V3) and Redis 7, fronted in production by Caddy 2 (automatic Let's Encrypt HTTPS and unbuffered SSE proxying).

```mermaid
flowchart LR
    Client["Client / Evaluator (HTTPS)"] --> Caddy["Caddy 2 Reverse Proxy (80/443)"]
    Caddy --> App["Spring Boot 4.1.3 App (8080)"]
    App --> PG["Azure PostgreSQL 15 (TLS 1.3 verify-full)"]
    App --> Redis["Redis 7 Alpine (GEO, Streams, Rate Limit Lua)"]
    App --> LLM["OpenRouter / OpenAI-Compatible LLM API"]
```

## Database Relationships & State Machine
- **Core Tables (`tomato` schema)**: `users` (1:1 optional `restaurants` / `riders`), `orders` (FK `customer_id`, `restaurant_id`, nullable `rider_id`, `(customer_id, idempotency_key)` unique), `dispatch_offers` (FK `order_id`, `rider_id`, partial unique index on `order_id` where `status='PENDING'` and `status='ACCEPTED'`), `payment_events` (unique `event_id`, FK `order_id`), and `order_status_history` (audit trail).
- **Order State Machine**: `PLACED` -> `ACCEPTED` (requires `payment_status=SUCCEEDED`) -> `READY` (triggers `OrderReadyEvent` `AFTER_COMMIT`) -> `PICKED_UP` (assigned rider only) -> `DELIVERED` (terminal, releases rider `active_orders` once), plus `CANCELLED` (terminal, releases capacity if assigned and invalidates pending offers).

## Implemented vs. Planned Modules

| Module | Status | Notes |
|--------|--------|-------|
| M1 Authentication (`auth`, `eval`) | Implemented | Stateless HS256 JWT (Nimbus JOSE), BCrypt, role checks, profile ownership helpers |
| M2 Order Management (`order`) | Implemented | Idempotent creation, row-locked state machine, status history, `OrderReadyEvent` |
| M3 Rider Locations (`rider`) | Implemented | Atomic Redis GEO + ZSET Lua updates & stale cleanup, 60s online TTL, `GEOSEARCH` + DB capacity batching |
| M4 Dispatch Engine (`dispatch`) | Implemented | Redis Streams async queue, 30s offer expiry, atomic row-locked acceptance, DB recovery |
| M6 Signed Payment Webhook (`payment`) | Implemented | Raw-body HMAC-SHA256 verification, 409 replay/conflict rejection, `payment_events` audit |
| M5 Live Tracking (`tracking`) | Implemented | SSE `SseEmitter`, post-commit domain events, async rider location fan-out, Haversine ETA |
| M7 AI Support (`support`) | Implemented | Deterministic delay classifier, 4 read-only backend tools, Gemini `thought_signature` client, concurrency/RPM guard, grounded fallback |
| Bonus Rate Limiting (`ratelimit`) | Implemented | Redis atomic Lua fixed-window filter (`429` + `Retry-After`), per-user authenticated keys, invalid webhook abuse throttling |

## Redis Streams Dispatch Architecture

```mermaid
sequenceDiagram
    participant Rest as Restaurant
    participant OrderSvc as OrderService (PG Tx)
    participant Pub as DispatchJobPublisher
    participant Stream as Redis Stream (tomato:dispatch:jobs)
    participant Worker as DispatchStreamConsumer
    participant DispSvc as DispatchService (PG Tx)
    participant Rider as Rider

    Rest->>OrderSvc: POST /api/orders/{id}/status (READY)
    OrderSvc->>OrderSvc: Lock Order, set READY, emit OrderReadyEvent
    OrderSvc-->>Rest: 200 OK (Order READY)
    Note over Pub: AFTER_COMMIT listener
    Pub->>Stream: XADD order_id, enqueued_at
    Worker->>Stream: XREADGROUP (tomato-dispatch-workers)
    Worker->>DispSvc: dispatchOrder(orderId)
    DispSvc->>DispSvc: Lock Order -> GEOSEARCH -> Lock Rider -> insert PENDING DispatchOffer
    Worker->>Stream: XACK (only after DB commit)
    Rider->>DispSvc: GET /api/riders/{id}/offers
    Rider->>DispSvc: POST /api/riders/{id}/offers/{offerId}/accept
    DispSvc->>DispSvc: Lock Order -> Rider -> Offer, assign rider_id, active_orders + 1, offer ACCEPTED
    DispSvc-->>Rider: 200 OK (Order stays READY)
```

## Real-Time Tracking & Grounded AI Support Architecture (M5 & M7)

```mermaid
sequenceDiagram
    participant Cust as Customer
    participant Track as TrackingController/Service
    participant Bus as Spring Async Fan-Out
    participant Sup as SupportService
    participant LLM as OpenAI-Compat LLM
    participant Tools as SupportToolExecutor

    Cust->>Track: GET /api/orders/{id}/track (JWT)
    Track->>Track: Verify CustomerOwnerOrAdmin
    Track-->>Cust: event: snapshot (initial state + ETA)
    Note over Bus: OrderService / DispatchService (AFTER_COMMIT)<br/>& RiderLocationService -> TrackingEventListener
    Bus->>Track: Status / Assignment / Location updates
    Track-->>Cust: status_changed / rider_assigned / location_updated / delivered

    Cust->>Sup: POST /api/support/ask {order_id, question}
    Sup->>Sup: Verify CustomerOwnerOrAdmin (read-only TX released before HTTP)
    Sup->>LLM: Chat Completions + 4 tool schemas
    LLM-->>Sup: tool_call get_order_status / get_order_eta / classify_delay_reason
    Sup->>Tools: Execute bound strictly to authorized order_id
    Tools-->>Sup: Authoritative PostgreSQL / Redis / ETA JSON
    Sup->>LLM: Tool outputs
    LLM-->>Sup: Grounded natural-language answer
    Sup->>Sup: Validate claims against authoritative backend facts
    Sup-->>Cust: 200 OK (AI_TOOL_CALLS or FACTUAL_FALLBACK)
```

## Key Design Decisions

### 1. Database Locking Strategy & Hibernate L1 Cache Safety
- **Global Lock Order**: Every mutating operation acquires PostgreSQL `PESSIMISTIC_WRITE` (`SELECT ... FOR UPDATE`) locks in the strict order:
  1. `orders` row (`OrderRepository.findByIdForUpdate`)
  2. `riders` row (`RiderRepository.findByIdForUpdate`)
  3. `dispatch_offers` row (`DispatchOfferRepository.findByIdForUpdate` / `findPendingByOrderIdForUpdate`)
- **Avoiding Hibernate L1 Stale Reads**: Before acquiring locks in `acceptOffer` and `expireOfferIfDue`, initial ownership and ID lookups use **scalar JPQL projections** (`findOwnerUserIdByRiderId`, `findOrderAndRiderIdsById`) instead of `findById`. This ensures `Order`, `Rider`, and `DispatchOffer` are not cached in Hibernate's L1 persistence context prior to `SELECT ... FOR UPDATE`, guaranteeing fresh committed state is read once the lock is obtained.
- **Database Constraints (V1 + V3)**:
  - `uq_dispatch_offers_one_pending_per_order`: partial unique index (`WHERE status = 'PENDING'`).
  - `uq_dispatch_offers_one_accepted_per_order`: partial unique index (`WHERE status = 'ACCEPTED'`).
  - `riders` check constraint: `active_orders >= 0 AND active_orders <= capacity`.

### 2. Offer Lifecycle & Expiration
- States: `PENDING -> ACCEPTED | EXPIRED | REJECTED | CANCELLED`.
- Created with `expires_at = now + 30s` (truncated to microsecond precision to match PostgreSQL `TIMESTAMPTZ`).
- `acceptOffer` checks `!now.isBefore(offer.getExpiresAt())` using server wall-clock time *after* acquiring row locks (never PostgreSQL transaction-start `NOW()`).
- `OfferExpirationService` sweeps `PENDING` offers past `expires_at` in batches of 50, acquires the same global locks (`Order -> Rider -> DispatchOffer`), marks them `EXPIRED`, and emits `OrderReadyEvent` so re-dispatch occurs `AFTER_COMMIT`.
- If all nearby eligible riders time out within `dispatch_cycle = k`, `DispatchService` increments `dispatch_cycle` and sets `next_dispatch_at` backoff so the order is retried cleanly rather than permanently abandoned or immediately re-offered.

### 3. Capacity Reservation & Release Logic
- During rider selection (`dispatchOrder`), available slots are computed under the `Rider` row lock as:
  `available_slots = capacity - active_orders - countValidPendingByRider(riderId, now)`.
- Accepting an offer increments `rider.active_orders` by 1 and sets `offer.status = ACCEPTED` and `order.rider_id = rider.id` in one transaction.
- Delivering (`PICKED_UP -> DELIVERED`) or cancelling an assigned order decrements `rider.active_orders` by 1 under the `Order -> Rider` lock order; terminal states (`DELIVERED`, `CANCELLED`) reject repeats with `409`, guaranteeing capacity is released **exactly once**. Cancelling an unassigned order invalidates any `PENDING` offer (`CANCELLED`).

### 4. Transaction Boundaries & Failure Recovery
- **Producer**: `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)` publishes to Redis Streams only after the `READY` transaction commits. Redis errors are caught and logged so committed DB transactions are never rolled back.
- **Consumer**: `DispatchStreamConsumer` (`SmartLifecycle`) runs outside any DB transaction, calls transactional `DispatchService.dispatchOrder`, and calls `XACK` *only* after `dispatchOrder` commits.
- **Crash & Outage Recovery**:
  - `DispatchStreamConsumer.reclaimAbandonedPending` uses `XPENDING` + `XCLAIM` for messages idle beyond `dispatch.pending-claim-idle-ms` (capped at 5 retries).
  - `DispatchRecoveryService` scans `READY` unassigned orders with no valid `PENDING` offer (and `next_dispatch_at <= now`) in batches of 50 and re-publishes jobs.

### 5. Live Tracking & ETA Design (M5)
- **Non-Blocking Streaming**: `GET /api/orders/{id}/track` validates order ownership upfront via `SecurityUtils.requireCustomerOwnerOrAdmin(order)`, sends an initial `snapshot`, and registers the `SseEmitter` in a `ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>>` (plus a `riderToOrders` index to avoid per-subscriber DB queries on location pings).
- **Bounded Async Fan-Out**: `TrackingEventListener` dispatches status (`AFTER_COMMIT`), rider assignment (`AFTER_COMMIT`), and location updates through a bounded `ThreadPoolExecutor` (`CallerRunsPolicy` / bounded queue) so slow or dead SSE subscribers cannot block order transitions or Redis location ingestion. Dead emitters are removed on `IOException`.
- **Haversine ETA (`EtaService`)**: Straight-line distance (`R = 6371 km`, `ceil(km / speed_kmh * 60)`). Does not model road topology or live traffic. Returns `null` with an explanatory reason when the rider is unassigned, offline (`>= 60s`), or coordinates are missing; returns `0` for `DELIVERED`.

### 6. Grounded AI Support & Operational Delay Classification (M7)
- **No Long DB Transactions During LLM Calls**: Ownership and initial backend facts load in a short read-only `TransactionTemplate` *before* acquiring AI concurrency slots or calling `LlmClient.chat`, and each tool call runs its own brief read-only lookup.
- **Google Gemini Compatibility & Quota Protection**: `OpenAiCompatibleLlmClient` preserves `extra_content.google.thought_signature` across multi-turn tool calls and parses `Retry-After` headers. `AiRateLimitCoordinator` enforces per-instance concurrency (`Semaphore` + `AI_ACQUIRE_TIMEOUT_MS`), sliding-window per-minute provider call budgets (`AI_MAX_PROVIDER_REQUESTS_PER_MINUTE`), `429` cooldown windows, bounded jittered retries on `502/503/504`, and overall request time budgets before degrading cleanly to `FACTUAL_FALLBACK`. *(Multi-instance deployments should move provider RPM counters and cooldown state to Redis alongside `RateLimitService`.)*
- **Strict Authorization Binding & Accuracy**: `SupportToolExecutor` only exposes 4 read-only tools bound to the pre-authorized `orderId`. Recorded cancellation reasons are sanitized as untrusted data (excluding internal notes), READY assignments avoid unsupported movement claims, and `isAnswerGrounded` rejects invented ETAs, traffic/weather claims, pre-`PICKED_UP` pickup claims, or fabricated cancellation reasons.

### 7. Performance Optimizations & API Rate Limiting
- **GEO-Scoped Freshness & Lock Reduction**: `RiderLocationService.findNearestEligibleRiders` uses batched Redis `ZMSCORE` limited to `GEOSEARCH` candidates instead of fetching all global online riders (`ZRANGEBYSCORE`), and `DispatchService.dispatchOrder` performs pickup coordinate + Redis candidate lookup *before* acquiring PostgreSQL row locks (`Order -> Rider -> DispatchOffer`). Location pings and offer polls verify rider ownership via scalar UUID projection (`findOwnerUserIdByRiderId`).
- **Redis Atomic API Rate Limiting (`ratelimit`)**: `ApiRateLimitFilter` executes a Lua `INCR`/`PEXPIRE`/`PTTL` check after `JwtAuthenticationFilter` (keying by `user:<id>` for authenticated routes and `remoteAddr` for unauthenticated routes with `trustProxyHeaders=false`), failing open on Redis outage by default and throttling only invalid webhook requests so valid retries continue uninterrupted.

### 8. Known Limitations & Trade-offs
- **Single-instance SSE & AI quota registry**: In-memory `SseEmitter` subscriptions and `AiRateLimitCoordinator` target a single application replica; scaling horizontally requires Redis Pub/Sub SSE fan-out and Redis-backed AI provider quota tracking.
- **Simulated vs. real external LLM / travel speed**: `scripts/simulator.py` verifies `300/300` orders across 100 moving riders in 120s submission + 66.76s drain using `15x` simulated travel speed acceleration; live Gemini (`gemini-3.5-flash-lite`) verification is decoupled in `scripts/test_gemini.py` (`4.6s` avg) while automated Maven tests remain cost-free and deterministic.

## Competition Walkthrough Q&A

1. **How do you prevent double assignment?**
   Double assignment is prevented at three layers: (a) PostgreSQL partial unique indexes allow at most one `PENDING` offer and at most one `ACCEPTED` offer per `order_id`; (b) `dispatchOrder`, `acceptOffer`, `expireOfferIfDue`, and `OrderService.updateStatus` all lock `Order -> Rider -> DispatchOffer` with `PESSIMISTIC_WRITE` using scalar pre-lookups so Hibernate never reads stale L1 cache state; and (c) `acceptOffer` verifies `offer.status == PENDING` and `order.rider == null` after lock acquisition, rolling back any conflicting request with `409`.
2. **What happens when a rider accepts after the timeout?**
   `acceptOffer` captures the server UTC wall-clock time *after* acquiring the row locks and checks `now.isBefore(offer.getExpiresAt())`. Even if the background `OfferExpirationService` has not swept the row yet, accepting at or after `expires_at` immediately fails with `409 CONFLICT`, rolls back without assigning the rider or incrementing `active_orders`, and leaves the offer to be marked `EXPIRED` and redispatched to the next eligible rider.
3. **How do rider location writes scale?**
   Every `POST /api/riders/{id}/location` executes a single atomic Redis Lua script (`GEOADD` + `ZADD`) with zero PostgreSQL writes per ping. Out-of-order older timestamps are rejected inside Lua, stale cleanup runs in bounded Lua batches that re-verify `last_seen` atomically, and dispatch queries perform one `GEOSEARCH`, one `ZRANGEBYSCORE`, and one batch PostgreSQL capacity query.
4. **How do you prevent the AI assistant from leaking another customer's order or hallucinating an ETA?**
   `SupportService` authorizes the order via `SecurityUtils.requireCustomerOwnerOrAdmin(order)` before calling the LLM. `SupportToolExecutor` enforces that any model-supplied `order_id` equals that pre-authorized UUID, returning an access-denied error without querying the DB on mismatch. Finally, structured fields (`status`, `eta_minutes`, `delay_reason`) always come from backend services, and `isAnswerGrounded` rejects contradictory LLM text in favor of `FACTUAL_FALLBACK`.
