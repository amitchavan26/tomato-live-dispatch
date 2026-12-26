#!/usr/bin/env python3
"""
Tomato Live G2 Competition Simulator & Load Test Driver.

Uses real HTTP APIs (POST /api/eval/actors, /api/orders, /api/payments/webhook,
/api/orders/{id}/status, /api/riders/{id}/location, /api/riders/{id}/offers,
/api/riders/{id}/offers/{offerId}/accept) with keep-alive connection pooling,
moving riders, bounded worker pools, and read-only PostgreSQL/Redis consistency audits.
"""

from __future__ import annotations

import argparse
import faulthandler
import hashlib
import hmac
import http.client
import json
import math
import os
import random
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


def load_env_value(repo_root: Path, key: str, default: str = "") -> str:
    val = os.environ.get(key)
    if val:
        return val
    env_file = repo_root / ".env"
    if env_file.exists():
        for line in env_file.read_text(encoding="utf-8").splitlines():
            if line.startswith(f"{key}="):
                return line.split("=", 1)[1].strip()
    return default


def percentile(sorted_values: list[float], pct: float) -> float:
    if not sorted_values:
        return 0.0
    if len(sorted_values) == 1:
        return round(sorted_values[0], 2)
    idx = (pct / 100.0) * (len(sorted_values) - 1)
    lo = int(math.floor(idx))
    hi = int(math.ceil(idx))
    if lo == hi:
        return round(sorted_values[lo], 2)
    frac = idx - lo
    return round(sorted_values[lo] + frac * (sorted_values[hi] - sorted_values[lo]), 2)


def haversine_km(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    r = 6371.0
    dlat = math.radians(lat2 - lat1)
    dlng = math.radians(lng2 - lng1)
    a = math.sin(dlat / 2.0) ** 2 + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlng / 2.0) ** 2
    return r * 2.0 * math.atan2(math.sqrt(a), math.sqrt(1.0 - a))


def move_towards(lat: float, lng: float, target_lat: float, target_lng: float, step_km: float) -> tuple[float, float, bool]:
    dist = haversine_km(lat, lng, target_lat, target_lng)
    if dist <= step_km or dist < 0.02:
        return target_lat, target_lng, True
    frac = step_km / dist
    return lat + (target_lat - lat) * frac, lng + (target_lng - lng) * frac, False


class HttpPool:
    """Thread-local HTTP keep-alive client with latency and status accounting."""

    def __init__(self, base_url: str, timeout: float = 20.0):
        parsed = urllib.parse.urlsplit(base_url.rstrip("/"))
        self.scheme = parsed.scheme or "http"
        self.host = parsed.hostname or "localhost"
        self.port = parsed.port or (443 if self.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        self.timeout = timeout
        self._tls = threading.local()
        self._metrics_lock = threading.Lock()
        self.total_requests = 0
        self.status_2xx = 0
        self.status_4xx = 0
        self.status_5xx = 0
        self.transport_errors = 0
        self.latencies_ms: list[float] = []

    def _conn(self) -> http.client.HTTPConnection:
        conn = getattr(self._tls, "conn", None)
        if conn is None:
            if self.scheme == "https":
                conn = http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout)
            else:
                conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
            self._tls.conn = conn
        return conn

    def _reset_conn(self) -> None:
        conn = getattr(self._tls, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
            self._tls.conn = None

    def request(
        self,
        method: str,
        path: str,
        body: Any = None,
        token: str | None = None,
        headers: dict[str, str] | None = None,
        raw_bytes: bytes | None = None,
        retry_on_reset: bool = True,
    ) -> tuple[int, Any, float]:
        full_path = self.base_path + path
        req_headers: dict[str, str] = {"Connection": "keep-alive"}
        if token:
            req_headers["Authorization"] = f"Bearer {token}"
        if headers:
            req_headers.update(headers)
        data = raw_bytes
        if data is not None:
            req_headers.setdefault("Content-Type", "application/json")
        elif body is not None:
            data = json.dumps(body, separators=(",", ":")).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")

        t0 = time.monotonic()
        last_exc: Exception | None = None
        for attempt in range(2 if retry_on_reset else 1):
            try:
                conn = self._conn()
                conn.request(method, full_path, body=data, headers=req_headers)
                resp = conn.getresponse()
                raw = resp.read().decode("utf-8", errors="replace")
                ms = (time.monotonic() - t0) * 1000.0
                status = resp.status
                with self._metrics_lock:
                    self.total_requests += 1
                    self.latencies_ms.append(ms)
                    if 200 <= status < 300:
                        self.status_2xx += 1
                    elif 400 <= status < 500:
                        self.status_4xx += 1
                    elif status >= 500:
                        self.status_5xx += 1
                try:
                    parsed = json.loads(raw) if raw else {}
                except Exception:
                    parsed = {"raw": raw}
                return status, parsed, ms
            except (http.client.HTTPException, OSError) as exc:
                last_exc = exc
                self._reset_conn()
                if attempt == 0 and retry_on_reset:
                    continue
        ms = (time.monotonic() - t0) * 1000.0
        with self._metrics_lock:
            self.total_requests += 1
            self.transport_errors += 1
            self.latencies_ms.append(ms)
        return 0, {"error": str(last_exc)}, ms


@dataclass
class SimOrder:
    index: int
    customer_id: str
    customer_token: str
    restaurant_id: str
    restaurant_token: str
    rest_lat: float
    rest_lng: float
    delivery_lat: float
    delivery_lng: float
    order_id: str | None = None
    created: bool = False
    paid: bool = False
    accepted_by_rest: bool = False
    ready: bool = False
    ready_at_mono: float | None = None
    offer_discovered_mono: float | None = None
    assigned_rider_id: str | None = None
    picked_up: bool = False
    delivered: bool = False
    delivered_at_mono: float | None = None
    failed_stage: str | None = None


@dataclass
class RiderJob:
    order_id: str
    rest_lat: float
    rest_lng: float
    cust_lat: float
    cust_lng: float
    phase: str = "TO_PICKUP"  # TO_PICKUP | TO_DELIVERY


@dataclass
class SimRider:
    rider_id: str
    token: str
    capacity: int
    lat: float
    lng: float
    next_ping_mono: float
    next_poll_mono: float
    last_move_mono: float
    lock: threading.Lock = field(default_factory=threading.Lock)
    active_jobs: dict[str, RiderJob] = field(default_factory=dict)


def run_cmd(args: list[str]) -> tuple[int, str]:
    proc = subprocess.run(args, capture_output=True, text=True, timeout=30)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def sign_webhook(secret: str, order_id: str, amount: float) -> tuple[bytes, str]:
    payload = {
        "id": f"evt_sim_{uuid.uuid4().hex[:16]}",
        "type": "payment.succeeded",
        "data": {"order_id": order_id, "amount": round(amount, 2)},
    }
    raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    ts = int(time.time())
    sig = hmac.new(secret.encode("utf-8"), f"{ts}.".encode("utf-8") + raw, hashlib.sha256).hexdigest()
    return raw, f"t={ts},v1={sig}"


def choose_isolated_center(orders: int, riders: int, seed: int) -> tuple[float, float]:
    # Choose deterministic cluster centers separated by >=16 km inside India so test runs do not collide.
    slot = (orders * 7 + riders * 3 + seed) % 16
    row = slot // 4
    col = slot % 4
    return round(20.80 + row * 0.18, 4), round(78.60 + col * 0.18, 4)


def main() -> int:
    parser = argparse.ArgumentParser(description="Tomato Live G2 Moving-Rider & Order Throughput Simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=200)
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--duration", type=float, default=120.0)
    parser.add_argument("--rider-capacity", type=int, default=2)
    parser.add_argument("--ping-interval", type=float, default=5.0)
    parser.add_argument("--poll-interval", type=float, default=0.4)
    parser.add_argument("--seed", type=int, default=20261225)
    parser.add_argument("--drain-timeout", type=float, default=120.0)
    parser.add_argument("--speed-multiplier", type=float, default=15.0, help="Simulated travel speed multiplier over 20 km/h base")
    parser.add_argument("--near-lat", type=float, default=None)
    parser.add_argument("--near-lng", type=float, default=None)
    parser.add_argument("--report-dir", default="reports")
    parser.add_argument("--webhook-secret", default="")
    parser.add_argument("--remote-only", action="store_true", help="Black-box HTTP mode (skip local docker compose psql/redis audit)")
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parent.parent
    webhook_secret = args.webhook_secret or load_env_value(repo_root, "PAYMENT_WEBHOOK_SECRET", "change-me-dev-only")
    remote_only = args.remote_only or ("localhost" not in args.base_url and "127.0.0.1" not in args.base_url)
    rng = random.Random(args.seed)

    near_lat, near_lng = (
        (args.near_lat, args.near_lng)
        if args.near_lat is not None and args.near_lng is not None
        else choose_isolated_center(args.orders, args.riders, args.seed)
    )

    pool = HttpPool(args.base_url, timeout=20.0)

    # 1. Verify health
    st_h, body_h, _ = pool.request("GET", "/health")
    if st_h != 200:
        print(f"ERROR: /health returned {st_h}: {body_h}", file=sys.stderr)
        return 2

    # 2. Provision evaluation actors
    t_seed = time.monotonic()
    st_ev, actors, _ = pool.request(
        "POST",
        "/api/eval/actors",
        {
            "riders": args.riders,
            "restaurants": args.restaurants,
            "customers": args.customers,
            "near": {"lat": near_lat, "lng": near_lng},
            "rider_capacity": args.rider_capacity,
        },
    )
    if st_ev != 200:
        print(f"ERROR: POST /api/eval/actors failed ({st_ev}): {actors}", file=sys.stderr)
        return 2

    raw_riders = actors.get("riders", [])
    raw_restaurants = actors.get("restaurants", [])
    raw_customers = actors.get("customers", [])
    assert len(raw_riders) == args.riders, f"Expected {args.riders} riders, got {len(raw_riders)}"
    assert len(raw_restaurants) == args.restaurants, f"Expected {args.restaurants} restaurants, got {len(raw_restaurants)}"
    assert len(raw_customers) == args.customers, f"Expected {args.customers} customers, got {len(raw_customers)}"
    assert all(r.get("capacity") == args.rider_capacity for r in raw_riders), "Rider capacity mismatch"

    # Validate tokens authenticate via GET /api/auth/me
    all_tokens = [r["token"] for r in raw_riders] + [r["token"] for r in raw_restaurants] + [c["token"] for c in raw_customers]
    with ThreadPoolExecutor(max_workers=32) as auth_pool:
        auth_results = list(auth_pool.map(lambda tok: pool.request("GET", "/api/auth/me", token=tok)[0], all_tokens))
    assert all(st == 200 for st in auth_results), f"Token auth failures detected: {set(auth_results)}"

    # Read exact restaurant coordinates (or use cluster center in remote-only black-box mode)
    rest_coords: dict[str, tuple[float, float]] = {}
    if remote_only:
        for r in raw_restaurants:
            rest_coords[r["id"]] = (float(r.get("lat", near_lat)), float(r.get("lng", near_lng)))
    else:
        rest_ids_sql = ",".join(f"'{r['id']}'" for r in raw_restaurants)
        rc_rc, rest_coords_out = run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"SELECT id || ',' || latitude || ',' || longitude FROM tomato.restaurants WHERE id IN ({rest_ids_sql})",
        ])
        assert rc_rc == 0, f"Failed reading restaurant coordinates: {rest_coords_out}"
        for line in rest_coords_out.splitlines():
            parts = line.strip().split(",")
            if len(parts) == 3:
                rest_coords[parts[0]] = (float(parts[1]), float(parts[2]))
    assert len(rest_coords) == len(raw_restaurants), "Missing restaurant coordinates"
    for lat_v, lng_v in rest_coords.values():
        assert -90.0 <= lat_v <= 90.0 and -180.0 <= lng_v <= 180.0

    # Reset HTTP pool counters after actor setup/auth validation so load metrics reflect simulation traffic
    pool.total_requests = 0
    pool.status_2xx = 0
    pool.status_4xx = 0
    pool.status_5xx = 0
    pool.transport_errors = 0
    pool.latencies_ms.clear()

    # 3. Initialize moving riders within ~1.4 km of cluster center
    now_mono = time.monotonic()
    riders: list[SimRider] = []
    for idx, r in enumerate(raw_riders):
        rlat = near_lat + rng.uniform(-0.012, 0.012)
        rlng = near_lng + rng.uniform(-0.012, 0.012)
        stagger_ping = rng.uniform(0.0, min(1.0, args.ping_interval))
        stagger_poll = rng.uniform(0.0, args.poll_interval)
        riders.append(SimRider(
            rider_id=r["id"],
            token=r["token"],
            capacity=r["capacity"],
            lat=rlat,
            lng=rlng,
            next_ping_mono=now_mono + stagger_ping,
            next_poll_mono=now_mono + stagger_poll,
            last_move_mono=now_mono,
        ))
    rider_by_id = {r.rider_id: r for r in riders}

    # Initial synchronous location seed so riders are online before order submissions begin
    with ThreadPoolExecutor(max_workers=32) as init_pool:
        init_pings = list(init_pool.map(
            lambda r: pool.request("POST", f"/api/riders/{r.rider_id}/location", {"lat": round(r.lat, 6), "lng": round(r.lng, 6)}, token=r.token)[0],
            riders,
        ))
    assert all(st == 200 for st in init_pings), f"Initial location pings failed: {set(init_pings)}"

    # Shared simulation state
    orders_list: list[SimOrder] = []
    orders_by_id: dict[str, SimOrder] = {}
    orders_lock = threading.Lock()
    stats_lock = threading.Lock()

    metrics: dict[str, Any] = {
        "total_location_pings": len(riders),
        "failed_location_pings": 0,
        "accept_latencies_ms": [],
        "poll_discovery_latencies_ms": [],
        "transient_capacity_violations": 0,
        "transient_double_assignments": 0,
        "offer_conflicts_409": 0,
    }

    stop_event = threading.Event()
    sim_km_per_sec = (20.0 * args.speed_multiplier) / 3600.0
    run_tag = uuid.uuid4().hex[:8]

    def process_rider_ping(rider: SimRider) -> None:
        with rider.lock:
            now_m = time.monotonic()
            dt = max(0.0, now_m - rider.last_move_mono)
            rider.last_move_mono = now_m
            if rider.active_jobs:
                # Travel toward oldest active job target (pickup first, else delivery)
                first_job = next(iter(rider.active_jobs.values()))
                t_lat, t_lng = (
                    (first_job.rest_lat, first_job.rest_lng)
                    if first_job.phase == "TO_PICKUP"
                    else (first_job.cust_lat, first_job.cust_lng)
                )
                new_lat, new_lng, _ = move_towards(rider.lat, rider.lng, t_lat, t_lng, sim_km_per_sec * dt)
                rider.lat, rider.lng = new_lat, new_lng
            else:
                # Slight idle drift near cluster center
                rider.lat = max(-85.0, min(85.0, rider.lat + rng.uniform(-0.0003, 0.0003)))
                rider.lng = max(-180.0, min(180.0, rider.lng + rng.uniform(-0.0003, 0.0003)))
            lat_send, lng_send = round(rider.lat, 6), round(rider.lng, 6)

        st, _, _ = pool.request(
            "POST", f"/api/riders/{rider.rider_id}/location", {"lat": lat_send, "lng": lng_send}, token=rider.token
        )
        with stats_lock:
            metrics["total_location_pings"] += 1
            if st != 200:
                metrics["failed_location_pings"] += 1

    def process_rider_work(rider: SimRider) -> None:
        # 1. Advance active jobs (PICKED_UP -> DELIVERED)
        to_pickup: list[str] = []
        to_deliver: list[str] = []
        with rider.lock:
            now_m = time.monotonic()
            dt = max(0.0, now_m - rider.last_move_mono)
            rider.last_move_mono = now_m
            if rider.active_jobs:
                step = sim_km_per_sec * dt
                for job in list(rider.active_jobs.values()):
                    if job.phase == "TO_PICKUP":
                        nlat, nlng, reached = move_towards(rider.lat, rider.lng, job.rest_lat, job.rest_lng, step)
                        rider.lat, rider.lng = nlat, nlng
                        step = 0.0  # advance once per tick
                        if reached or haversine_km(rider.lat, rider.lng, job.rest_lat, job.rest_lng) <= 0.15:
                            to_pickup.append(job.order_id)
                    elif job.phase == "TO_DELIVERY":
                        nlat, nlng, reached = move_towards(rider.lat, rider.lng, job.cust_lat, job.cust_lng, step)
                        rider.lat, rider.lng = nlat, nlng
                        step = 0.0
                        if reached or haversine_km(rider.lat, rider.lng, job.cust_lat, job.cust_lng) <= 0.15:
                            to_deliver.append(job.order_id)
            can_accept = len(rider.active_jobs) < rider.capacity

        for oid in to_pickup:
            st_p, _, _ = pool.request("POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=rider.token)
            if st_p == 200:
                with rider.lock:
                    if oid in rider.active_jobs:
                        rider.active_jobs[oid].phase = "TO_DELIVERY"
                with orders_lock:
                    if oid in orders_by_id:
                        orders_by_id[oid].picked_up = True

        for oid in to_deliver:
            st_d, _, _ = pool.request("POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, token=rider.token)
            if st_d == 200:
                with rider.lock:
                    rider.active_jobs.pop(oid, None)
                with orders_lock:
                    if oid in orders_by_id:
                        orders_by_id[oid].delivered = True
                        orders_by_id[oid].delivered_at_mono = time.monotonic()

        # 2. Poll offers if capacity allows
        with rider.lock:
            can_accept = len(rider.active_jobs) < rider.capacity
        if not can_accept:
            return

        st_o, body_o, _ = pool.request("GET", f"/api/riders/{rider.rider_id}/offers", token=rider.token)
        if st_o != 200:
            return
        offers = body_o.get("offers") or []
        for off in offers:
            with rider.lock:
                if len(rider.active_jobs) >= rider.capacity:
                    break
            oid = off.get("order_id")
            offer_id = off.get("offer_id")
            if not oid or not offer_id:
                continue

            now_disc = time.monotonic()
            with orders_lock:
                sim_ord = orders_by_id.get(oid)
                if sim_ord and sim_ord.offer_discovered_mono is None:
                    sim_ord.offer_discovered_mono = now_disc
                    if sim_ord.ready_at_mono is not None:
                        with stats_lock:
                            metrics["poll_discovery_latencies_ms"].append((now_disc - sim_ord.ready_at_mono) * 1000.0)

            st_a, _, acc_ms = pool.request(
                "POST", f"/api/riders/{rider.rider_id}/offers/{offer_id}/accept", {}, token=rider.token, retry_on_reset=False
            )
            with stats_lock:
                metrics["accept_latencies_ms"].append(acc_ms)
            if st_a == 200:
                with orders_lock:
                    so = orders_by_id.get(oid)
                    if so:
                        if so.assigned_rider_id is not None and so.assigned_rider_id != rider.rider_id:
                            with stats_lock:
                                metrics["transient_double_assignments"] += 1
                        so.assigned_rider_id = rider.rider_id
                with rider.lock:
                    if so is not None:
                        rider.active_jobs[oid] = RiderJob(
                            order_id=oid,
                            rest_lat=so.rest_lat,
                            rest_lng=so.rest_lng,
                            cust_lat=so.delivery_lat,
                            cust_lng=so.delivery_lng,
                        )
                    if len(rider.active_jobs) > rider.capacity:
                        with stats_lock:
                            metrics["transient_capacity_violations"] += 1
            elif st_a == 409:
                with stats_lock:
                    metrics["offer_conflicts_409"] += 1

    # Background rider scheduler loop using bounded worker pool
    rider_pool = ThreadPoolExecutor(max_workers=48)
    in_flight_pings: set[str] = set()
    in_flight_polls: set[str] = set()
    inflight_lock = threading.Lock()

    def rider_scheduler_loop() -> None:
        try:
            while not stop_event.is_set():
                now_m = time.monotonic()
                for r in riders:
                    if now_m >= r.next_ping_mono:
                        fut_ping = None
                        with inflight_lock:
                            if r.rider_id not in in_flight_pings:
                                in_flight_pings.add(r.rider_id)
                                r.next_ping_mono = now_m + args.ping_interval
                                fut_ping = rider_pool.submit(process_rider_ping, r)
                        if fut_ping is not None:
                            fut_ping.add_done_callback(lambda _f, rid=r.rider_id: _clear(in_flight_pings, rid, _f))
                    if now_m >= r.next_poll_mono:
                        fut_poll = None
                        with inflight_lock:
                            if r.rider_id not in in_flight_polls:
                                in_flight_polls.add(r.rider_id)
                                r.next_poll_mono = now_m + args.poll_interval
                                fut_poll = rider_pool.submit(process_rider_work, r)
                        if fut_poll is not None:
                            fut_poll.add_done_callback(lambda _f, rid=r.rider_id: _clear(in_flight_polls, rid, _f))
                time.sleep(0.05)
        except Exception as exc:
            print(f"SCHEDULER ERROR: {exc}", file=sys.stderr, flush=True)

    def _clear(target_set: set[str], rid: str, fut: Any = None) -> None:
        with inflight_lock:
            target_set.discard(rid)
        if fut is not None and not fut.cancelled():
            exc = fut.exception()
            if exc is not None:
                print(f"RIDER WORKER ERROR ({rid}): {exc}", file=sys.stderr, flush=True)

    # Periodic transient DB capacity monitor
    rider_ids_sql = ",".join(f"'{r.rider_id}'" for r in riders)

    def transient_db_monitor() -> None:
        while not stop_event.is_set():
            stop_event.wait(2.5)
            if stop_event.is_set():
                break
            rc_t, out_t = run_cmd([
                "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
                f"SELECT COUNT(*) FROM tomato.riders WHERE id IN ({rider_ids_sql}) AND (active_orders < 0 OR active_orders > capacity)",
            ])
            if rc_t == 0 and out_t.strip().isdigit() and int(out_t.strip()) > 0:
                with stats_lock:
                    metrics["transient_capacity_violations"] += int(out_t.strip())

    sched_thread = threading.Thread(target=rider_scheduler_loop, daemon=True)
    sched_thread.start()
    mon_thread = None
    if not remote_only:
        mon_thread = threading.Thread(target=transient_db_monitor, daemon=True)
        mon_thread.start()

    # 4. Monotonic order submission across configured duration
    def submit_order(idx: int) -> SimOrder:
        cust = raw_customers[idx % len(raw_customers)]
        rest = raw_restaurants[idx % len(raw_restaurants)]
        rlat, rlng = rest_coords[rest["id"]]
        dlat = round(max(-89.9, min(89.9, rlat + rng.uniform(-0.015, 0.015))), 6)
        dlng = round(max(-179.9, min(179.9, rlng + rng.uniform(-0.015, 0.015))), 6)
        amount = round(rng.uniform(150.0, 550.0), 2)
        so = SimOrder(
            index=idx,
            customer_id=cust["id"],
            customer_token=cust["token"],
            restaurant_id=rest["id"],
            restaurant_token=rest["token"],
            rest_lat=rlat,
            rest_lng=rlng,
            delivery_lat=dlat,
            delivery_lng=dlng,
        )
        st_c, body_c, _ = pool.request(
            "POST",
            "/api/orders",
            {"restaurant_id": rest["id"], "total": amount, "delivery_lat": dlat, "delivery_lng": dlng},
            token=cust["token"],
            headers={"Idempotency-Key": f"sim-{run_tag}-{idx}"},
            retry_on_reset=False,
        )
        if st_c != 201 or body_c.get("status") != "PLACED":
            so.failed_stage = f"CREATE:{st_c}"
            with orders_lock:
                orders_list.append(so)
            return so

        so.order_id = body_c["id"]
        so.created = True
        with orders_lock:
            orders_list.append(so)
            orders_by_id[so.order_id] = so

        raw_wh, sig_wh = sign_webhook(webhook_secret, so.order_id, amount)
        st_w, _, _ = pool.request("POST", "/api/payments/webhook", raw_bytes=raw_wh, headers={"X-Signature": sig_wh}, retry_on_reset=False)
        if st_w != 200:
            so.failed_stage = f"WEBHOOK:{st_w}"
            return so
        so.paid = True

        st_a, _, _ = pool.request("POST", f"/api/orders/{so.order_id}/status", {"status": "ACCEPTED"}, token=rest["token"], retry_on_reset=False)
        if st_a != 200:
            so.failed_stage = f"ACCEPTED:{st_a}"
            return so
        so.accepted_by_rest = True

        st_r, _, _ = pool.request("POST", f"/api/orders/{so.order_id}/status", {"status": "READY"}, token=rest["token"], retry_on_reset=False)
        if st_r != 200:
            so.failed_stage = f"READY:{st_r}"
            return so
        so.ready = True
        so.ready_at_mono = time.monotonic()
        return so

    sim_start = time.monotonic()
    order_executor = ThreadPoolExecutor(max_workers=32)
    order_futures = []
    interval = args.duration / max(1, args.orders)
    for i in range(args.orders):
        target_t = sim_start + i * interval
        delay = target_t - time.monotonic()
        if delay > 0:
            time.sleep(delay)
        order_futures.append(order_executor.submit(submit_order, i))
    last_submit_dispatched_s = round(time.monotonic() - sim_start, 2)

    for fut in as_completed(order_futures):
        fut.result()
    order_executor.shutdown(wait=True)
    submission_window_end = time.monotonic()
    actual_submission_s = round(submission_window_end - sim_start, 2)

    # Snapshot end-of-submission-window progress separately from drain phase
    with orders_lock:
        window_snapshot = {
            "submitted_during_window": len(orders_list),
            "created": sum(1 for o in orders_list if o.created),
            "paid": sum(1 for o in orders_list if o.paid),
            "ready": sum(1 for o in orders_list if o.ready),
            "assigned": sum(1 for o in orders_list if o.assigned_rider_id is not None),
            "picked_up": sum(1 for o in orders_list if o.picked_up),
            "delivered": sum(1 for o in orders_list if o.delivered),
        }

    # 5. Drain phase until all READY orders are delivered or drain-timeout expires
    drain_start = time.monotonic()
    drain_deadline = drain_start + args.drain_timeout
    while time.monotonic() < drain_deadline:
        with orders_lock:
            pending_delivery = sum(1 for o in orders_list if o.ready and not o.delivered)
        if pending_delivery == 0:
            break
        time.sleep(0.5)
    drain_elapsed_s = round(time.monotonic() - drain_start, 2)
    total_elapsed_s = round(time.monotonic() - sim_start, 2)

    stop_event.set()
    sched_thread.join(timeout=3.0)
    if mon_thread is not None:
        mon_thread.join(timeout=3.0)
    rider_pool.shutdown(wait=True)

    # 6. Authoritative read-only PostgreSQL + Redis metrics & consistency audit
    order_ids = [o.order_id for o in orders_list if o.order_id]
    order_ids_sql = ",".join(f"'{oid}'" for oid in order_ids) if order_ids else "'00000000-0000-0000-0000-000000000000'"

    if remote_only:
        # Black-box remote API verification (no local docker compose / DB / Redis access)
        db_delivered = 0
        db_assigned = 0
        db_unassigned_ready = 0
        db_pending_at_timeout = 0
        unpaid_assigned = 0
        for o in orders_list:
            if not o.order_id:
                continue
            st_g, ob, _ = pool.request("GET", f"/api/orders/{o.order_id}", token=o.customer_token)
            if st_g == 200 and isinstance(ob, dict):
                st_val = ob.get("status")
                if st_val == "DELIVERED":
                    db_delivered += 1
                if ob.get("rider_id"):
                    db_assigned += 1
                    if ob.get("payment_status") != "SUCCEEDED":
                        unpaid_assigned += 1
                elif st_val == "READY":
                    db_unassigned_ready += 1
                if st_val not in ("DELIVERED", "CANCELLED"):
                    db_pending_at_timeout += 1
        orders_receiving_offers = len(metrics["poll_discovery_latencies_ms"])
        expired_offers = None
        dup_accepted = 0
        dup_pending = 0
        cap_violations_final = 0
        active_mismatch = 0
        bad_history = 0
        dup_idem = 0
        dup_pay = 0
        pending_redis_msgs = None
        redis_lag = None
        unexpected_exceptions = None
        server_dispatch_latencies = sorted(metrics["poll_discovery_latencies_ms"])
    else:
        # Server-side READY-to-first-offer latency
        rc_lat, lat_out = run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"""
            SELECT ROUND((EXTRACT(EPOCH FROM (MIN(d.created_at) - h.created_at)) * 1000.0)::numeric, 2)
            FROM tomato.order_status_history h
            JOIN tomato.dispatch_offers d ON d.order_id = h.order_id
            WHERE h.order_id IN ({order_ids_sql})
              AND h.to_status = 'READY'
            GROUP BY h.order_id, h.created_at
            """,
        ])
        server_dispatch_latencies = sorted(float(x.strip()) for x in lat_out.splitlines() if x.strip() and rc_lat == 0)
        # Clamp any sub-millisecond clock rounding to 0.0
        server_dispatch_latencies = [max(0.0, v) for v in server_dispatch_latencies]

        # DB order/offer counts & invariant checks
        def scalar_sql(sql: str) -> int:
            rc, out = run_cmd(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc", sql])
            return int(out.strip()) if rc == 0 and out.strip().lstrip("-").isdigit() else -1

        orders_receiving_offers = scalar_sql(
            f"SELECT COUNT(DISTINCT order_id) FROM tomato.dispatch_offers WHERE order_id IN ({order_ids_sql})"
        )
        expired_offers = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.dispatch_offers WHERE order_id IN ({order_ids_sql}) AND status = 'EXPIRED'"
        )
        db_delivered = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.orders WHERE id IN ({order_ids_sql}) AND status = 'DELIVERED'"
        )
        db_assigned = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.orders WHERE id IN ({order_ids_sql}) AND rider_id IS NOT NULL"
        )
        db_unassigned_ready = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.orders WHERE id IN ({order_ids_sql}) AND status = 'READY' AND rider_id IS NULL"
        )
        db_pending_at_timeout = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.orders WHERE id IN ({order_ids_sql}) AND status NOT IN ('DELIVERED', 'CANCELLED')"
        )
        dup_accepted = scalar_sql(
            f"SELECT COUNT(*) FROM (SELECT order_id FROM tomato.dispatch_offers WHERE order_id IN ({order_ids_sql}) AND status = 'ACCEPTED' GROUP BY order_id HAVING COUNT(*) > 1) t"
        )
        dup_pending = scalar_sql(
            f"SELECT COUNT(*) FROM (SELECT order_id FROM tomato.dispatch_offers WHERE order_id IN ({order_ids_sql}) AND status = 'PENDING' GROUP BY order_id HAVING COUNT(*) > 1) t"
        )
        cap_violations_final = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.riders WHERE id IN ({rider_ids_sql}) AND (active_orders < 0 OR active_orders > capacity)"
        )
        active_mismatch = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.riders r WHERE r.id IN ({rider_ids_sql}) AND r.active_orders <> (SELECT COUNT(*) FROM tomato.orders o WHERE o.rider_id = r.id AND o.status IN ('READY','PICKED_UP'))"
        )
        bad_history = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.orders o WHERE o.id IN ({order_ids_sql}) AND o.status = 'DELIVERED' AND (SELECT COUNT(*) FROM tomato.order_status_history h WHERE h.order_id = o.id) < 5"
        )
        unpaid_assigned = scalar_sql(
            f"SELECT COUNT(*) FROM tomato.orders WHERE id IN ({order_ids_sql}) AND payment_status <> 'SUCCEEDED' AND rider_id IS NOT NULL"
        )
        dup_idem = scalar_sql(
            f"SELECT COUNT(*) FROM (SELECT customer_id, idempotency_key FROM tomato.orders WHERE id IN ({order_ids_sql}) GROUP BY customer_id, idempotency_key HAVING COUNT(*) > 1) t"
        )
        dup_pay = scalar_sql(
            "SELECT COUNT(*) FROM (SELECT event_id FROM tomato.payment_events GROUP BY event_id HAVING COUNT(*) > 1) t"
        )

        rc_xinfo, xinfo_out = run_cmd([
            "docker", "compose", "exec", "-T", "redis", "redis-cli", "XINFO", "GROUPS", "tomato:dispatch:jobs"
        ])
        pending_redis_msgs = -1
        redis_lag = -1
        if rc_xinfo == 0:
            toks = xinfo_out.splitlines()
            for k_idx, line in enumerate(toks):
                if line.strip() == "pending" and k_idx + 1 < len(toks):
                    pending_redis_msgs = int(toks[k_idx + 1].strip())
                if line.strip() == "lag" and k_idx + 1 < len(toks) and toks[k_idx + 1].strip().isdigit():
                    redis_lag = int(toks[k_idx + 1].strip())

        # Check unexpected application exceptions in recent container logs
        _, app_logs = run_cmd(["docker", "compose", "logs", "--tail=300", "app"])
        unexpected_exceptions = sum(
            1 for line in app_logs.splitlines()
            if " ERROR " in line or "Exception:" in line
        )

        # Remove ONLY this isolated run's synthetic riders from Redis GEO/last_seen so they don't pollute later scenarios
        if riders:
            chunk = [r.rider_id for r in riders]
            run_cmd(["docker", "compose", "exec", "-T", "redis", "redis-cli", "ZREM", "riders:locations", *chunk])
            run_cmd(["docker", "compose", "exec", "-T", "redis", "redis-cli", "ZREM", "riders:last_seen", *chunk])

    http_lats_sorted = sorted(pool.latencies_ms)
    accept_lats_sorted = sorted(metrics["accept_latencies_ms"])
    poll_lats_sorted = sorted(metrics["poll_discovery_latencies_ms"])

    report = {
        "generated_at_utc": datetime.now(timezone.utc).isoformat(),
        "config": {
            "base_url": args.base_url,
            "riders": args.riders,
            "restaurants": args.restaurants,
            "customers": args.customers,
            "requested_orders": args.orders,
            "duration_seconds": args.duration,
            "rider_capacity": args.rider_capacity,
            "ping_interval_seconds": args.ping_interval,
            "poll_interval_seconds": args.poll_interval,
            "speed_multiplier": args.speed_multiplier,
            "drain_timeout_seconds": args.drain_timeout,
            "seed": args.seed,
            "cluster_center": {"lat": near_lat, "lng": near_lng},
        },
        "timing": {
            "actor_setup_seconds": round(t_seed and (now_mono - t_seed), 2),
            "last_submit_dispatched_seconds": last_submit_dispatched_s,
            "submission_window_seconds": actual_submission_s,
            "achieved_submission_rate_ops": round(args.orders / max(0.01, actual_submission_s), 2),
            "drain_seconds": drain_elapsed_s,
            "total_simulation_seconds": total_elapsed_s,
        },
        "submission_window_snapshot": window_snapshot,
        "orders": {
            "requested": args.orders,
            "created": sum(1 for o in orders_list if o.created),
            "paid": sum(1 for o in orders_list if o.paid),
            "ready": sum(1 for o in orders_list if o.ready),
            "receiving_offers": orders_receiving_offers,
            "assigned": db_assigned,
            "picked_up": sum(1 for o in orders_list if o.picked_up),
            "delivered": db_delivered,
            "remaining_unassigned": db_unassigned_ready,
            "pending_at_timeout": db_pending_at_timeout,
        },
        "locations_and_offers": {
            "total_location_pings": metrics["total_location_pings"],
            "failed_location_pings": metrics["failed_location_pings"],
            "expired_offers": expired_offers,
            "offer_conflicts_409": metrics["offer_conflicts_409"],
        },
        "dispatch_latency_ms_server_ready_to_first_offer": {
            "count": len(server_dispatch_latencies),
            "avg": round(sum(server_dispatch_latencies) / len(server_dispatch_latencies), 2) if server_dispatch_latencies else 0.0,
            "p50": percentile(server_dispatch_latencies, 50),
            "p95": percentile(server_dispatch_latencies, 95),
            "p99": percentile(server_dispatch_latencies, 99),
            "max": round(max(server_dispatch_latencies), 2) if server_dispatch_latencies else 0.0,
        },
        "poll_discovery_latency_ms": {
            "avg": round(sum(poll_lats_sorted) / len(poll_lats_sorted), 2) if poll_lats_sorted else 0.0,
            "p95": percentile(poll_lats_sorted, 95),
        },
        "offer_accept_latency_ms": {
            "avg": round(sum(accept_lats_sorted) / len(accept_lats_sorted), 2) if accept_lats_sorted else 0.0,
            "p95": percentile(accept_lats_sorted, 95),
            "max": round(max(accept_lats_sorted), 2) if accept_lats_sorted else 0.0,
        },
        "http": {
            "total_requests": pool.total_requests,
            "requests_per_second": round(pool.total_requests / max(0.01, total_elapsed_s), 2),
            "status_2xx": pool.status_2xx,
            "status_4xx": pool.status_4xx,
            "status_5xx": pool.status_5xx,
            "transport_errors": pool.transport_errors,
            "avg_latency_ms": round(sum(http_lats_sorted) / len(http_lats_sorted), 2) if http_lats_sorted else 0.0,
            "p95_latency_ms": percentile(http_lats_sorted, 95),
            "p99_latency_ms": percentile(http_lats_sorted, 99),
        },
        "consistency_and_invariants": {
            "duplicate_accepted_offers": dup_accepted,
            "duplicate_pending_offers": dup_pending,
            "transient_double_assignments": metrics["transient_double_assignments"],
            "transient_capacity_violations": metrics["transient_capacity_violations"],
            "final_capacity_violations": cap_violations_final,
            "active_orders_mismatch": active_mismatch,
            "invalid_delivered_histories": bad_history,
            "unpaid_assigned_orders": unpaid_assigned,
            "duplicate_customer_idempotency": dup_idem,
            "duplicate_payment_events": dup_pay,
            "redis_pending_messages": pending_redis_msgs,
            "redis_stream_lag": redis_lag,
            "unexpected_log_exceptions": unexpected_exceptions,
        },
    }

    report_dir = repo_root / args.report_dir
    report_dir.mkdir(parents=True, exist_ok=True)
    out_name = f"simulator_remote_{args.orders}.json" if remote_only else f"simulator_{args.orders}.json"
    out_file = report_dir / out_name
    out_file.write_text(json.dumps(report, indent=2), encoding="utf-8")

    print(
        f"SIMULATOR ({args.orders} orders / {args.riders} riders): "
        f"created={report['orders']['created']}/{args.orders} "
        f"delivered={db_delivered}/{args.orders} "
        f"sub_s={actual_submission_s} drain_s={drain_elapsed_s} "
        f"dispatch_ms(avg={report['dispatch_latency_ms_server_ready_to_first_offer']['avg']}, "
        f"p50={report['dispatch_latency_ms_server_ready_to_first_offer']['p50']}, "
        f"p95={report['dispatch_latency_ms_server_ready_to_first_offer']['p95']}, "
        f"p99={report['dispatch_latency_ms_server_ready_to_first_offer']['p99']}, "
        f"max={report['dispatch_latency_ms_server_ready_to_first_offer']['max']}) "
        f"rps={report['http']['requests_per_second']} "
        f"5xx={pool.status_5xx} dup_acc={dup_accepted} cap_viol={cap_violations_final + metrics['transient_capacity_violations']} "
        f"report={out_file}"
    )

    ok = (
        report["orders"]["created"] == args.orders
        and db_delivered == args.orders
        and dup_accepted == 0
        and dup_pending == 0
        and cap_violations_final == 0
        and metrics["transient_capacity_violations"] == 0
        and metrics["transient_double_assignments"] == 0
        and active_mismatch == 0
        and bad_history == 0
        and unpaid_assigned == 0
        and pool.status_5xx == 0
    )
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
