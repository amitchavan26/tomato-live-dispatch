# Tomato Live Dispatch — Azure Production Verification (V4)

- **Web Demo UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/ui/` (`GET /` → `302 /ui/`)
- **Swagger UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/docs`
- **Health Check**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/health`
- **Infrastructure**: Azure `Standard_B2ats_v2` (2 vCPUs, 887 MiB RAM, 2 GB swap), Azure PostgreSQL Flexible Server B1ms (PG 15.20, TLS 1.3 `verify-full`), Redis 7 Alpine (`96mb` `noeviction` + AOF), Caddy 2 HTTPS reverse proxy.
- **Active AI Provider**: OpenRouter (`AI_BASE_URL=https://openrouter.ai/api/v1`, `AI_MODEL=openrouter/free`), switched from Gemini because Gemini does not support the Azure East Asia deployment location.

---

## 1. Functional & Regression Verification (V4 Live on Azure)

| Suite | Scope | Results | Notes |
|---|---|---|---|
| **Targeted Production Smoke** (`--mode smoke`) | 15-step end-to-end journey | **15 PASS / 0 FAIL / 0 BLOCKED** (`26s`) | Eval actors, auth, order, signed webhook (`200`), replay (`409`), `ACCEPTED`, `READY`, ping, offer, accept, SSE, `PICKED_UP`, `DELIVERED`, AI support (`200`). |
| **Full Production E2E** (`scripts/production_e2e_test.py`) | M1–M7, G1, SSE, Rate Limiting | **82 PASS / 1 FAIL / 1 BLOCKED** (`5m19s`) | `P0-03` (`/ui/`), `M1`–`M6`, `G1`, `RL-01` (`429`), `M5-02B` (`406`), `M5-04`/`05`/`06` (SSE `delivered`, reconnect, `cancelled`), `M7-02` (`PICKED_UP` ETA `AI_TOOL_CALLS`), `M7-03`, `M7-04` all **PASS**. `M1-08` Admin `BLOCKED` (`ADMIN_SEED_ENABLED=false`). `M7-01` fell back (`GROUNDING_REJECTED` on `openrouter/free`). |
| **Live 4-Role Browser Verification** (Azure `/ui/`) | Customer, Restaurant, Rider, Admin UI + Demo | **Customer/Restaurant/Rider/Demo PASS; Admin positive login BLOCKED** | Register/login/logout verified for Customer, Restaurant, Rider; `/ui/admin.html` login-only guard verified; full `/ui/demo.html` delivery + SSE + `PICKED_UP` AI support passed with 0 console/network errors. |
| **Local Maven Suite** (`mvn clean verify`) | JUnit 5 + Testcontainers (PG 15 + Redis 7) | **91 PASS / 0 FAIL / 0 SKIPPED** (`01:01 min`) | Full integration, concurrency, and AI tool-calling regression test suite (`085c7b9`). |

---

## 2. Production Simulator Results (V4 Regression, V3 Benchmark & V2 Baseline)

All stages ran from the Windows client against `https://tomato-live-amit26.eastasia.cloudapp.azure.com` using real HTTP/TLS keep-alive connections (`--remote-only`), `rider_capacity=2`, `ping_interval=5s`, and `speed_multiplier=15x`.

| Release | Stage | Riders | Orders | Sub / Drain Window | Created / Delivered | HTTP Requests | Avg RPS | Avg / P95 / P99 HTTP (ms) | Client Dispatch (avg / p95 / max ms) | 4xx / 429 / 5xx | Dup / Cap Viol | Post-Health |
|---|---|---:|---:|---|---:|---:|---:|---|---|---:|---:|---|
| **V4** | **Regression (25)** | 10 | 25 | `58.03s` / `60.11s` | `25/25` / `25/25` | 2,750 | 23.28 | `107.30 / 116.44 / 380.21` | `210.43 / 419.18 / 424.33` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V3** | **Smoke** | 5 | 10 | `27.48s` / `51.58s` | `10/10` / `10/10` | 830 | 10.50 | `113.87 / 150.57 / 356.35` | `240.29 / 370.03 / 371.37` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V3** | **Stage F (Official 300)** | 100 | 300 | `120.02s` / `65.12s` | `300/300` / `300/300` | 42,078 | 227.28 | `107.89 / 129.40 / 182.17` | `214.32 / 400.68 / 494.24` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V2** | Stage D | 50 | 100 | `119.26s` / `59.78s` | `100/100` / `100/100` | 22,011 | 122.94 | `127.57 / 174.86 / 312.71` | `241.09 / 441.75 / 603.15` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **V2** | Stage E | 100 | 200 | `120.17s` / `70.61s` | `200/200` / `200/200` | 44,448 | 232.98 | `138.90 / 236.56 / 498.68` | `259.57 / 465.67 / 897.11` | `0 / 0 / 0` | `0 / 0` | `200 UP` |

- **V4 Regression Window (`58.03s`, `last_submit_dispatched_seconds=57.60s`)**: `25/25` submitted, created, paid, READY; `24` assigned, `19` picked up, `12` delivered within the submission window; all `25/25` delivered during the `60.11s` drain period (`0` unassigned, `0` pending at timeout, `0` restarts, `OOMKilled=false`).
- **V3 Stage F Submission Window Snapshot (`120.02s`, `last_submit_dispatched_seconds=119.6s`, `2.50 orders/sec`)**: `300/300` submitted, `300` created, `300` paid, `300` READY, `298` assigned, `267` picked up, `210` delivered within the 120s window; remaining `90` orders completed during the `65.12s` drain period (`300/300` total delivered, `0` remaining unassigned, `0` pending at timeout).
