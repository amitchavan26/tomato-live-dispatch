# Tomato Live Dispatch — Azure Production Verification (V3)

- **Web Demo UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/ui/` (`GET /` → `302 /ui/`)
- **Swagger UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/docs`
- **Health Check**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/health`
- **Infrastructure**: Azure `Standard_B2ats_v2` (2 vCPUs, 887 MiB RAM, 2 GB swap), Azure PostgreSQL Flexible Server B1ms (PG 15.20, TLS 1.3 `verify-full`), Redis 7 Alpine (`96mb` `noeviction` + AOF), Caddy 2 HTTPS reverse proxy.
- **Active AI Provider**: OpenRouter (`AI_BASE_URL=https://openrouter.ai/api/v1`, `AI_MODEL=openrouter/free`), switched from Gemini because Gemini does not support the Azure East Asia deployment location.

---

## 1. Functional & Regression Verification (V3 Live on Azure)

| Suite | Scope | Results | Notes |
|---|---|---|---|
| **Targeted Production Smoke** (`--mode smoke`) | 15-step end-to-end journey | **15 PASS / 0 FAIL / 0 BLOCKED** (`14s`) | Eval actors, auth, order, signed webhook (`200`), replay (`409`), `ACCEPTED`, `READY`, ping, offer, accept, SSE, `PICKED_UP`, `DELIVERED`, AI support (`5.6s`). |
| **Full Production E2E** (`scripts/production_e2e_test.py`) | M1–M7, G1, SSE, Rate Limiting | **81 PASS / 2 FAIL / 1 BLOCKED** (`4m51s`) | `P0-03` (`/ui/`), `M1`–`M6`, `G1`, `RL-01` (`429`), `M5-02B` (`406`), `M5-04`/`05`/`06` (SSE `delivered`, reconnect, `cancelled`) all **PASS**. `M1-08` Admin `BLOCKED` (`ADMIN_SEED_ENABLED=false`). `M7-01`/`M7-02` returned grounded `FACTUAL_FALLBACK` on `openrouter/free`; `M7-03` returned `source=AI_TOOL_CALLS`. |
| **Local Role & Journey Suite** (`20 role + 5 journeys`) | All 4 roles (incl. seeded local Admin) | **25 PASS / 0 FAIL** (`2m21s`) | `CUSTOMER-01..05`, `RESTAURANT-01..05`, `RIDER-01..05`, `ADMIN-01..05`, `JOURNEY-1..5`. |
| **Local Maven Suite** (`mvn clean verify`) | JUnit 5 + Testcontainers (PG 15 + Redis 7) | **90 PASS / 0 FAIL / 0 SKIPPED** | Full integration & concurrency test suite. |

---

## 2. Production Simulator Results (V3 & V2 Baseline)

All stages ran from the Windows client against `https://tomato-live-amit26.eastasia.cloudapp.azure.com` using real HTTP/TLS keep-alive connections (`--remote-only`), `rider_capacity=2`, `ping_interval=5s`, and `speed_multiplier=15x`.

| Release | Stage | Riders | Orders | Sub / Drain Window | Created / Delivered | HTTP Requests | Avg RPS | Avg / P95 / P99 HTTP (ms) | Client Dispatch (avg / p95 / max ms) | 4xx / 429 / 5xx | Dup / Cap Viol | Post-Health |
|---|---|---:|---:|---|---:|---:|---:|---|---|---:|---:|---|
| **V3** | **Smoke** | 5 | 10 | `27.48s` / `51.58s` | `10/10` / `10/10` | 830 | 10.50 | `113.87 / 150.57 / 356.35` | `240.29 / 370.03 / 371.37` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V3** | **Stage F (Official 300)** | 100 | 300 | `120.02s` / `65.12s` | `300/300` / `300/300` | 42,078 | 227.28 | `107.89 / 129.40 / 182.17` | `214.32 / 400.68 / 494.24` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V2** | Stage D | 50 | 100 | `119.26s` / `59.78s` | `100/100` / `100/100` | 22,011 | 122.94 | `127.57 / 174.86 / 312.71` | `241.09 / 441.75 / 603.15` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V2** | Stage E | 100 | 200 | `120.17s` / `70.61s` | `200/200` / `200/200` | 44,448 | 232.98 | `138.90 / 236.56 / 498.68` | `259.57 / 465.67 / 897.11` | `0 / 0 / 0` | `0 / 0` | `200 UP` |

- **V3 Stage F Submission Window Snapshot (`120.02s`, `last_submit_dispatched_seconds=119.6s`, `2.50 orders/sec`)**: `300/300` submitted, `300` created, `300` paid, `300` READY, `298` assigned, `267` picked up, `210` delivered within the 120s window; remaining `90` orders completed during the `65.12s` drain period (`300/300` total delivered, `0` remaining unassigned, `0` pending at timeout).
