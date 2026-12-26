# Tomato Live Dispatch — Azure Production Verification

- **Production Base URL**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com`
- **Swagger UI**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/docs`
- **Health Check**: `https://tomato-live-amit26.eastasia.cloudapp.azure.com/health`
- **Infrastructure**: Azure `Standard_B2ats_v2` (2 vCPUs, 887 MiB RAM, 2 GB swap), Azure PostgreSQL Flexible Server B1ms (PG 15.20, TLS 1.3 `verify-full`), Redis 7 Alpine (`96mb` `noeviction` + AOF), Caddy 2 HTTPS reverse proxy.
- **Active AI Provider**: OpenRouter (`AI_BASE_URL=https://openrouter.ai/api/v1`, `AI_MODEL=openrouter/free`), switched from Gemini because Gemini does not support the Azure East Asia deployment location.

---

## 1. Functional & Regression Verification

| Suite | Scope | Results | Notes |
|---|---|---|---|
| **Targeted Production Smoke** (`--mode smoke`) | 15-step end-to-end journey | **15 PASS / 0 FAIL / 0 BLOCKED** (`12s`) | Eval actors, auth, order, signed webhook (`200`), replay (`409`), `ACCEPTED`, `READY`, ping, offer, accept, SSE, `PICKED_UP`, `DELIVERED`, AI support. |
| **Full Production E2E** (`scripts/production_e2e_test.py`) | M1–M7, G1, SSE, Rate Limiting | **81 PASS / 2 FAIL / 1 BLOCKED** (`5m7s`) | `M1`–`M6`, `G1`, `RL-01` (`429`), `M5-02B` (`406`), `M5-04`/`05`/`06` (SSE `delivered`, reconnect, `cancelled`) all **PASS**. `M1-08` Admin `BLOCKED` (`ADMIN_SEED_ENABLED=false`). `M7-01`/`M7-02` executed tools (`get_order_status`, `get_rider_location`) and served grounded `FACTUAL_FALLBACK`; `M7-03` returned `source=AI_TOOL_CALLS` (`tools=['get_order_status']`, `eta=0`). |
| **Local Maven Suite** (`mvn clean verify`) | JUnit 5 + Testcontainers (PG 15 + Redis 7) | **90 PASS / 0 FAIL / 0 SKIPPED** | Includes deterministic webhook interop, SSE `406`/auth matrix, and AI fallback diagnostics. |

---

## 2. Progressive Production Simulator Results (Stages A–F)

All stages ran from the Windows client against `https://tomato-live-amit26.eastasia.cloudapp.azure.com` using real HTTP/TLS keep-alive connections (`--remote-only`), `rider_capacity=2`, `ping_interval=5s`, and `speed_multiplier=15x`.

| Stage | Riders | Orders | Duration (Sub / Drain) | Created / Delivered | HTTP Requests | Avg RPS | Avg / P95 / P99 HTTP (ms) | Client Dispatch (avg / p95 / max ms) | 4xx / 429 / 5xx | Dup Assign / Cap Viol | Post-Health |
|---|---:|---:|---|---:|---:|---:|---|---|---:|---:|---|
| **Stage A** | 5 | 10 | `27.45s` / `37.05s` | `10/10` / `10/10` | 779 | 12.08 | `113.35 / 142.27 / 325.19` | `262.36 / 440.42 / 517.17` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **Stage B** | 10 | 25 | `58.02s` / `48.06s` | `25/25` / `25/25` | 2,530 | 23.85 | `107.90 / 126.61 / 318.36` | `263.84 / 384.51 / 398.98` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **Stage C** | 25 | 50 | `59.22s` / `44.05s` | `50/50` / `50/50` | 6,135 | 59.41 | `108.87 / 127.13 / 330.82` | `230.35 / 407.41 / 464.53` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **Stage D** | 50 | 100 | `119.26s` / `59.78s` | `100/100` / `100/100` | 22,011 | 122.94 | `127.57 / 174.86 / 312.71` | `241.09 / 441.75 / 603.15` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **Stage E** | 100 | 200 | `120.17s` / `70.61s` | `200/200` / `200/200` | 44,448 | 232.98 | `138.90 / 236.56 / 498.68` | `259.57 / 465.67 / 897.11` | `0 / 0 / 0` | `0 / 0` | `200 UP` |
| **Stage F (Competition)** | 100 | 300 | `122.75s` / `51.25s` | `300/300` / `300/300` | 38,418 | 220.79 | `124.71 / 176.34 / 427.34` | `244.07 / 435.59 / 701.29` | `0 / 0 / 0` | `0 / 0` | `200 UP` |

- **Stage F Submission Window Snapshot (`122.75s`)**: `300/300` submitted, `300` created, `300` paid, `300` READY, `297` assigned, `270` picked up, `219` delivered within the submission window; remaining `81` orders completed during the `51.25s` drain period (`300/300` total delivered, `0` remaining unassigned, `0` pending at timeout).
- **Combined Stages A–F Total**: `685/685` orders delivered across `114,321` HTTPS requests with `0` `4xx`/`429`/`5xx` errors, `0` duplicate assignments, and `0` rider capacity violations.
