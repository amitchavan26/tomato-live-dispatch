# Tomato Live — Azure Production Deployment Guide

This guide documents how to deploy **Tomato Live Dispatch** onto the Azure for Students `Standard_B2ats_v2` VM (2 vCPUs, 887 MiB RAM, 2 GB swap, Ubuntu 24.04 LTS) backed by external **Azure Database for PostgreSQL Flexible Server** (`tomato-live-db-amit26.postgres.database.azure.com`, PostgreSQL 15.20, TLS 1.3 `verify-full`, schema `tomato`).

Because the VM has only 887 MiB physical RAM (~600 MiB free before app startup), **never run Maven builds on the Azure VM**. Build the `linux/amd64` Docker image locally, export it as a `.tar` archive, transfer it with `scp`, and run `docker-compose.azure.yml` (`app` + `redis` + `caddy`).

---

## Memory Budget & Trade-offs (887 MiB RAM + 2 GB Swap)

| Component | Configuration | Approximate Memory |
|---|---|---|
| JVM (`app`) | `JAVA_TOOL_OPTIONS=-Xms96m -Xmx320m -XX:+UseSerialGC` | ~320 MiB heap + ~120 MiB metaspace/native |
| Tomcat | `TOMCAT_MAX_THREADS=30`, `TOMCAT_MIN_SPARE_THREADS=5`, `TOMCAT_ACCEPT_COUNT=50` | Reduced thread stack footprint (~30 MiB) |
| HikariCP | `DB_POOL_SIZE=5`, `DB_POOL_MIN_IDLE=1` | Fits burstable Azure PostgreSQL & low RAM |
| SSE Fan-out | `TrackingService` bounded executor (core=2, max=4, queue=512) | Minimal fixed footprint |
| Redis 7 Alpine | `--appendonly yes --appendfsync everysec --maxmemory 96mb --maxmemory-policy noeviction` | <= 96 MiB dataset + AOF rewrite headroom |
| Caddy 2 Alpine | Reverse proxy + automatic Let's Encrypt TLS | ~30–40 MiB |

**Trade-offs:**
- `UseSerialGC` avoids multi-threaded GC pause/memory overhead on a 2-vCPU, <1 GiB RAM VM, trading slightly higher stop-the-world pauses under heavy allocation for predictable low RSS.
- `DB_POOL_SIZE=5` and `TOMCAT_MAX_THREADS=30` limit peak concurrent DB-bound requests compared to local defaults (`20` / `200`), which is appropriate for a single B2ats_v2 node and external PostgreSQL.
- `noeviction` guarantees Redis Streams dispatch jobs and rider GEO keys are never silently dropped; monitor Redis memory if running extended stress tests.

---

## 1. Local Docker Image Build (`linux/amd64`)

Run from the repository root (`D:\Live Projects\tomato-live-dispatch`) on your Windows machine:

```powershell
docker build --platform linux/amd64 -t tomato-live-app:production .
docker save -o C:\Users\Amit\Downloads\tomato-live-app.tar tomato-live-app:production
```

Verify the archive exists:

```powershell
Get-Item C:\Users\Amit\Downloads\tomato-live-app.tar | Select-Object Name, Length
```

---

## 2. Transfer Image to Azure VM via SCP

Replace `<AZURE_USER>` and `<AZURE_VM_IP_OR_HOST>` with your VM user and public IP/DNS:

```powershell
scp C:\Users\Amit\Downloads\tomato-live-app.tar <AZURE_USER>@<AZURE_VM_IP_OR_HOST>:~/tomato-live-app.tar
```

---

## 3. Load Image & Pull Latest Deployment Files on Azure VM

SSH into the Azure VM and load the prebuilt image:

```bash
cd ~/tomato-live-dispatch
git pull origin main
docker load -i ~/tomato-live-app.tar
docker images tomato-live-app:production
rm -f ~/tomato-live-app.tar
```

---

## 4. Secure Environment File Creation (`.env.azure`)

Create `.env.azure` directly on the Azure VM from `.env.azure.example` (never commit `.env.azure`):

```bash
cd ~/tomato-live-dispatch
cp .env.azure.example .env.azure
chmod 600 .env.azure
```

Generate a strong 32+ byte `JWT_SECRET`:

```bash
openssl rand -base64 48
```

Edit `.env.azure` (`nano .env.azure`) and set real values for:
- `APP_DOMAIN=tomato-live-amit26.eastasia.cloudapp.azure.com` (Azure NSG must allow inbound TCP **80** and **443**)
- `POSTGRES_URL=jdbc:postgresql://tomato-live-db-amit26.postgres.database.azure.com:5432/tomato?currentSchema=tomato&sslmode=verify-full&sslrootcert=/etc/ssl/certs/ca-certificates.crt`
- `POSTGRES_USER=tomatoadmin`
- `POSTGRES_PASSWORD`
- `JWT_SECRET`
- `PAYMENT_WEBHOOK_SECRET`
- `AI_ENABLED=true`
- `AI_BASE_URL=https://openrouter.ai/api/v1` (OpenRouter is used in Azure East Asia production because Gemini is region-restricted there)
- `AI_MODEL=openrouter/free`
- `AI_API_KEY` (your OpenRouter API key)
- `EVAL_MODE=true` (for competition evaluation)

---

## 5. Docker Compose Startup

Start Redis, the prebuilt Spring Boot app, and Caddy:

```bash
cd ~/tomato-live-dispatch
docker compose --env-file .env.azure -f docker-compose.azure.yml up -d
```

Check container status and memory usage:

```bash
docker compose --env-file .env.azure -f docker-compose.azure.yml ps -a
free -m
docker stats --no-stream
```

---

## 6. Health Verification

Verify internal app health and container health checks:

```bash
docker compose --env-file .env.azure -f docker-compose.azure.yml exec app wget -qO- http://localhost:8080/health
```

Expected output includes `"status":"UP"`.

---

## 7. HTTPS Verification (Caddy + Swagger UI + SSE)

From your local machine or the VM:

```bash
# HTTP -> HTTPS redirect
curl -I http://tomato-live-amit26.eastasia.cloudapp.azure.com/health

# HTTPS health
curl -fsS https://tomato-live-amit26.eastasia.cloudapp.azure.com/health

# Root redirects to /docs
curl -I https://tomato-live-amit26.eastasia.cloudapp.azure.com/

# OpenAPI JSON uses https://tomato-live-amit26.eastasia.cloudapp.azure.com
curl -fsS https://tomato-live-amit26.eastasia.cloudapp.azure.com/v3/api-docs | head -c 500

# SSE streaming through Caddy (verify unbuffered headers & live snapshot)
curl -N -H "Authorization: Bearer <CUSTOMER_OR_ADMIN_JWT>" \
  https://tomato-live-amit26.eastasia.cloudapp.azure.com/api/orders/<ORDER_UUID>/track
```

Open `https://tomato-live-amit26.eastasia.cloudapp.azure.com/docs` in a browser to confirm Swagger UI loads over HTTPS and executes requests against `https://tomato-live-amit26.eastasia.cloudapp.azure.com`.

---

## 8. Redis Persistence Verification

Confirm Redis is running with AOF enabled, `noeviction`, and `96mb` maxmemory, and is not exposed on the host:

```bash
docker compose --env-file .env.azure -f docker-compose.azure.yml exec redis redis-cli config get appendonly maxmemory maxmemory-policy
docker compose --env-file .env.azure -f docker-compose.azure.yml exec redis redis-cli ping
```

---

## 9. PostgreSQL Verification (TLS 1.3 + Flyway + Schema)

Confirm Flyway migrations (`V1`, `V2`, `V3`) and Hibernate `ddl-auto=validate` succeeded in app logs:

```bash
docker compose --env-file .env.azure -f docker-compose.azure.yml logs app | grep -E "Flyway|Validated|Started TomatoApplication|HikariPool"
```

---

## 10. Restart Recovery

Test that containers recover cleanly across restarts while preserving Redis AOF data and Caddy TLS certificates:

```bash
docker compose --env-file .env.azure -f docker-compose.azure.yml restart app
docker compose --env-file .env.azure -f docker-compose.azure.yml ps -a
```

---

## 11. Log Inspection

Tail logs for all services or a single service:

```bash
docker compose --env-file .env.azure -f docker-compose.azure.yml logs --tail=100 -f app
docker compose --env-file .env.azure -f docker-compose.azure.yml logs --tail=100 caddy
docker compose --env-file .env.azure -f docker-compose.azure.yml logs --tail=100 redis
```

---

## 12. Safe Application Updates and Rollback

Before loading a new `tomato-live-app:production` image, tag the currently working image as a rollback target:

```bash
# 1. Tag current working image for rollback
docker tag tomato-live-app:production tomato-live-app:rollback

# 2. Load the new image and recreate only the app container
docker load -i ~/tomato-live-app.tar
docker compose --env-file .env.azure -f docker-compose.azure.yml up -d --no-deps app
docker compose --env-file .env.azure -f docker-compose.azure.yml ps -a
```

To roll back if the new image fails health checks:

```bash
docker tag tomato-live-app:rollback tomato-live-app:production
docker compose --env-file .env.azure -f docker-compose.azure.yml up -d --no-deps --force-recreate app
```

Never run `docker compose down -v` in production, as that deletes `redis_azure_data` and `caddy_data` (TLS certificates).
