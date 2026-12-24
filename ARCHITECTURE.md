# Tomato Live — Architecture & Design Decisions

## System Overview
Tomato Live is a single-deployable Spring Boot 4.1.3 (Java 21) backend backed by PostgreSQL 15 (Flyway-managed `tomato` schema, V1–V3) and Redis 7.

## Implemented vs. Planned Modules

| Module | Status | Notes |
|--------|--------|-------|
| M1 Authentication (`auth`, `eval`) | Implemented | Stateless HS256 JWT (Nimbus JOSE), BCrypt, role checks, profile ownership helpers |
| M2 Order Management (`order`) | Implemented | Idempotent creation, row-locked state machine, status history, `OrderReadyEvent` |
| M3 Rider Locations (`rider`) | Implemented | Atomic Redis GEO + ZSET Lua updates & stale cleanup, 60s online TTL, `GEOSEARCH` + DB capacity batching |
| M4 Dispatch Engine (`dispatch`) | Implemented | Redis Streams async queue, 30s offer expiry, atomic row-locked acceptance, DB recovery |
| M6 Signed Payment Webhook (`payment`) | Implemented | Raw-body HMAC-SHA256 verification, 409 replay/conflict rejection, `payment_events` audit |
| M5 Live Tracking (`tracking`) | Planned | SSE stream for order status and ETA |
| M7 AI Support (`support`) | Planned | Tool-calling order diagnostics |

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

### 5. Known Limitations & Trade-offs
- **Single-region / single-Redis assumption**: Redis is used for ephemeral location queries and async queue delivery; PostgreSQL remains the source of truth for assignments and capacity.
- **Simulated vs. real 300-order stress test**: Today's verification covers a 25-order end-to-end HTTP load test and parallel G1 concurrency tests; the full 100-rider / 300-order simulator run is scheduled for Day 5.

## Competition Walkthrough Q&A

1. **How do you prevent double assignment?**
   Double assignment is prevented at three layers: (a) PostgreSQL partial unique indexes allow at most one `PENDING` offer and at most one `ACCEPTED` offer per `order_id`; (b) `dispatchOrder`, `acceptOffer`, `expireOfferIfDue`, and `OrderService.updateStatus` all lock `Order -> Rider -> DispatchOffer` with `PESSIMISTIC_WRITE` using scalar pre-lookups so Hibernate never reads stale L1 cache state; and (c) `acceptOffer` verifies `offer.status == PENDING` and `order.rider == null` after lock acquisition, rolling back any conflicting request with `409`.
2. **What happens when a rider accepts after the timeout?**
   `acceptOffer` captures the server UTC wall-clock time *after* acquiring the row locks and checks `now.isBefore(offer.getExpiresAt())`. Even if the background `OfferExpirationService` has not swept the row yet, accepting at or after `expires_at` immediately fails with `409 CONFLICT`, rolls back without assigning the rider or incrementing `active_orders`, and leaves the offer to be marked `EXPIRED` and redispatched to the next eligible rider.
3. **How do rider location writes scale?**
   Every `POST /api/riders/{id}/location` executes a single atomic Redis Lua script (`GEOADD` + `ZADD`) with zero PostgreSQL writes per ping. Out-of-order older timestamps are rejected inside Lua, stale cleanup runs in bounded Lua batches that re-verify `last_seen` atomically, and dispatch queries perform one `GEOSEARCH`, one `ZRANGEBYSCORE`, and one batch PostgreSQL capacity query.
