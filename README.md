# Tomato Live: Order Dispatch and Live Tracking Backend

## Overview
Backend service for the Tomato Live platform, handling authentication, order management, payment webhooks, rider location ingestion, and (upcoming) rider dispatch, live tracking, and AI support.

## Technology Stack
- **Java 21** with **Spring Boot 4.1.3**
- **Spring Web**, **Spring Security**, **Spring Data JPA**, **Spring Data Redis**, **Jakarta Bean Validation**
- **PostgreSQL 15** with **Flyway** schema management (`tomato` schema)
- **Redis 7** (GEO + Sorted Sets + Lua) for rider locations
- **Nimbus JOSE+JWT** (`10.5`) for stateless HS256 JWT authentication
- **springdoc-openapi** (`3.1.1`) for Swagger UI (`/docs`) and OpenAPI (`/v3/api-docs`)
- **JUnit 5 + Testcontainers** (real PostgreSQL 15 and Redis 7) for integration testing

## Architecture Modules
- `auth` - Stateless JWT authentication, BCrypt password hashing, roles, ownership helpers (`SecurityUtils`)
- `common` - Global exception handler and standardized JSON error format (`{"code","message","details"}`)
- `config` - OpenAPI / Swagger configuration
- `eval` - Competition actor seeding endpoint (active only when `EVAL_MODE=true`)
- `health` - Health check endpoint (`GET /health`)
- `order` - Order creation (idempotent), retrieval, state machine, `OrderReadyEvent`
- `payment` - Signed HMAC-SHA256 payment webhook (`POST /api/payments/webhook`)
- `rider` - Rider entity, capacity queries, Redis GEO + last-seen location ingestion & nearest-rider search
- `restaurant` - Restaurant entity and repository
- `dispatch` - Dispatch offer entity and repository (worker planned in M4)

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
| `SERVER_PORT` | HTTP server port | `8080` |
| `POSTGRES_URL` | PostgreSQL JDBC URL | `jdbc:postgresql://localhost:5432/tomato?currentSchema=tomato` |
| `POSTGRES_USER` | PostgreSQL username | `postgres` |
| `POSTGRES_PASSWORD` | PostgreSQL password | `postgres_password` |
| `REDIS_HOST` | Redis hostname | `localhost` |
| `REDIS_PORT` | Redis port | `6379` |
| `JWT_SECRET` | Secret used to sign HS256 JWTs (>= 32 bytes in prod) | `change-me-dev-only` |
| `JWT_EXPIRATION` | JWT expiration in milliseconds | `86400000` (24h) |
| `PAYMENT_WEBHOOK_SECRET` | HMAC-SHA256 secret for payment webhooks | `change-me-dev-only` |
| `WEBHOOK_TIMESTAMP_TOLERANCE_SECONDS` | Allowed webhook timestamp skew (seconds) | `300` |
| `DISPATCH_SEARCH_RADIUS_KM` | Default rider search radius (km) | `5.0` |
| `EVAL_MODE` | Enable `POST /api/eval/actors` (`true`/`false`) | `false` |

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

Retrieve order (`GET /api/orders/{id}` — owning customer, owning restaurant, assigned rider, or admin):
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
- `PLACED -> ACCEPTED`: owning `RESTAURANT` or `ADMIN`; requires `payment_status = SUCCEEDED` (otherwise `409`).
- `ACCEPTED -> READY`: owning `RESTAURANT` or `ADMIN`; publishes `OrderReadyEvent` for post-commit dispatch.
- `READY -> PICKED_UP`: assigned `RIDER` or `ADMIN`; requires an assigned rider.
- `PICKED_UP -> DELIVERED`: assigned `RIDER` or `ADMIN`; releases rider capacity.
- Cancellation (design assumption): `CUSTOMER` may cancel while `PLACED`; owning `RESTAURANT` or `ADMIN` may cancel before `PICKED_UP` (`PLACED`, `ACCEPTED`, `READY`). Cancellation after `PICKED_UP` is rejected (`409`). `DELIVERED` and `CANCELLED` are terminal.

### M6 — Signed Payment Webhook
- `POST /api/payments/webhook` (public endpoint authenticated via `X-Signature`)
- Header: `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(PAYMENT_WEBHOOK_SECRET, "<t>.<raw body>")>`
- Security: raw-body HMAC verification before JSON parsing, constant-time `MessageDigest.isEqual`, 300s timestamp tolerance, `BigDecimal.compareTo` amount check, unique `event_id` replay/conflict handling.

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
- Redis keys: `riders:locations` (GEO) and `riders:last_seen` (ZSET with server epoch ms), updated atomically via Lua script.
- Online threshold: `< 60` seconds since last ping (`>= 60s` is offline).
- Nearest eligible search: `GEOSEARCH` (default `5.0` km, sorted ascending) filtered by online status and PostgreSQL rider capacity (`active_orders < capacity`).

### Evaluation Actors (`EVAL_MODE=true` only)
```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":18.5204,"lng":73.8567},"rider_capacity":2}'
```

## Running Tests
```bash
mvn clean verify
```
All integration tests run against real PostgreSQL 15 and Redis 7 containers via Testcontainers.

## Feature Status

| Requirement | Module | Status |
|-------------|--------|--------|
| M1 | Authentication (JWT, BCrypt, roles, ownership, eval actors) | ✅ Complete |
| M2 | Order state machine & idempotent creation | ✅ Complete |
| M3 | Rider locations (Redis GEO + ZSET + nearest search) | ✅ Complete |
| M4 | Dispatch worker & offer acceptance | ❌ Not yet |
| M5 | Live tracking (SSE + ETA) | ❌ Not yet |
| M6 | Payments (HMAC-SHA256 signed webhook) | ✅ Complete |
| M7 | AI support | ❌ Not yet |

## AI Usage Log

| Date | Task | AI Tool Used |
|------|------|--------------|
| 2026-12-21 | Initial project setup, pom.xml, docker-compose, V1 schema, entities | Cursor/Claude |
| 2026-12-22 | Fixed RiderRepository/PaymentEvent/timezone; implemented M1 JWT auth, error handling, eval actors, OpenAPI | Antigravity |
| 2026-12-23 | Code review fixes, V2 migration, M2 order state machine, M6 signed webhook, M3 Redis rider locations, tests & docs | Antigravity |
