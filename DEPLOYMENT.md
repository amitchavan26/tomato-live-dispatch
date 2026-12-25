# Tomato Live — Production & Cloud Deployment Guide

This guide prepares the Tomato Live Spring Boot 4.1.3 backend for single-instance cloud deployment (Render, Railway, Fly.io, AWS ECS/EC2, or VPS Docker) without creating or purchasing paid cloud resources automatically.

---

## 1. Required Infrastructure

- **Runtime**: Java 21 / Docker (`Dockerfile` multi-stage build on `eclipse-temurin:21-jre-alpine`)
- **PostgreSQL 15+**: Managed PostgreSQL (with `currentSchema=tomato` and TLS `?sslmode=require`)
- **Redis 7+**: Managed Redis (GEO, ZSET, Streams `XREADGROUP` + Lua script support; optional TLS `rediss://` / `REDIS_SSL=true`)
- **Memory**: Minimum 512 MB RAM (1 GB recommended for embedded Tomcat + HikariCP + Lettuce + background stream worker)

> **Operational Longevity Note (Competition Evaluation Window through 31 January 2027):**
> Keep the hosted PostgreSQL & Redis instances provisioned (never run `docker compose down -v`), avoid expiring temporary trial credentials, and verify health endpoints remain reachable cleanly through 31 January 2027.

---

## 2. Environment Variable Checklist

### Required Security & Core Variables (`prod` profile)

| Variable | Description | Example / Requirement |
|----------|-------------|-----------------------|
| `SPRING_PROFILES_ACTIVE` | Activates production security checks | `prod` |
| `PORT` / `SERVER_PORT` | Cloud host injected port (`PORT` takes precedence) | `8080` |
| `POSTGRES_URL` | Hosted JDBC PostgreSQL URL with schema & TLS | `jdbc:postgresql://<host>:5432/<db>?currentSchema=tomato&sslmode=require` |
| `POSTGRES_USER` | Database username | `<db-user>` |
| `POSTGRES_PASSWORD` | Database password | `<strong-secret>` |
| `REDIS_URL` | Optional full Redis URI (`redis://` or `rediss://`) | `rediss://default:<password>@<host>:6379` |
| `REDIS_HOST` / `REDIS_PORT` | Used when `REDIS_URL` is blank | `redis` / `6379` |
| `REDIS_PASSWORD` / `REDIS_SSL` | Redis auth + TLS when not using `REDIS_URL` | `<secret>` / `true` |
| `JWT_SECRET` | **Required in `prod`:** >= 32 bytes random secret (dev placeholders rejected at startup) | `<openssl rand -base64 48>` |
| `JWT_EXPIRATION` | Token lifetime in ms | `86400000` |
| `PAYMENT_WEBHOOK_SECRET` | Exact competition HMAC-SHA256 webhook secret | `<competition-secret>` |
| `EVAL_MODE` | Enables `POST /api/eval/actors` (keep `false` outside competition eval) | `true` (competition) / `false` (strict prod) |
| `ADMIN_SEED_ENABLED` | Controlled bootstrap admin creation (`false` by default) | `false` |

### AI Support, ETA & Rate Limiting Variables

| Variable | Default | Notes |
|----------|---------|-------|
| `AI_ENABLED` | `false` | Set `true` to call Gemini/OpenAI-compatible endpoint |
| `AI_BASE_URL` | `https://api.openai.com/v1` | For Gemini: `https://generativelanguage.googleapis.com/v1beta/openai/` |
| `AI_API_KEY` | `""` | Environment-only secret; never commit or log |
| `AI_MODEL` | `gpt-4o-mini` | Verified fast Gemini model: `gemini-3.5-flash-lite` |
| `AI_TIMEOUT_SECONDS` | `10` | Recommended `20` for Gemini |
| `AI_MAX_CONCURRENT_REQUESTS` | `2` | Bounded in-flight LLM requests |
| `AI_MAX_PROVIDER_REQUESTS_PER_MINUTE` | `10` | Sliding-window provider budget across all turns |
| `AI_ACQUIRE_TIMEOUT_MS` | `250` | Fast degradation to `FACTUAL_FALLBACK` when busy |
| `AI_RATE_LIMIT_COOLDOWN_SECONDS` | `60` | Fallback cooldown on HTTP `429` (respects `Retry-After`) |
| `AI_MAX_RETRIES` | `1` | Bounded backoff retry for transient `502/503/504` |
| `ETA_AVERAGE_SPEED_KMH` | `20.0` | Straight-line Haversine speed assumption |
| `RATE_LIMIT_ENABLED` | `true` | Redis atomic API rate limiter |
| `RATE_LIMIT_TRUST_PROXY_HEADERS` | `false` | Set `true` only behind a trusted reverse proxy |

---

## 3. PostgreSQL & Redis Setup

1. Ensure the target database exists; Flyway (`V1__initial_schema.sql`, `V2__order_payment_status.sql`, `V3__dispatch_improvements.sql`) automatically creates and validates the `tomato` schema on startup with `spring.jpa.hibernate.ddl-auto=validate`.
2. For hosted PostgreSQL requiring TLS, include `?currentSchema=tomato&sslmode=require` in `POSTGRES_URL`.
3. For hosted Redis (Redis 7+ / Upstash / Railway Redis) using TLS, either set `REDIS_URL=rediss://default:<password>@<host>:<port>` or `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `REDIS_SSL=true`.
4. Never expose PostgreSQL (`5432`) or Redis (`6379`) ports publicly in production; use [docker-compose.prod.yml](file:///d:/Live%20Projects/tomato-live-dispatch/docker-compose.prod.yml) on VPS hosts.

---

## 4. Docker Build & Run Instructions

### Local / VPS Production Stack (No Public DB/Redis Ports)
```bash
docker compose -f docker-compose.yml -f docker-compose.prod.yml config --quiet
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build --wait
docker compose -f docker-compose.yml -f docker-compose.prod.yml ps -a
```

### Standalone Container Against Managed Postgres & Redis
```bash
docker build -t tomato-live:prod .
docker run -d --name tomato-live \
  -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=prod \
  -e PORT=8080 \
  -e POSTGRES_URL="jdbc:postgresql://<host>:5432/<db>?currentSchema=tomato&sslmode=require" \
  -e POSTGRES_USER="<user>" \
  -e POSTGRES_PASSWORD="<password>" \
  -e REDIS_URL="rediss://default:<password>@<redis-host>:6379" \
  -e JWT_SECRET="<strong-32+-byte-secret>" \
  -e PAYMENT_WEBHOOK_SECRET="<webhook-secret>" \
  -e EVAL_MODE=true \
  tomato-live:prod
```

---

## 5. Health Verification & Background Workers

- `GET /health` returns `HTTP 200`: `{"status":"UP","message":"Service is running"}`.
- `GET /docs` and `GET /v3/api-docs` expose Swagger UI and OpenAPI JSON without auth.
- `DispatchStreamConsumer` (`SmartLifecycle` phase `Integer.MAX_VALUE`) initializes consumer group `tomato-dispatch-workers`, starts last, and stops first during `SIGTERM` graceful shutdown (`spring.lifecycle.timeout-per-shutdown-phase=15s`), preserving clean database/Redis pool teardown.

---

## 6. SSE & Reverse Proxy Requirements

`GET /api/orders/{id}/track` uses Spring `SseEmitter` (`text/event-stream`) with `Cache-Control: no-cache`, `X-Accel-Buffering: no`, and 15-second `heartbeat` events.

- **Reverse Proxy (Nginx / Cloudflare / Caddy / ALB)**:
  - Disable response buffering (`proxy_buffering off;` on `/api/orders/*/track`).
  - Set upstream read timeout >= `1800s` (or allow clients to reconnect cleanly; reconnect immediately emits a fresh `snapshot`).
- **Single-Instance Requirement**:
  - SSE subscribers are held in an in-memory `ConcurrentHashMap`. Deploy **1 application replica** (horizontal multi-instance scaling would require adding Redis Pub/Sub fan-out).
  - Similarly, `AiRateLimitCoordinator` enforces AI provider concurrency/RPM budgets per instance.

---

## 7. Troubleshooting

- **Startup fails in `prod` with JWT error**: Verify `JWT_SECRET` is >= 32 bytes and not a known development placeholder (`change-me-dev-only`).
- **`/api/eval/actors` returns 401/404**: Confirm `EVAL_MODE=true` is injected into the container environment.
- **Support endpoint returns `FACTUAL_FALLBACK`**: Check `AI_ENABLED=true`, valid `AI_API_KEY`, `AI_MODEL=gemini-3.5-flash-lite`, or container logs for `HTTP 429` / timeout warnings (API keys are never logged).
- **SSE stalls behind proxy**: Confirm response buffering is disabled and HTTP/1.1 chunked streaming is enabled.
