# Tomato Live: Order Dispatch and Live Tracking Backend

## Overview
Backend service for the Tomato Live platform, handling authentication, order management, rider dispatch, live tracking, payments, and AI support.

## Technology Stack
- **Java 21** with **Spring Boot 4.1.3**
- **Spring Web**, **Spring Security**, **Spring Data JPA**, **Jakarta Bean Validation**
- **PostgreSQL 15** with **Flyway** schema management (`tomato` schema)
- **Redis 7** (GEO + Streams) for locations and dispatch
- **Nimbus JOSE+JWT** (`10.5`) for stateless HS256 JWT authentication
- **springdoc-openapi** (`3.1.1`) for Swagger UI (`/docs`) and OpenAPI (`/v3/api-docs`)
- **JUnit 5 + Testcontainers** (real PostgreSQL) for integration testing

## Architecture Modules
- `auth` - JWT authentication, BCrypt password hashing, role-based authorization, ownership helpers
- `common` - Global exception handler and standardized JSON error responses
- `config` - OpenAPI / Swagger configuration
- `eval` - Competition actor seeding endpoint (active only when `EVAL_MODE=true`)
- `health` - Health check endpoint (`GET /health`)
- `order` - Order entities, status history, and repositories
- `rider` - Rider entity and capacity-aware repository
- `restaurant` - Restaurant entity and repository
- `dispatch` - Dispatch offer entity and repository
- `payment` - Payment event entity and repository

## Local Setup

### Prerequisites
- Java 21 JDK
- Maven 3.9+
- Docker & Docker Compose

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
| `JWT_SECRET` | Secret used to sign HS256 JWTs | `change-me-dev-only` |
| `JWT_EXPIRATION` | JWT expiration in milliseconds | `86400000` (24h) |
| `PAYMENT_WEBHOOK_SECRET` | HMAC secret for payment webhooks | `change-me-dev-only` |
| `EVAL_MODE` | Enable `POST /api/eval/actors` (`true`/`false`) | `false` |

### Docker Commands
```bash
# Validate compose file
docker compose config --quiet

# Build and start PostgreSQL, Redis, and the application
docker compose up -d --build

# Check container status
docker compose ps -a

# View application logs
docker compose logs --tail=100 app
```

### Local Run (without app container)
```bash
docker compose up -d postgres redis
mvn spring-boot:run
```

## API Endpoints

### Health & Documentation
- `GET /health` -> `{"status":"UP","message":"Service is running"}`
- `GET /docs` -> Swagger UI (Bearer JWT supported)
- `GET /v3/api-docs` -> OpenAPI 3 JSON specification

### Authentication
Register a user (`CUSTOMER`, `RESTAURANT`, or `RIDER`; `ADMIN` is rejected with `403`):
```bash
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"customer@example.com","password":"Password123!","role":"CUSTOMER"}'
```

Login:
```bash
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"customer@example.com","password":"Password123!"}'
```

Verify current identity:
```bash
curl http://localhost:8080/api/auth/me \
  -H "Authorization: Bearer <JWT_TOKEN>"
```

### Evaluation Actors (`EVAL_MODE=true` only)
> **Security Note:** `POST /api/eval/actors` is disabled by default (`EVAL_MODE=false`, returning `404`). Only enable `EVAL_MODE=true` in isolated competition/evaluation environments, as it allows unauthenticated creation of seeded rider, restaurant, and customer accounts with valid JWTs.

```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":18.5204,"lng":73.8567},"rider_capacity":2}'
```

## Running Tests
```bash
mvn clean verify
```
All integration tests run against a real PostgreSQL 15 container via Testcontainers.

## Current Feature Status

| Feature | Status |
|---------|--------|
| Skeleton & project structure | ✅ Complete |
| Docker Compose & environment config | ✅ Complete |
| Flyway schema & JPA validation (`tomato` schema) | ✅ Complete |
| JWT authentication, BCrypt, roles, ownership helpers | ✅ Complete |
| Global exception handling & Bean Validation | ✅ Complete |
| Evaluation actors endpoint (`EVAL_MODE=true`) | ✅ Complete |
| Swagger UI (`/docs`) & OpenAPI (`/v3/api-docs`) | ✅ Complete |
| Order lifecycle (CRUD + state machine) | ⏳ Pending (M2) |
| Rider location tracking & dispatch worker | ⏳ Pending (M2/M3) |
| SSE tracking & payment webhook | ⏳ Pending (M3) |
| AI support endpoint | ⏳ Pending (M4) |

## AI Usage Log

| Date | Task | AI Tool Used |
|------|------|--------------|
| 2025-12-21 | Initial project setup, pom.xml, docker-compose, application.properties | Cursor/Claude |
| 2025-12-21 | .env.example, README.md creation | Cursor/Claude |
| 2026-12-22 | Fixed RiderRepository/PaymentEvent/timezone issues; implemented M1 JWT auth, global error handling, eval actors endpoint, OpenAPI docs, and Testcontainers integration tests | Antigravity |
