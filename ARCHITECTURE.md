# Tomato Live — Architecture & Design Decisions

## System Overview
Tomato Live is a single-deployable Spring Boot 4.1.3 (Java 21) backend backed by PostgreSQL 15 (Flyway-managed `tomato` schema) and Redis 7.

## Implemented vs. Planned Modules

| Module | Status | Notes |
|--------|--------|-------|
| M1 Authentication (`auth`, `eval`) | Implemented | Stateless HS256 JWT (Nimbus JOSE), BCrypt, role checks, profile ownership helpers |
| M2 Order Management (`order`) | Implemented | Idempotent creation, row-locked state machine, status history, `OrderReadyEvent` |
| M3 Rider Locations (`rider`) | Implemented | Atomic Redis GEO + ZSET Lua updates, 60s online TTL, `GEOSEARCH` + DB capacity batching |
| M6 Signed Payment Webhook (`payment`) | Implemented | Raw-body HMAC-SHA256 verification, replay/conflict handling, `payment_events` audit |
| M4 Dispatch Worker (`dispatch`) | Planned | Async consumer of `OrderReadyEvent`, offer expiry sweeper, atomic offer acceptance |
| M5 Live Tracking (`tracking`) | Planned | SSE stream for order status and ETA |
| M7 AI Support (`support`) | Planned | Tool-calling order diagnostics |

## Key Design Decisions

### 1. Profile IDs vs. User IDs
`users.id` is the JWT `sub` claim. `restaurants.id` and `riders.id` are separate profile UUIDs with a `user_id` foreign key. `SecurityUtils` and service-layer authorization checks always compare `Rider.user.id`, `Restaurant.user.id`, and `Order.customer.id` against the authenticated `User.id`—never comparing profile IDs directly to the JWT subject.

### 2. Idempotent Order Creation (`POST /api/orders`)
- **Mechanism**: Inside `@Transactional`, `OrderService` acquires a `PESSIMISTIC_WRITE` lock on the customer's `users` row (`findByIdForUpdate`) before checking `(customer_id, idempotency_key)` and inserting.
- **Fingerprinting**: A SHA-256 `request_hash` of `(restaurant_id, normalized total, delivery_lat, delivery_lng)` distinguishes identical replays (`200 OK`, same order ID) from conflicting key reuse (`409 CONFLICT`).
- **Trade-off**: Serializes concurrent `POST /api/orders` calls *per customer* (different customers remain parallel), while completely avoiding failed-INSERT transaction poisoning and duplicate `order_status_history` rows.

### 3. Order State Machine & Concurrency (`POST /api/orders/{id}/status`)
- `OrderService.updateStatus` locks the `orders` row with `PESSIMISTIC_WRITE` (`findByIdForUpdate`), preventing concurrent transitions from violating the state machine.
- Consistent lock ordering (`orders` -> `riders`) is used when releasing rider capacity on `DELIVERED` or `CANCELLED`, preventing deadlocks with future M4 dispatch acceptance.
- Transitioning to `READY` publishes `OrderReadyEvent` so tomorrow's M4 dispatch listener can react via `@TransactionalEventListener(phase = AFTER_COMMIT)` without holding DB locks or assigning riders inside the HTTP request.

### 4. Signed Payment Webhook (`POST /api/payments/webhook`)
- Reads raw `byte[]` request body and verifies `X-Signature: t=<unix>,v1=<hex>` using `HmacSHA256` and constant-time `MessageDigest.isEqual` *before* JSON deserialization.
- Enforces a configurable 300-second timestamp tolerance against both expired and future timestamps.
- Locks the target `orders` row (`findByIdForUpdate`) and checks `payment_events.event_id` uniqueness, ensuring identical replays are idempotent no-ops (`200`) and conflicting `event_id` reuse returns `409`.

### 5. Redis Rider Locations (`POST /api/riders/{id}/location`)
- A single Redis Lua script atomically executes `GEOADD riders:locations <lng> <lat> <riderId>` and `ZADD riders:last_seen <serverEpochMs> <riderId>`.
- Online status is determined solely by server time (`now - last_seen < 60_000 ms`).
- `findNearestEligibleRiders` executes one `GEOSEARCH` (sorted ascending, default 5 km), one `ZRANGEBYSCORE` for online IDs, and one batch PostgreSQL query (`WHERE r.id IN :ids AND r.active_orders < r.capacity`).
- Redis `DataAccessException`s map to `503 SERVICE_UNAVAILABLE` so failed location writes are never reported as successful.
