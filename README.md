# Tomato Live: Order Dispatch and Live Tracking Backend

## Overview
Backend service for the Tomato Live platform, handling authentication, order management, payment webhooks, rider location ingestion, asynchronous rider dispatch, real-time SSE tracking with dynamic ETA, and grounded AI customer support.

## Live Production Deployment (Azure)
- **Web Demo UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/ui/` (`GET /` redirects to `/ui/`)
- **Swagger UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/docs`
- **OpenAPI Spec**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/v3/api-docs`
- **Health Check**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/health`

## Technology Stack
- **Java 21** with **Spring Boot 4.1.3**
- **Spring Web**, **Spring Security**, **Spring Data JPA**, **Spring Data Redis**, **Jakarta Bean Validation**
- **PostgreSQL 15** with **Flyway** schema management (`tomato` schema, V1–V3)
- **Redis 7** (GEO + Sorted Sets + Streams + Lua) for rider locations and asynchronous dispatch
- **Nimbus JOSE+JWT** (`10.5`) for stateless HS256 JWT authentication
- **springdoc-openapi** (`3.1.1`) for Swagger UI (`/docs`) and OpenAPI (`/v3/api-docs`)
- **JUnit 5 + Testcontainers** (real PostgreSQL 15 and Redis 7) for integration testing

## Architecture Modules
- `auth` - Stateless JWT authentication, BCrypt password hashing, roles, ownership helpers (`SecurityUtils`)
- `common` - Global exception handler and standardized JSON error format (`{"code","message","details"}`)
- `config` - OpenAPI / Swagger configuration
- `eval` - Competition actor seeding endpoint (enabled via `EVAL_MODE=true`)
- `health` - Health check endpoint (`GET /health`)
- `order` - Order creation (idempotent), retrieval, row-locked state machine, `OrderReadyEvent`
- `payment` - Signed HMAC-SHA256 payment webhook (`POST /api/payments/webhook`)
- `rider` - Rider entity, capacity queries, atomic Redis GEO + last-seen Lua ingestion & nearest-rider search
- `restaurant` - Restaurant entity and repository
- `dispatch` - Redis Streams async dispatch worker, offer creation, 30s expiration sweeper, atomic acceptance, DB recovery
- `tracking` - Real-time SSE tracking (`SseEmitter`), post-commit & location listeners, heartbeat scheduler, Haversine ETA calculation
- `support` - Deterministic operational delay classification, 4 read-only backend tools, OpenAI-compatible/Gemini tool-calling client, concurrency & RPM protection, grounded fallback support API
- `ratelimit` - Redis atomic Lua API rate limiter (`ApiRateLimitFilter`, `RateLimitService`) with `429` + `Retry-After` and invalid webhook abuse protection

## Local Setup

### Prerequisites
- Java 21 JDK
- Maven 3.9+
- Docker & Docker Compose
- Python 3 (optional, for `scripts/mock_payment.py`)

### Environment Variables
Copy `.env.example` to `.env` and configure values (`.env` is git-ignored):

| Variable | Description | Default |
|----------|-------------|---------|
| `SERVER_PORT` / `PORT` | HTTP server port (`PORT` takes precedence for cloud hosts) | `8080` |
| `POSTGRES_URL` | PostgreSQL JDBC URL (add `&sslmode=require` on hosted TLS DBs) | `jdbc:postgresql://localhost:5432/tomato?currentSchema=tomato` |
| `POSTGRES_USER` | PostgreSQL username | `postgres` |
| `POSTGRES_PASSWORD` | PostgreSQL password | `postgres_password` |
| `REDIS_URL` | Optional full Redis URI (`redis://` or `rediss://`) overriding host/port | `""` |
| `REDIS_HOST` / `REDIS_PORT` | Local Redis hostname & port when `REDIS_URL` is blank | `localhost` / `6379` |
| `REDIS_PASSWORD` / `REDIS_SSL` | Redis auth password & TLS flag | `""` / `false` |
| `JWT_SECRET` | Secret used to sign HS256 JWTs (>= 32 bytes in prod) | `change-me-dev-only` |
| `JWT_EXPIRATION` | JWT expiration in milliseconds | `86400000` (24h) |
| `PAYMENT_WEBHOOK_SECRET` | HMAC-SHA256 secret for payment webhooks | `change-me-dev-only` |
| `WEBHOOK_TIMESTAMP_TOLERANCE_SECONDS` | Allowed webhook timestamp skew (seconds) | `300` |
| `DISPATCH_SEARCH_RADIUS_KM` | Default rider search radius (km) | `5.0` |
| `DISPATCH_OFFER_TTL_SECONDS` | Dispatch offer expiration window (seconds) | `30` |
| `DISPATCH_NO_RIDER_BACKOFF_MS` | Backoff when no eligible riders exist (ms) | `3000` |
| `DISPATCH_EXPIRATION_POLL_MS` | Offer expiration sweeper interval (ms) | `1000` |
| `DISPATCH_RECOVERY_POLL_MS` | Unassigned READY order recovery interval (ms) | `3000` |
| `DISPATCH_RECOVERY_GRACE_MS` | Grace period before recovery re-queues (ms) | `2000` |
| `DISPATCH_STREAM_KEY` | Redis Stream key for dispatch jobs | `tomato:dispatch:jobs` |
| `DISPATCH_CONSUMER_GROUP` | Redis Streams consumer group name | `tomato-dispatch-workers` |
| `DISPATCH_PENDING_CLAIM_IDLE_MS` | Idle time before claiming abandoned PEL messages (ms) | `10000` |
| `DISPATCH_CONSUMER_ENABLED` | Enable Redis Stream consumer (`true`/`false`) | `true` |
| `EVAL_MODE` | Enable `POST /api/eval/actors` (`true`/`false`) | `false` |
| `SPRING_PROFILES_ACTIVE` | Active Spring profile (`default` or `prod`) | `default` |
| `ETA_AVERAGE_SPEED_KMH` | Average rider speed for Haversine ETA (km/h) | `20.0` |
| `TRACKING_SSE_TIMEOUT_MS` | SSE connection timeout (ms) | `1800000` (30m) |
| `TRACKING_HEARTBEAT_MS` | SSE heartbeat interval (ms) | `15000` (15s) |
| `AI_ENABLED` | Enable external OpenAI-compatible LLM support | `false` |
| `AI_BASE_URL` | Base URL for OpenAI-compatible `/chat/completions` | `https://api.openai.com/v1` |
| `AI_API_KEY` | Bearer API key for configured AI provider | `""` |
| `AI_MODEL` | LLM model identifier | `gpt-4o-mini` |
| `AI_TIMEOUT_SECONDS` | HTTP timeout for AI provider calls (seconds) | `10` |
| `AI_MAX_CONCURRENT_REQUESTS` | Max concurrent in-flight AI support requests | `2` |
| `AI_MAX_PROVIDER_REQUESTS_PER_MINUTE` | Sliding-window provider call budget (all turns) | `10` |
| `AI_ACQUIRE_TIMEOUT_MS` | Concurrency wait timeout before fallback (ms) | `250` |
| `AI_RATE_LIMIT_COOLDOWN_SECONDS` | Default cooldown on HTTP `429` when `Retry-After` absent | `60` |
| `AI_MAX_RETRIES` | Max retries with jittered backoff for `502/503/504` | `1` |
| `AI_REQUEST_BUDGET_SECONDS` | Overall time budget per support request (seconds) | `25` |
| `RATE_LIMIT_ENABLED` | Enable Redis atomic API rate limiter (`true`/`false`) | `true` |
| `RATE_LIMIT_TRUST_PROXY_HEADERS` | Trust `X-Forwarded-For` (keep `false` unless behind trusted proxy) | `false` |
| `RATE_LIMIT_FAIL_OPEN` | Allow requests if Redis rate-limit check is unavailable | `true` |
| `RATE_LIMIT_AUTH_PER_MIN` | Login/register limit per client IP per window | `600` |
| `RATE_LIMIT_ORDERS_PER_MIN` | `POST /api/orders` limit per customer user | `120` |
| `RATE_LIMIT_SUPPORT_PER_MIN` | `POST /api/support/ask` limit per user | `30` |
| `RATE_LIMIT_EVAL_PER_MIN` | `POST /api/eval/actors` limit per client IP | `30` |
| `RATE_LIMIT_RIDER_OFFERS_PER_MIN` | `GET /api/riders/{id}/offers` limit per rider user | `300` |
| `RATE_LIMIT_RIDER_LOCATION_PER_MIN` | `POST /api/riders/{id}/location` limit per rider user | `60` |
| `RATE_LIMIT_WEBHOOK_INVALID_PER_MIN` | Invalid webhook attempt limit per IP | `30` |
| `RESTAURANT_DELAY_MINUTES` | Threshold before classifying `RESTAURANT_DELAY` | `20` |
| `DISPATCH_DELAY_MINUTES` | Threshold for unassigned `READY` dispatch delay | `5` |
| `PICKUP_DELAY_MINUTES` | Threshold for assigned rider pickup delay | `10` |
| `DELIVERY_DELAY_MINUTES` | Threshold for `PICKED_UP` delivery delay | `30` |

> **Competition Deployment Note:** Production deployments using `SPRING_PROFILES_ACTIVE=prod` must supply:
> - `EVAL_MODE=true` (required by competition evaluator; disabled by default)
> - A strong randomly generated `JWT_SECRET` (>= 32 bytes; known dev placeholders are rejected)
> - The exact competition-specified `PAYMENT_WEBHOOK_SECRET` via environment configuration

### Docker Commands
```bash
docker compose config --quiet
docker compose up -d --build
docker compose ps -a
docker compose logs --tail=100 app
```

## API Endpoints

### Health & Documentation
- `GET /health` -> `{"status":"UP","message":"Service is running"}`
- `GET /docs` -> Swagger UI (Bearer JWT supported)
- `GET /v3/api-docs` -> OpenAPI 3 JSON specification

### M1 — Authentication
- `POST /api/auth/register` (`CUSTOMER`, `RESTAURANT`, or `RIDER`; `ADMIN` returns `403`)
- `POST /api/auth/login` -> `{"token","userId","email","role"}`
- `GET /api/auth/me` (Bearer JWT required)

### M2 — Order Management
Create order (`CUSTOMER` JWT + `Idempotency-Key` header):
```bash
curl -X POST http://localhost:8080/api/orders \
  -H "Authorization: Bearer <CUSTOMER_JWT>" \
  -H "Idempotency-Key: order-req-001" \
  -H "Content-Type: application/json" \
  -d '{"restaurant_id":"<RESTAURANT_UUID>","total":299.00,"delivery_lat":18.5204,"delivery_lng":73.8567}'
```
Response fields: `id`, `status`, `total`, `payment_status`, `customer_id`, `restaurant_id`, `rider_id`, `delivery_lat`, `delivery_lng`, `created_at`, `updated_at`.

Retrieve order (`GET /api/orders/{id}`):
```bash
curl http://localhost:8080/api/orders/<ORDER_UUID> \
  -H "Authorization: Bearer <JWT>"
```

Transition order status (`POST /api/orders/{id}/status`):
```bash
curl -X POST http://localhost:8080/api/orders/<ORDER_UUID>/status \
  -H "Authorization: Bearer <RESTAURANT_JWT>" \
  -H "Content-Type: application/json" \
  -d '{"status":"ACCEPTED"}'
```

**State Transition & Cancellation Rules:**
- Happy path: `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`
- `PLACED -> ACCEPTED`: owning `RESTAURANT` or `ADMIN`; requires `payment_status = SUCCEEDED` (`409` otherwise).
- `ACCEPTED -> READY`: owning `RESTAURANT` or `ADMIN`; publishes `OrderReadyEvent` for post-commit Redis Streams dispatch.
- `READY -> PICKED_UP`: assigned `RIDER` or `ADMIN`; requires an assigned rider.
- `PICKED_UP -> DELIVERED`: assigned `RIDER` or `ADMIN`; decrements rider `active_orders` exactly once.
- Cancellation: `CUSTOMER` may cancel while `PLACED`; owning `RESTAURANT` or `ADMIN` may cancel before `PICKED_UP`. Invalidates any pending offer and releases active rider capacity if assigned.

### M6 — Signed Payment Webhook
- `POST /api/payments/webhook` (public endpoint authenticated via `X-Signature`)
- Header: `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(PAYMENT_WEBHOOK_SECRET, "<t>.<raw body>")>`
- Security: raw-body HMAC verification before JSON parsing, constant-time `MessageDigest.isEqual`, 300s timestamp tolerance, `BigDecimal.compareTo` amount check, unique `event_id` replay/conflict rejection (`409 CONFLICT` on replayed or conflicting event IDs).

Mock payment provider:
```bash
PAYMENT_WEBHOOK_SECRET=change-me-dev-only python scripts/mock_payment.py \
  --base-url http://localhost:8080 \
  --order-id <ORDER_UUID> \
  --amount 299.00
```

### M3 — Rider Locations (Redis)
Update rider location (`RIDER` JWT matching rider profile owner):
```bash
curl -X POST http://localhost:8080/api/riders/<RIDER_UUID>/location \
  -H "Authorization: Bearer <RIDER_JWT>" \
  -H "Content-Type: application/json" \
  -d '{"lat":18.5204,"lng":73.8567}'
```
- Redis keys: `riders:locations` (GEO) and `riders:last_seen` (ZSET with server epoch ms), updated atomically via Lua script (ignoring out-of-order older timestamps).
- Online threshold: `< 60` seconds since last ping (`>= 60s` is offline).
- Stale cleanup: atomic Lua script validates `last_seen` before bounded `ZREM` from both keys.

### M4 — Asynchronous Dispatch & Rider Offers
Retrieve active pending offers (`RIDER` JWT matching rider profile owner):
```bash
curl http://localhost:8080/api/riders/<RIDER_UUID>/offers \
  -H "Authorization: Bearer <RIDER_JWT>"
```
Response:
```json
{
  "offers": [
    {
      "offer_id": "550e8400-e29b-41d4-a716-446655440000",
      "order_id": "660e8400-e29b-41d4-a716-446655440000",
      "expires_at": "2026-12-24T12:00:30Z"
    }
  ]
}
```

Accept an offer (`RIDER` JWT matching rider profile owner):
```bash
curl -X POST http://localhost:8080/api/riders/<RIDER_UUID>/offers/<OFFER_UUID>/accept \
  -H "Authorization: Bearer <RIDER_JWT>"
```
Response:
```json
{
  "offer_id": "550e8400-e29b-41d4-a716-446655440000",
  "order_id": "660e8400-e29b-41d4-a716-446655440000",
  "rider_id": "770e8400-e29b-41d4-a716-446655440000",
  "offer_status": "ACCEPTED",
  "order_status": "READY"
}
```

**Background Worker & Expiration Behavior:**
- Marking an order `READY` emits `OrderReadyEvent`, published to Redis Stream `tomato:dispatch:jobs` via `@TransactionalEventListener(AFTER_COMMIT)`.
- `DispatchStreamConsumer` reads via `XREADGROUP` (`tomato-dispatch-workers`), invokes `DispatchService.dispatchOrder` transactionally, and acknowledges (`XACK`) only after commit.
- Offers expire after `30` seconds (`expires_at`). `acceptOffer` enforces the exact expiration boundary itself (`409` when `now >= expires_at`), and `OfferExpirationService` sweeps expired `PENDING` offers, marks them `EXPIRED`, and re-queues the order after commit for the next eligible rider.
- `DispatchRecoveryService` periodically reconciles `READY` unassigned orders without a valid `PENDING` offer (covering Redis outages, consumer crashes, and no-rider backoff retries).

### M5 — Real-Time Order Tracking (SSE) & ETA
Subscribe as the owning `CUSTOMER` or `ADMIN`:
```bash
curl -N http://localhost:8080/api/orders/<ORDER_UUID>/track \
  -H "Authorization: Bearer <CUSTOMER_JWT>"
```
- Streams `text/event-stream` (`Cache-Control: no-cache`, `X-Accel-Buffering: no`) via Spring `SseEmitter`.
- Emits an immediate `snapshot` on connect/reconnect, followed by `status_changed`, `rider_assigned`, `location_updated`, `heartbeat` (~15s), and terminal `delivered` / `cancelled` events that close the stream.
- **Dynamic ETA (`EtaService`)**: Straight-line Haversine distance (`ceil(distance_km / ETA_AVERAGE_SPEED_KMH * 60)`). Before pickup: rider -> restaurant + restaurant -> customer. After pickup: rider -> customer. `DELIVERED` returns `0`; `CANCELLED`, offline riders, and missing coordinates return `null`. *(Straight-line estimate only; does not model road networks or traffic.)*
- **Single-instance note**: Uses an in-memory subscriber registry; multi-instance horizontal scaling would add Redis Pub/Sub fan-out.

### M7 — Grounded AI Customer Support
Ask about an order as the owning `CUSTOMER` or `ADMIN`:
```bash
curl -X POST http://localhost:8080/api/support/ask \
  -H "Authorization: Bearer <CUSTOMER_JWT>" \
  -H "Content-Type: application/json" \
  -d '{"order_id":"<ORDER_UUID>","question":"Where is my order?"}'
```
Operations delay inspection (`ADMIN` only):
```bash
curl http://localhost:8080/api/support/ops/orders/<ORDER_UUID>/delay \
  -H "Authorization: Bearer <ADMIN_JWT>"
```
- **Tools (proposed read-only names, bound strictly to authorized `order_id`)**: `get_order_status`, `get_rider_location`, `get_order_eta`, `classify_delay_reason`.
- **Google Gemini Integration (OpenAI-Compatible Endpoint)**: Configured via `AI_ENABLED=true`, `AI_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai/`, `AI_API_KEY` (env-only), and `AI_MODEL=gemini-3.5-flash-lite`. [OpenAiCompatibleLlmClient.java](src/main/java/com/example/tomato/support/OpenAiCompatibleLlmClient.java) preserves `extra_content.google.thought_signature` across multi-turn tool calls, while [AiRateLimitCoordinator.java](src/main/java/com/example/tomato/support/AiRateLimitCoordinator.java) enforces concurrency limits (`AI_MAX_CONCURRENT_REQUESTS`), sliding-window provider RPM budgets, `Retry-After` cooldowns on `429`, bounded jittered retries on transient `5xx`, and an overall request time budget.
- **Accuracy & Grounding**: Customer-visible cancellation reasons from `order_status_history` are sanitized as untrusted data and surfaced in fallback & tools (or `"A cancellation reason was not recorded."` when absent); READY-assigned responses avoid unsupported movement claims (`"a rider has been assigned for pickup"`). Structured fields (`status`, `eta_minutes`, `delay_reason`) come strictly from PostgreSQL/Redis, and ungrounded/failed responses return `source: "FACTUAL_FALLBACK"`.
- **Admin AI Metrics**: `GET /api/support/ops/metrics` (`ADMIN` only) exposes request, provider-call, `429`/`503`/timeout, fallback, and latency counters without secrets.

### Bonus — Configurable Redis API Rate Limiting
- [ApiRateLimitFilter.java](src/main/java/com/example/tomato/ratelimit/ApiRateLimitFilter.java) + [RateLimitService.java](src/main/java/com/example/tomato/ratelimit/RateLimitService.java) execute an atomic Redis Lua `INCR`/`PEXPIRE`/`PTTL` limiter after JWT authentication.
- Keys authenticated endpoints (`POST /api/orders`, `POST /api/support/ask`, `POST /api/riders/{id}/location`, `GET /api/riders/{id}/offers`) per `user:<id>` so shared NAT/evaluator IPs never collide across actors, while unauthenticated routes key by `remoteAddr` (ignoring `X-Forwarded-For` unless `RATE_LIMIT_TRUST_PROXY_HEADERS=true`).
- Valid payment webhook retries remain allowed while excessive invalid webhook requests (`401`/`400`) are throttled (`RATE_LIMIT_WEBHOOK_INVALID_PER_MIN`). Limit breaches return `HTTP 429`, `Retry-After`, and standard `ErrorResponse`.

### Evaluation Actors (`EVAL_MODE=true`)
```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":18.5204,"lng":73.8567},"rider_capacity":2}'
```

## Running Tests
```bash
# Run all integration & concurrency tests (PostgreSQL 15 + Redis 7 via Testcontainers)
mvn clean verify

# Run G1 dispatch concurrency tests only
mvn test -Dtest=DispatchIntegrationTest

# Run 25-order end-to-end HTTP dispatch load test
mvn test -Dtest=DispatchLoadIntegrationTest

# Optional live Google Gemini verification (requires AI_ENABLED=true, AI_API_KEY, EVAL_MODE=true on running stack)
python scripts/test_gemini.py --base-url http://localhost:8080

# G2 moving-rider simulator & 300-order stress test (stdlib Python, 15x travel acceleration)
python scripts/simulator.py --riders 10 --orders 20 --duration 30
python scripts/simulator.py --riders 100 --orders 200 --duration 120
python scripts/simulator.py --riders 100 --orders 300 --duration 120
```

## Performance & Deployment Readiness
- **Production Verification & Competition Results**: See [docs/PRODUCTION_VERIFICATION.md](docs/PRODUCTION_VERIFICATION.md).
  - **Local Maven Suite (`mvn clean verify`)**: `91/91` passing integration, concurrency, and AI tool-calling tests (`0` failures, `0` skipped).
  - **V4 Production Regression, Targeted Checks & Bounded Load**:
    - Historical full regression (`scripts/production_e2e_test.py --mode full`): **82 PASS / 1 FAIL (`M7-01`) / 1 BLOCKED (`M1-08` prior to owner admin provisioning)**.
    - Targeted smoke (`--mode smoke`): **15 PASS / 0 FAIL / 0 BLOCKED**.
    - Targeted admin verification (`--mode admin`): **6 PASS / 0 FAIL / 0 BLOCKED** (`ADM-01`..`ADM-06` + manual `/ui/admin.html` browser login; `ADMIN_SEED_ENABLED=false` verified afterwards). All four roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) have authenticated on production.
    - Targeted paced AI (`--mode ai` on `PICKED_UP`): **2 PASS / 1 FAIL** (`AI-01` `"Where is my order?"` and `AI-02` `"Where is my rider?"` passed with `AI_TOOL_CALLS`; `AI-03` `"Why is my order late?"` served grounded `FACTUAL_FALLBACK`).
    - Bounded load (`25` orders / `10` riders): **25/25 delivered** (`2,750` HTTPS requests, `23.28 RPS`, `0` 5xx, `0` duplicates/capacity violations).
  - **V3 300-Order Benchmark (Stage F)**: On Azure `Standard_B2ats_v2` (887 MiB RAM + external Azure PostgreSQL B1ms + Redis 7), Stage F delivered `300/300` orders over `120.02s` + `65.12s` drain at `227.28 RPS` (`42,078` HTTPS requests, client dispatch `avg=214.32 ms`, `p95=400.68 ms`, `0` `4xx`/`429`/`5xx`, `0` duplicates, `0` capacity violations).
- **Active Production AI Provider**: `AI_BASE_URL=https://openrouter.ai/api/v1` with `AI_MODEL=openrouter/free` (switched from Gemini because Gemini does not support the Azure East Asia deployment region). Genuine `AI_TOOL_CALLS` verified on `PICKED_UP`, `DELIVERED`, and `CANCELLED` orders; free-tier routing variability (`429` / grounding checks) degrades safely to deterministic `FACTUAL_FALLBACK`.
- **Owner Admin Provisioning**: `ADMIN_SEED_ENABLED=false` in production and no public `ADMIN` registration route exists. To provision one owner-controlled admin via `AdminBootstrapRunner`, temporarily set `ADMIN_SEED_ENABLED=true`, `ADMIN_EMAIL`, and `ADMIN_PASSWORD` (min 8 chars) on startup, verify login, then set `ADMIN_SEED_ENABLED=false` and remove `ADMIN_EMAIL`/`ADMIN_PASSWORD` from the runtime environment.
- **Known Limitations**:
  - Single-instance in-memory SSE registry (`SseEmitter` fan-out requires Redis Pub/Sub for multi-instance horizontal scaling).
  - Haversine straight-line ETA estimate (no live road/traffic routing).
  - `openrouter/free` quota/model routing can fall back to `FACTUAL_FALLBACK` under rate limits or ungrounded responses.
  - `ADMIN_SEED_ENABLED=false` in production; no public admin registration.
- **Cloud & Azure Deployment**: See [AZURE_DEPLOYMENT.md](AZURE_DEPLOYMENT.md), [docker-compose.azure.yml](docker-compose.azure.yml), [DEPLOYMENT.md](DEPLOYMENT.md), and [docker-compose.prod.yml](docker-compose.prod.yml) for `PORT`, PostgreSQL TLS `verify-full`, `REDIS_URL`/`REDIS_SSL`, `HEALTHCHECK`, Caddy HTTPS, and single-instance SSE proxy instructions.

## Optional Web Demo Interface (`/ui/`)
A lightweight, dependency-free HTML5/CSS3/vanilla-JS interface is served directly by Spring Boot at `/ui/` to demonstrate the backend APIs without introducing a Node.js runtime or separate frontend container:
- **Landing & Evaluator Quickstart** (`/ui/`): Live `/health` indicator, 4 role portals, and Swagger `/docs` link.
- **Interactive Walkthrough** (`/ui/demo.html`): Provisions isolated actors via `POST /api/eval/actors`, creates orders, displays the external `scripts/mock_payment.py` command (never embedding `PAYMENT_WEBHOOK_SECRET`), runs kitchen/rider steps, streams SSE, and queries AI support.
- **Role Dashboards** (all 4 roles verified on production without exposing credentials):
  - **Customer** (`/ui/customer.html`): Register or log in as `CUSTOMER`, place idempotent orders, track live SSE status & Leaflet map coordinates, and query AI support.
  - **Restaurant** (`/ui/restaurant.html`): Register or log in as `RESTAURANT`, inspect incoming orders, and transition paid orders through `ACCEPTED` -> `READY`.
  - **Rider** (`/ui/rider.html`): Register or log in as `RIDER`, send GPS pings (`POST /api/riders/{id}/location`), accept dispatched offers, and complete `PICKED_UP` -> `DELIVERED`.
  - **Admin** (`/ui/admin.html`): Login-only portal (public `ADMIN` registration disabled) for viewing `/api/support/ops/metrics` and `/api/support/ops/orders/{id}/delay` using an owner-provisioned `ADMIN` account (`ADMIN_SEED_ENABLED=false` in production).

### Test logins
Demo-only accounts for evaluator testing on `https://tomato-live-amit26.eastasia.cloudapp.azure.com` (never use personal or production-secret passwords):

| Role | Email | Password |
|---|---|---|
| `CUSTOMER` | `demo-customer@tomatolive.test` | `DemoCust#2026!` |
| `RESTAURANT` | `demo-restaurant@tomatolive.test` | `DemoRest#2026!` |
| `RIDER` | `demo-rider@tomatolive.test` | `DemoRider#2026!` |
| `ADMIN` | `demo-admin@tomatolive.test` | `DemoAdmin#2026!` |

| Landing Page | Interactive Demo | Live Map & AI Support |
|---|---|---|
| ![Landing Page](docs/screenshots/landing-desktop.png) | ![Interactive Demo](docs/screenshots/interactive-demo.png) | ![Live Map](docs/screenshots/live-tracking-map.png) |

## Feature Status

| Requirement | Module | Status |
|-------------|--------|--------|
| M1 | Authentication (JWT, BCrypt, roles, ownership, eval actors) | ✅ Complete |
| M2 | Order state machine & idempotent creation | ✅ Complete |
| M3 | Rider locations (Redis GEO + ZSET + Lua cleanup + nearest search) | ✅ Complete |
| M4 | Asynchronous dispatch (Redis Streams, 30s expiry, atomic accept, recovery) | ✅ Complete |
| M5 | Live tracking (SSE + Haversine ETA) | ✅ Complete |
| M6 | Payments (HMAC-SHA256 signed webhook, 409 replay rejection) | ✅ Complete |
| M7 | AI support (4 read-only tools, delay classification, Gemini OpenAI-compat, RPM/concurrency protection & fallback) | ✅ Complete |
| Bonus | Configurable Redis atomic API rate limiting (`429` + `Retry-After`) & cloud deployment prep | ✅ Complete |

## AI Usage Log

| Date | Task | AI Tool Used |
|------|------|--------------|
| 2026-12-21 | Initial project setup, pom.xml, docker-compose, V1 schema, entities | Cursor/Claude |
| 2026-12-22 | Fixed RiderRepository/PaymentEvent/timezone; implemented M1 JWT auth, error handling, eval actors, OpenAPI | Antigravity |
| 2026-12-23 | Code review fixes, V2 migration, M2 order state machine, M6 signed webhook, M3 Redis rider locations, tests & docs | Antigravity |
| 2026-12-24 | Review fixes (409 webhook replay, atomic Redis stale cleanup, auth ordering, prod eval flag), V3 migration, M4 Redis Streams dispatch engine, G1 concurrency & load tests | Antigravity |
| 2026-12-25 | M5 SSE + ETA, M7 Gemini tool calling, AI accuracy & concurrency/RPM protection, G2 simulator & 300-order stress tests, Phase 9 dispatch optimizations, Redis API rate limiting, cloud deployment prep & docs | Antigravity |
| 2026-12-26 | V4 AI ETA & deduplication release (`085c7b9`), Azure V4 deployment, `91/91` Maven, `82/84` prod E2E, `25/25` V4 load regression, 4-role browser verification & V4 reports | Antigravity |
| 2026-12-27 | Final V4 operational verification (`--mode admin` `6/6` + manual browser admin login + `ADMIN_SEED_ENABLED=false`, `--mode ai` `2/3` `AI_TOOL_CALLS`), documentation & submission audit | Antigravity |
| 2026-12-27 | Scheduled stale rider cleanup (`@Scheduled(fixedDelay = 10_000)`), `RATE_LIMIT_ORDERS_PER_MIN=1000`, and demo test logins | Antigravity |
