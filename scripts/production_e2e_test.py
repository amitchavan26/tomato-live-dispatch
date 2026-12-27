#!/usr/bin/env python3
"""
Comprehensive black-box production E2E verification suite for Tomato Live Dispatch.
Covers Phases 0-11 and Phase 14 against the live HTTPS Azure deployment without
touching production databases, Redis, or container state.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import http.client
import json
import math
import os
import re
import socket
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable


@dataclass
class TestCaseResult:
    test_id: str
    requirement_id: str
    description: str
    expected: str
    actual: str
    http_status: int | str
    duration_ms: float
    status: str  # PASS | FAIL | BLOCKED | NOT RUN
    evidence: str = ""
    recommended_fix: str = ""


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def haversine_km(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    r = 6371.0
    dlat = math.radians(lat2 - lat1)
    dlng = math.radians(lng2 - lng1)
    a = (
        math.sin(dlat / 2.0) ** 2
        + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlng / 2.0) ** 2
    )
    return r * 2.0 * math.atan2(math.sqrt(a), math.sqrt(1.0 - a))


class ProductionE2ERunner:
    def __init__(self, base_url: str, webhook_secret: str, skip_slow: bool = False):
        self.base_url = base_url.rstrip("/")
        parsed = urllib.parse.urlsplit(self.base_url)
        self.host = parsed.hostname or ""
        self.port = parsed.port or (443 if parsed.scheme == "https" else 80)
        self.scheme = parsed.scheme
        self.webhook_secret = webhook_secret
        self.admin_email = os.environ.get("QA_ADMIN_EMAIL", "").strip()
        self.admin_password = os.environ.get("QA_ADMIN_PASSWORD", "")
        self.admin_token: str | None = None
        self.skip_slow = skip_slow
        self.run_tag = uuid.uuid4().hex[:8]
        self.payment_webhook_ok = True
        self.results: list[TestCaseResult] = []
        self._lock = threading.Lock()
        self.metrics: dict[str, Any] = {
            "run_tag": self.run_tag,
            "base_url": self.base_url,
            "started_at_utc": datetime.now(timezone.utc).isoformat(),
            "health_latencies_ms": [],
            "dispatch_latencies_ms": [],
            "offer_accept_latencies_ms": [],
            "offer_expiry_seconds": None,
            "redispatch_latency_ms": None,
            "sse_event_delays_ms": [],
            "ai_calls": [],
            "unexpected_500s": 0,
        }

    def mask(self, text: str) -> str:
        if not text:
            return ""
        s = str(text)
        for sec in (self.webhook_secret, self.admin_password):
            if sec and len(sec) >= 4:
                s = s.replace(sec, "***REDACTED***")
        s = re.sub(r"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", "***JWT_REDACTED***", s)
        s = re.sub(r"v1=[0-9a-fA-F]{32,}", "v1=***SIG_REDACTED***", s)
        s = re.sub(r'"token"\s*:\s*"[^"]+"', '"token":"***JWT_REDACTED***"', s)
        s = re.sub(r'"password"\s*:\s*"[^"]+"', '"password":"***REDACTED***"', s)
        return s

    def request(
        self,
        method: str,
        path: str,
        body: Any = None,
        token: str | None = None,
        headers: dict[str, str] | None = None,
        raw_bytes: bytes | None = None,
        timeout: float = 20.0,
    ) -> tuple[int, Any, str, dict[str, str]]:
        url = self.base_url + path
        req_headers: dict[str, str] = {"Accept": "application/json"}
        if token:
            req_headers["Authorization"] = f"Bearer {token}"
        if headers:
            req_headers.update(headers)

        data: bytes | None = None
        if raw_bytes is not None:
            data = raw_bytes
            req_headers.setdefault("Content-Type", "application/json")
        elif body is not None:
            data = json.dumps(body, separators=(",", ":")).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")

        req = urllib.request.Request(url, data=data, method=method, headers=req_headers)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                resp_headers = {k.lower(): v for k, v in resp.headers.items()}
                try:
                    parsed = json.loads(raw) if raw else {}
                except json.JSONDecodeError:
                    parsed = raw
                return resp.status, parsed, raw, resp_headers
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8", errors="replace")
            resp_headers = {k.lower(): v for k, v in err.headers.items()}
            if err.code >= 500:
                with self._lock:
                    self.metrics["unexpected_500s"] += 1
            try:
                parsed = json.loads(raw) if raw else {}
            except json.JSONDecodeError:
                parsed = raw
            return err.code, parsed, raw, resp_headers

    def sign_webhook(self, payload: dict[str, Any], timestamp: int | None = None) -> tuple[bytes, str]:
        raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        ts = timestamp if timestamp is not None else int(time.time())
        msg = f"{ts}.".encode("utf-8") + raw
        sig = hmac.new(self.webhook_secret.encode("utf-8"), msg, hashlib.sha256).hexdigest()
        return raw, f"t={ts},v1={sig}"

    def record(
        self,
        test_id: str,
        req_id: str,
        description: str,
        expected: str,
        fn: Callable[[], tuple[bool, int | str, str, str]],
        recommended_fix: str = "",
    ) -> bool:
        t0 = time.perf_counter()
        try:
            ok, status_code, actual, evidence = fn()
            dur = round((time.perf_counter() - t0) * 1000.0, 1)
            self.results.append(
                TestCaseResult(
                    test_id=test_id,
                    requirement_id=req_id,
                    description=description,
                    expected=expected,
                    actual=self.mask(actual),
                    http_status=status_code,
                    duration_ms=dur,
                    status="PASS" if ok else "FAIL",
                    evidence=self.mask(evidence),
                    recommended_fix="" if ok else recommended_fix,
                )
            )
            tag = "PASS" if ok else "FAIL"
            print(f"[{tag}] {test_id} ({req_id}) - {description} [{status_code}, {dur}ms]")
            return ok
        except Exception as ex:
            dur = round((time.perf_counter() - t0) * 1000.0, 1)
            msg = self.mask(f"{type(ex).__name__}: {ex}")
            self.results.append(
                TestCaseResult(
                    test_id=test_id,
                    requirement_id=req_id,
                    description=description,
                    expected=expected,
                    actual=msg,
                    http_status="ERR",
                    duration_ms=dur,
                    status="FAIL",
                    evidence=msg,
                    recommended_fix=recommended_fix,
                )
            )
            print(f"[FAIL] {test_id} ({req_id}) - {description} [ERR: {msg}]")
            return False

    def blocked(self, test_id: str, req_id: str, description: str, expected: str, reason: str) -> None:
        self.results.append(
            TestCaseResult(
                test_id=test_id,
                requirement_id=req_id,
                description=description,
                expected=expected,
                actual=reason,
                http_status="N/A",
                duration_ms=0.0,
                status="BLOCKED",
                evidence=reason,
            )
        )
        print(f"[BLOCKED] {test_id} ({req_id}) - {description}: {reason}")

    def register_and_login(
        self,
        role: str,
        label: str,
        lat: float | None = None,
        lng: float | None = None,
        capacity: int | None = None,
    ) -> dict[str, Any]:
        email = f"qa.{self.run_tag}.{label}@example.com"
        password = f"QaPass!{self.run_tag}99"
        reg_body: dict[str, Any] = {"email": email, "password": password, "role": role, "name": f"QA {label}"}
        if role == "RESTAURANT":
            reg_body["address"] = "100 QA Street"
            reg_body["latitude"] = lat if lat is not None else 18.5204
            reg_body["longitude"] = lng if lng is not None else 73.8567
        if role == "RIDER":
            reg_body["capacity"] = capacity if capacity is not None else 2

        st_reg, body_reg, _, _ = self.request("POST", "/api/auth/register", reg_body)
        st_log, body_log, _, _ = self.request("POST", "/api/auth/login", {"email": email, "password": password})
        token = body_log.get("token") if isinstance(body_log, dict) else None
        st_me, body_me, _, _ = self.request("GET", "/api/auth/me", token=token)
        profile_id = None
        if isinstance(body_me, dict):
            if role == "RESTAURANT":
                profile_id = body_me.get("restaurant_id") or body_me.get("restaurantId")
            elif role == "RIDER":
                profile_id = body_me.get("rider_id") or body_me.get("riderId")
            else:
                profile_id = body_me.get("user_id") or body_me.get("userId") or body_me.get("id")
        return {
            "email": email,
            "password": password,
            "role": role,
            "reg_status": st_reg,
            "login_status": st_log,
            "me_status": st_me,
            "token": token,
            "me": body_me,
            "user_id": body_me.get("user_id") or body_me.get("userId") or body_me.get("id") if isinstance(body_me, dict) else None,
            "profile_id": profile_id,
        }

    def create_paid_ready_order(
        self,
        customer_token: str,
        restaurant_id: str,
        restaurant_token: str,
        amount: float = 250.0,
        dlat: float = 18.5280,
        dlng: float = 73.8620,
        idem_key: str | None = None,
    ) -> dict[str, Any]:
        key = idem_key or f"qa-{self.run_tag}-{uuid.uuid4().hex[:10]}"
        st, body, _, _ = self.request(
            "POST",
            "/api/orders",
            {"restaurant_id": restaurant_id, "total": amount, "delivery_lat": dlat, "delivery_lng": dlng},
            token=customer_token,
            headers={"Idempotency-Key": key},
        )
        oid = body.get("id")
        evt_id = f"evt_{self.run_tag}_{uuid.uuid4().hex[:10]}"
        raw, sig = self.sign_webhook({"id": evt_id, "type": "payment.succeeded", "data": {"order_id": oid, "amount": amount}})
        st_pay, _, _, _ = self.request("POST", "/api/payments/webhook", raw_bytes=raw, headers={"X-Signature": sig})
        st_acc, _, _, _ = self.request("POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=restaurant_token)
        t_ready = time.perf_counter()
        st_rdy, body_rdy, _, _ = self.request("POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=restaurant_token)
        return {
            "order_id": oid,
            "create_status": st,
            "pay_status": st_pay,
            "accept_status": st_acc,
            "ready_status": st_rdy,
            "ready_perf": t_ready,
            "order": body_rdy,
        }

    def poll_offer_for_rider(self, rider_id: str, rider_token: str, order_id: str, timeout_s: float = 15.0) -> tuple[str | None, float]:
        t0 = time.perf_counter()
        deadline = t0 + timeout_s
        while time.perf_counter() < deadline:
            st, body, _, _ = self.request("GET", f"/api/riders/{rider_id}/offers", token=rider_token)
            if st == 200 and isinstance(body, dict):
                for off in body.get("offers", []):
                    if off.get("order_id") == order_id:
                        return off.get("offer_id"), round((time.perf_counter() - t0) * 1000.0, 1)
            time.sleep(0.4)
        return None, round((time.perf_counter() - t0) * 1000.0, 1)

    # =========================================================================
    # PHASE 0: PRODUCTION PREFLIGHT
    # =========================================================================
    def run_phase_0(self) -> None:
        print("\n=== PHASE 0: PRODUCTION PREFLIGHT ===")
        self.record(
            "P0-01", "PRE", "DNS resolution & TLS 1.3 certificate validity",
            "Resolves A record and completes TLS handshake with valid hostname cert",
            lambda: (
                lambda ips, cert: (True, 200, f"IPs={ips}, Subject={cert.get('subject')}, NotAfter={cert.get('notAfter')}", str(ips))
            )(
                socket.gethostbyname_ex(self.host)[2],
                ssl.create_default_context().wrap_socket(
                    socket.create_connection((self.host, 443), timeout=10), server_hostname=self.host
                ).getpeercert(),
            ),
        )

        opener = urllib.request.build_opener(NoRedirect())

        def check_http_redirect():
            try:
                r = opener.open(f"http://{self.host}/health", timeout=10)
                return False, r.status, "Expected 301/308 redirect", ""
            except urllib.error.HTTPError as e:
                loc = e.headers.get("Location", "")
                ok = e.code in (301, 308) and loc.startswith(f"https://{self.host}")
                return ok, e.code, f"Location={loc}", loc

        self.record("P0-02", "PRE", "HTTP to HTTPS redirect", "HTTP 301/308 to https://...", check_http_redirect)

        def check_root_redirect():
            try:
                r = opener.open(f"{self.base_url}/", timeout=10)
                return False, r.status, "Expected redirect to /ui/", ""
            except urllib.error.HTTPError as e:
                loc = e.headers.get("Location", "")
                ok = e.code in (301, 302, 307, 308) and "/ui/" in loc
                return ok, e.code, f"Location={loc}", loc

        self.record("P0-03", "PRE", "Root URL redirects to /ui/", "Redirect to /ui/", check_root_redirect)

        def check_health():
            lats = []
            last_st, last_body = 0, {}
            for _ in range(5):
                t0 = time.perf_counter()
                last_st, last_body, _, _ = self.request("GET", "/health")
                lats.append(round((time.perf_counter() - t0) * 1000.0, 1))
            self.metrics["health_latencies_ms"] = lats
            ok = last_st == 200 and isinstance(last_body, dict) and last_body.get("status") == "UP"
            return ok, last_st, f"body={last_body}, latencies_ms={lats}", str(lats)

        self.record("P0-04", "PRE", "GET /health returns 200 UP (5x baseline)", "200 UP", check_health)

        def check_docs():
            st, body, raw, hdrs = self.request("GET", "/docs")
            ok = st == 200 and "swagger" in raw.lower()
            return ok, st, f"len={len(raw)}, content-type={hdrs.get('content-type')}", "Swagger HTML loaded"

        self.record("P0-05", "PRE", "GET /docs loads Swagger UI", "200 HTML with Swagger", check_docs)

        def check_openapi():
            st, body, _, _ = self.request("GET", "/v3/api-docs")
            servers = body.get("servers", []) if isinstance(body, dict) else []
            paths = set(body.get("paths", {}).keys()) if isinstance(body, dict) else set()
            required = [
                "/api/orders", "/api/orders/{id}/status", "/api/riders/{id}/location",
                "/api/riders/{id}/offers/{offerId}/accept", "/api/riders/{id}/offers",
                "/api/orders/{id}", "/api/orders/{id}/track", "/api/eval/actors",
                "/api/payments/webhook", "/api/support/ask",
            ]
            missing = [p for p in required if p not in paths]
            has_https_srv = any(str(s.get("url", "")).startswith(f"https://{self.host}") for s in servers)
            ok = st == 200 and has_https_srv and not missing
            return ok, st, f"servers={servers}, missing={missing}, total_paths={len(paths)}", str(servers)

        self.record("P0-06", "PRE", "OpenAPI JSON uses HTTPS URL & exposes all 10 routes", "200 with HTTPS server and all routes", check_openapi)

    # =========================================================================
    # PHASE 1 & 2: AUTHENTICATION, ROLES & EVAL HOOK
    # =========================================================================
    def run_phase_1_and_2(self) -> dict[str, Any]:
        print("\n=== PHASE 1 & 2: MULTI-ROLE AUTH (M1) & EVAL HOOK ===")
        cust_a = self.register_and_login("CUSTOMER", "custA")
        cust_b = self.register_and_login("CUSTOMER", "custB")
        rest_a = self.register_and_login("RESTAURANT", "restA", lat=18.5204, lng=73.8567)
        rest_b = self.register_and_login("RESTAURANT", "restB", lat=18.5250, lng=73.8600)
        rider_a = self.register_and_login("RIDER", "riderA", capacity=2)
        rider_b = self.register_and_login("RIDER", "riderB", capacity=2)
        rider_c = self.register_and_login("RIDER", "riderC", capacity=2)

        for tid, lbl, actor in [
            ("M1-01", "Customer A", cust_a),
            ("M1-02", "Customer B", cust_b),
            ("M1-03", "Restaurant A", rest_a),
            ("M1-04", "Restaurant B", rest_b),
            ("M1-05", "Rider A", rider_a),
            ("M1-06", "Rider B", rider_b),
            ("M1-07", "Rider C", rider_c),
        ]:
            def _chk(a=actor):
                ok = (
                    a["reg_status"] == 201
                    and a["login_status"] == 200
                    and a["me_status"] == 200
                    and bool(a["token"])
                    and bool(a["profile_id"])
                    and a["me"].get("role") == a["role"]
                )
                return ok, a["me_status"], f"reg={a['reg_status']}, login={a['login_status']}, me={a['me']}", f"role={a['role']}, profile_id={a['profile_id']}"
            self.record(tid, "M1", f"{lbl} register, login, /api/auth/me & profile ID", "201/200/200 with valid profile ID", _chk)

        if self.admin_email and self.admin_password:
            def check_admin():
                st_l, b_l, _, _ = self.request("POST", "/api/auth/login", {"email": self.admin_email, "password": self.admin_password})
                tok = b_l.get("token") if isinstance(b_l, dict) else None
                st_m, b_m, _, _ = self.request("GET", "/api/auth/me", token=tok) if tok else (0, {}, "", {})
                st_op, b_op, _, _ = self.request("GET", "/api/support/ops/metrics", token=tok) if tok else (0, {}, "", {})
                if tok and st_l == 200 and st_m == 200 and b_m.get("role") == "ADMIN" and st_op == 200:
                    self.admin_token = tok
                    return True, st_l, f"role={b_m.get('role')}, ops_metrics=200", ""
                return False, st_l, f"login={st_l}, me={st_m}, ops={st_op}", ""
            self.record("M1-08", "M1", "Admin login via /api/auth/login & /api/support/ops/metrics", "200 ADMIN token & ops metrics", check_admin)
        else:
            self.blocked(
                "M1-08", "M1", "Admin login via /api/auth/login",
                "200 ADMIN token",
                "QA_ADMIN_EMAIL / QA_ADMIN_PASSWORD not provided; ADMIN_SEED_ENABLED=false in production.",
            )

        # Duplicate registration
        self.record(
            "M1-09", "M1", "Duplicate email registration rejected", "409 Conflict",
            lambda: (
                lambda st, b, _, __: (st == 409 and isinstance(b, dict) and "code" in b, st, str(b), "")
            )(*self.request("POST", "/api/auth/register", {"email": cust_a["email"], "password": cust_a["password"], "role": "CUSTOMER", "name": "Dup"})),
        )

        # Single invalid password login on synthetic account
        self.record(
            "M1-10", "M1", "Single incorrect-password login rejected", "401 Unauthorized",
            lambda: (
                lambda st, b, _, __: (st == 401 and isinstance(b, dict) and "code" in b, st, str(b), "")
            )(*self.request("POST", "/api/auth/login", {"email": cust_a["email"], "password": "WrongPassword!123"})),
        )

        # Missing & invalid JWT
        self.record(
            "M1-11", "M1", "Missing Authorization header rejected", "401 JSON ErrorResponse",
            lambda: (lambda st, b, _, __: (st == 401 and isinstance(b, dict) and "code" in b, st, str(b), ""))(*self.request("GET", "/api/auth/me")),
        )
        self.record(
            "M1-12", "M1", "Invalid JWT rejected", "401 JSON ErrorResponse",
            lambda: (lambda st, b, _, __: (st == 401 and isinstance(b, dict) and "code" in b, st, str(b), ""))(*self.request("GET", "/api/auth/me", token="invalid.jwt.token")),
        )

        # Public ADMIN registration blocked
        self.record(
            "M1-13", "M1", "Public ADMIN registration rejected", "403 Forbidden",
            lambda: (
                lambda st, b, _, __: (st in (400, 403) and isinstance(b, dict) and "code" in b, st, str(b), "")
            )(*self.request("POST", "/api/auth/register", {"email": f"qa.{self.run_tag}.badadmin@example.com", "password": "StrongPass123!", "role": "ADMIN", "name": "BadAdmin"})),
        )

        # Phase 2: Competition eval hook
        eval_actors: dict[str, Any] = {}

        def check_eval():
            nonlocal eval_actors
            st, body, _, _ = self.request(
                "POST", "/api/eval/actors",
                {"riders": 3, "restaurants": 2, "customers": 2, "near": {"lat": 18.5204, "lng": 73.8567}, "rider_capacity": 2},
            )
            if st not in (200, 201) or not isinstance(body, dict):
                return False, st, str(body), ""
            eval_actors = body
            riders = body.get("riders", [])
            rests = body.get("restaurants", [])
            custs = body.get("customers", [])
            ids = [x["id"] for x in riders + rests + custs]
            caps_ok = all(r.get("capacity") == 2 and bool(r.get("token")) for r in riders)
            toks_ok = all(bool(x.get("token")) for x in rests + custs)
            # Verify generated rider & customer tokens work on protected endpoints
            st_r, _, _, _ = self.request("GET", f"/api/riders/{riders[0]['id']}/offers", token=riders[0]["token"])
            st_c, _, _, _ = self.request("GET", "/api/auth/me", token=custs[0]["token"])
            ok = len(riders) == 3 and len(rests) == 2 and len(custs) == 2 and len(set(ids)) == 7 and caps_ok and toks_ok and st_r == 200 and st_c == 200
            return ok, st, f"riders={len(riders)}, rests={len(rests)}, custs={len(custs)}, rider_offers={st_r}, cust_me={st_c}", "Unique IDs & working tokens"

        self.record("EVAL-01", "M1", "POST /api/eval/actors creates 3 riders, 2 restaurants, 2 customers", "200/201 with unique IDs, capacity=2, valid tokens", check_eval)

        self.record(
            "EVAL-02", "M1", "POST /api/eval/actors rejects invalid latitude/counts", "400 Validation Error",
            lambda: (
                lambda st, b, _, __: (st == 400 and isinstance(b, dict) and b.get("code") == "VALIDATION_ERROR", st, str(b), "")
            )(*self.request("POST", "/api/eval/actors", {"riders": 0, "restaurants": 1, "customers": 1, "near": {"lat": 120.0, "lng": 73.8}, "rider_capacity": 2})),
        )

        return {
            "cust_a": cust_a, "cust_b": cust_b,
            "rest_a": rest_a, "rest_b": rest_b,
            "rider_a": rider_a, "rider_b": rider_b, "rider_c": rider_c,
            "eval": eval_actors,
        }

    # =========================================================================
    # PHASE 3 & 4: ORDERS, IDEMPOTENCY (M2) & PAYMENT WEBHOOK (M6)
    # =========================================================================
    def run_phase_3_and_4(self, actors: dict[str, Any]) -> dict[str, Any]:
        print("\n=== PHASE 3 & 4: ORDERS, IDEMPOTENCY (M2) & PAYMENT WEBHOOK (M6) ===")
        ca, cb = actors["cust_a"], actors["cust_b"]
        ra, rb = actors["rest_a"], actors["rest_b"]
        rider_a, rider_b = actors["rider_a"], actors["rider_b"]

        idem1 = f"qa-idem-{self.run_tag}-1"
        payload1 = {"restaurant_id": ra["profile_id"], "total": 250.00, "delivery_lat": 18.5280, "delivery_lng": 73.8620}
        order1_id = None

        def test_create():
            nonlocal order1_id
            st, b, _, _ = self.request("POST", "/api/orders", payload1, token=ca["token"], headers={"Idempotency-Key": idem1})
            order1_id = b.get("id") if isinstance(b, dict) else None
            ok = st == 201 and bool(order1_id) and b.get("status") == "PLACED" and b.get("payment_status") == "PENDING" and float(b.get("total", 0)) == 250.0
            return ok, st, f"id={order1_id}, status={b.get('status')}, payment_status={b.get('payment_status')}", str(b)

        self.record("M2-01", "M2", "Create valid order with Idempotency-Key", "201 PLACED PENDING", test_create)

        # Idempotent replay
        self.record(
            "M2-02", "M2", "Same customer + same key + same payload returns same order", "200/201 same order ID",
            lambda: (lambda st, b, _, __: (st in (200, 201) and b.get("id") == order1_id, st, f"id={b.get('id')}", ""))(
                *self.request("POST", "/api/orders", payload1, token=ca["token"], headers={"Idempotency-Key": idem1})
            ),
        )

        # Idempotent conflict
        self.record(
            "M2-03", "M2", "Same customer + same key + different payload returns 409", "409 Conflict",
            lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(
                *self.request("POST", "/api/orders", {"restaurant_id": ra["profile_id"], "total": 299.00, "delivery_lat": 18.5280, "delivery_lng": 73.8620}, token=ca["token"], headers={"Idempotency-Key": idem1})
            ),
        )

        # Different customer same key
        self.record(
            "M2-04", "M2", "Different customer using same Idempotency-Key succeeds", "201 new order ID",
            lambda: (lambda st, b, _, __: (st == 201 and b.get("id") != order1_id, st, f"new_id={b.get('id')}", ""))(
                *self.request("POST", "/api/orders", payload1, token=cb["token"], headers={"Idempotency-Key": idem1})
            ),
        )

        # Missing Idempotency-Key, negative total, invalid restaurant
        self.record("M2-05", "M2", "Missing Idempotency-Key rejected", "400", lambda: (lambda st, b, _, __: (st == 400, st, str(b), ""))(*self.request("POST", "/api/orders", payload1, token=ca["token"])))
        self.record("M2-06", "M2", "Negative monetary total rejected", "400", lambda: (lambda st, b, _, __: (st == 400, st, str(b), ""))(*self.request("POST", "/api/orders", {"restaurant_id": ra["profile_id"], "total": -10, "delivery_lat": 18.52, "delivery_lng": 73.85}, token=ca["token"], headers={"Idempotency-Key": f"neg-{self.run_tag}"})))
        self.record("M2-07", "M2", "Unknown restaurant ID rejected", "404", lambda: (lambda st, b, _, __: (st == 404, st, str(b), ""))(*self.request("POST", "/api/orders", {"restaurant_id": str(uuid.uuid4()), "total": 100, "delivery_lat": 18.52, "delivery_lng": 73.85}, token=ca["token"], headers={"Idempotency-Key": f"unk-{self.run_tag}"})))

        # GET order & cross-tenant checks (M1 + M2)
        self.record("M2-08", "M2", "GET /api/orders/{id} by owning customer", "200", lambda: (lambda st, b, _, __: (st == 200 and b.get("id") == order1_id, st, f"status={b.get('status')}", ""))(*self.request("GET", f"/api/orders/{order1_id}", token=ca["token"])))
        self.record("M2-09", "M2", "GET /api/orders/{id} unknown order returns 404", "404", lambda: (lambda st, b, _, __: (st == 404, st, str(b), ""))(*self.request("GET", f"/api/orders/{uuid.uuid4()}", token=ca["token"])))
        self.record("M1-14", "M1", "Customer B cannot access Customer A's order", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("GET", f"/api/orders/{order1_id}", token=cb["token"])))
        self.record("M1-15", "M1", "Restaurant B cannot update Restaurant A's order", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("POST", f"/api/orders/{order1_id}/status", {"status": "ACCEPTED"}, token=rb["token"])))
        self.record("M1-16", "M1", "Rider B cannot access Rider A's offers", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("GET", f"/api/riders/{rider_a['profile_id']}/offers", token=rider_b["token"])))
        self.record("M1-17", "M1", "Customer cannot call rider location endpoint", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("POST", f"/api/riders/{rider_a['profile_id']}/location", {"lat": 18.52, "lng": 73.85}, token=ca["token"])))

        # Unpaid order cannot be accepted (M6 + M2)
        self.record("M6-01", "M6", "Unpaid order cannot be ACCEPTED by restaurant", "409 Conflict", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", f"/api/orders/{order1_id}/status", {"status": "ACCEPTED"}, token=ra["token"])))
        self.record("M2-10", "M2", "Illegal transition PLACED -> READY rejected", "409 Conflict", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", f"/api/orders/{order1_id}/status", {"status": "READY"}, token=ra["token"])))

        # Payment webhook negative tests
        evt_ok = f"evt_{self.run_tag}_ok1"
        pay_body = {"id": evt_ok, "type": "payment.succeeded", "data": {"order_id": order1_id, "amount": 250.00}}
        raw_ok, sig_ok = self.sign_webhook(pay_body)

        self.record("M6-02", "M6", "Missing X-Signature rejected", "401", lambda: (lambda st, b, _, __: (st == 401, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_ok)))
        self.record("M6-03", "M6", "Invalid X-Signature rejected", "401", lambda: (lambda st, b, _, __: (st == 401, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_ok, headers={"X-Signature": f"t={int(time.time())},v1=" + "0" * 64})))
        raw_old, sig_old = self.sign_webhook(pay_body, timestamp=int(time.time()) - 600)
        self.record("M6-04", "M6", "Expired webhook timestamp rejected", "401", lambda: (lambda st, b, _, __: (st == 401, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_old, headers={"X-Signature": sig_old})))

        raw_bad_amt, sig_bad_amt = self.sign_webhook({"id": f"evt_{self.run_tag}_amt", "type": "payment.succeeded", "data": {"order_id": order1_id, "amount": 100.00}})
        self.record("M6-05", "M6", "Mismatched payment amount rejected", "400/409/422", lambda: (lambda st, b, _, __: (st in (400, 409, 422), st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_bad_amt, headers={"X-Signature": sig_bad_amt})))

        raw_unk, sig_unk = self.sign_webhook({"id": f"evt_{self.run_tag}_unk", "type": "payment.succeeded", "data": {"order_id": str(uuid.uuid4()), "amount": 250.00}})
        self.record("M6-06", "M6", "Unknown order in webhook rejected", "404", lambda: (lambda st, b, _, __: (st == 404, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_unk, headers={"X-Signature": sig_unk})))

        raw_unsup, sig_unsup = self.sign_webhook({"id": f"evt_{self.run_tag}_unsup", "type": "payment.refunded", "data": {"order_id": order1_id, "amount": 250.00}})
        self.record("M6-07", "M6", "Unsupported webhook event type handled safely", "200 ignored or 400", lambda: (lambda st, b, _, __: (st in (200, 400), st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_unsup, headers={"X-Signature": sig_unsup})))

        # Valid signed payment
        def test_pay_ok():
            st, b, _, _ = self.request("POST", "/api/payments/webhook", raw_bytes=raw_ok, headers={"X-Signature": sig_ok})
            st_g, ord_b, _, _ = self.request("GET", f"/api/orders/{order1_id}", token=ca["token"])
            ok = st == 200 and st_g == 200 and ord_b.get("payment_status") == "SUCCEEDED" and ord_b.get("status") == "PLACED"
            if not ok:
                self.payment_webhook_ok = False
            return ok, st, f"webhook={b}, payment_status={ord_b.get('payment_status')}, order_status={ord_b.get('status')}", ""

        self.record("M6-08", "M6", "Valid signed webhook sets payment_status=SUCCEEDED & keeps PLACED", "200", test_pay_ok)

        if not self.payment_webhook_ok:
            self.blocked("M6-09", "M6", "Duplicate webhook event ID rejected as replay", "409 Conflict", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M6-10", "M6", "Paid order ACCEPTED by owning restaurant", "200 ACCEPTED", "Blocked by failed payment webhook (M6-08)")
        else:
            self.record("M6-09", "M6", "Duplicate webhook event ID rejected as replay", "409 Conflict", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_ok, headers={"X-Signature": sig_ok})))
            self.record("M6-10", "M6", "Paid order ACCEPTED by owning restaurant", "200 ACCEPTED", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "ACCEPTED", st, f"status={b.get('status')}", ""))(*self.request("POST", f"/api/orders/{order1_id}/status", {"status": "ACCEPTED"}, token=ra["token"])))

        # Cancellation matrix
        # 1. Customer cancels PLACED unpaid order
        st_c1, o_c1, _, _ = self.request("POST", "/api/orders", {"restaurant_id": ra["profile_id"], "total": 120.0, "delivery_lat": 18.52, "delivery_lng": 73.85}, token=ca["token"], headers={"Idempotency-Key": f"canc1-{self.run_tag}"})
        o_c1_id = o_c1.get("id")
        self.record("M2-11", "M2", "Customer cancels unpaid PLACED order", "200 CANCELLED", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "CANCELLED", st, str(b.get("status")), ""))(*self.request("POST", f"/api/orders/{o_c1_id}/status", {"status": "CANCELLED"}, token=ca["token"])))
        # Payment webhook on cancelled order rejected
        raw_canc, sig_canc = self.sign_webhook({"id": f"evt_{self.run_tag}_canc", "type": "payment.succeeded", "data": {"order_id": o_c1_id, "amount": 120.0}})
        self.record("M6-11", "M6", "Payment webhook on CANCELLED order rejected", "409", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_canc, headers={"X-Signature": sig_canc})))
        self.record("M2-12", "M2", "CANCELLED -> ACCEPTED illegal transition rejected", "409", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", f"/api/orders/{o_c1_id}/status", {"status": "ACCEPTED"}, token=ra["token"])))

        # 2. Customer cannot cancel ACCEPTED order, restaurant can
        if not self.payment_webhook_ok:
            self.blocked("M2-13", "M2", "Customer cannot cancel ACCEPTED order; restaurant can", "403/409 for customer, 200 for restaurant", "Blocked by failed payment webhook (M6-08)")
            self.request("POST", f"/api/orders/{order1_id}/status", {"status": "CANCELLED", "reason": "Kitchen closed early"}, token=ra["token"])
        else:
            self.record("M2-13", "M2", "Customer cannot cancel ACCEPTED order; restaurant can", "403/409 for customer, 200 for restaurant", lambda: (
                lambda r1, r2: (r1[0] in (403, 409) and r2[0] == 200 and r2[1].get("status") == "CANCELLED", f"{r1[0]}/{r2[0]}", f"cust={r1[0]}, rest={r2[0]}", "")
            )(
                self.request("POST", f"/api/orders/{order1_id}/status", {"status": "CANCELLED"}, token=ca["token"]),
                self.request("POST", f"/api/orders/{order1_id}/status", {"status": "CANCELLED", "reason": "Kitchen closed early"}, token=ra["token"]),
            ))

        return {"cancelled_with_reason_id": order1_id, "cancelled_no_reason_id": o_c1_id}

    # =========================================================================
    # PHASE 5 & 6: RIDER LOCATION (M3) & ASYNC DISPATCH (M4)
    # =========================================================================
    def run_phase_5_and_6(self, actors: dict[str, Any]) -> None:
        print("\n=== PHASE 5 & 6: RIDER LOCATION (M3) & ASYNC DISPATCH (M4) ===")
        # Use isolated cluster in Bangalore (12.9716, 77.5946) so Pune riders cannot interfere
        iso = self.request(
            "POST", "/api/eval/actors",
            {"riders": 3, "restaurants": 1, "customers": 1, "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2},
        )[1]
        rest = iso["restaurants"][0]
        cust = iso["customers"][0]
        r_near, r_mid, r_far = iso["riders"][0], iso["riders"][1], iso["riders"][2]

        # Read restaurant coordinates from a test order or register a known-coords restaurant in Bangalore
        bl_rest = self.register_and_login("RESTAURANT", "blRest", lat=12.9716, lng=77.5946)
        rest_id, rest_tok = bl_rest["profile_id"], bl_rest["token"]

        # Location validation
        self.record("M3-01", "M3", "Valid rider location update returns 200", "200", lambda: (lambda st, b, _, __: (st == 200, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=r_near["token"])))
        self.record("M3-02", "M3", "Invalid latitude (>90) rejected", "400", lambda: (lambda st, b, _, __: (st == 400, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 95.0, "lng": 77.5950}, token=r_near["token"])))
        self.record("M3-03", "M3", "Invalid longitude (<-180) rejected", "400", lambda: (lambda st, b, _, __: (st == 400, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": -190.0}, token=r_near["token"])))
        self.record("M3-04", "M3", "Missing coordinates rejected", "400", lambda: (lambda st, b, _, __: (st == 400, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_near['id']}/location", {}, token=r_near["token"])))
        self.record("M3-05", "M3", "Different rider cannot update another rider's location", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=r_mid["token"])))

        if not self.payment_webhook_ok:
            self.blocked("M4-01", "M4", "Nearest eligible rider receives async dispatch offer", "Offer received by r_near", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M3-06", "M3", "Rider outside 5km dispatch radius excluded", "0 offers for r_far", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M4-05", "M4", "30s offer timeout & redispatch", "409 late accept & redispatch", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M3-07", "M3", "65s offline rider exclusion", "Offline rider excluded", "Blocked by failed payment webhook (M6-08)")
            return

        # Place r_near (~50m), r_mid (~800m), r_far (~15km > 5km radius)
        self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=r_near["token"])
        self.request("POST", f"/api/riders/{r_mid['id']}/location", {"lat": 12.9788, "lng": 77.5946}, token=r_mid["token"])
        self.request("POST", f"/api/riders/{r_far['id']}/location", {"lat": 13.1066, "lng": 77.5946}, token=r_far["token"])

        ord1 = self.create_paid_ready_order(cust["token"], rest_id, rest_tok, amount=200.0, dlat=12.9800, dlng=77.6000)
        oid1 = ord1["order_id"]
        offer1_id, disp_ms = self.poll_offer_for_rider(r_near["id"], r_near["token"], oid1, timeout_s=12.0)
        if offer1_id:
            self.metrics["dispatch_latencies_ms"].append(disp_ms)

        self.record("M4-01", "M4", "Nearest eligible rider receives async dispatch offer", "Offer received by r_near", lambda: (bool(offer1_id), 200 if offer1_id else 404, f"offer_id={offer1_id}, latency_ms={disp_ms}", ""))

        # Wrong rider cannot accept; far rider got no offer
        _, far_offers, _, _ = self.request("GET", f"/api/riders/{r_far['id']}/offers", token=r_far["token"])
        self.record("M3-06", "M3", "Rider outside 5km dispatch radius excluded", "0 offers for r_far", lambda: (len(far_offers.get("offers", [])) == 0, 200, str(far_offers), ""))
        if offer1_id:
            self.record("M4-02", "M4", "Another rider cannot accept r_near's offer", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_mid['id']}/offers/{offer1_id}/accept", token=r_mid["token"])))

            def test_accept():
                t0 = time.perf_counter()
                st, b, _, _ = self.request("POST", f"/api/riders/{r_near['id']}/offers/{offer1_id}/accept", token=r_near["token"])
                acc_ms = round((time.perf_counter() - t0) * 1000.0, 1)
                self.metrics["offer_accept_latencies_ms"].append(acc_ms)
                st_o, ob, _, _ = self.request("GET", f"/api/orders/{oid1}", token=cust["token"])
                ok = st == 200 and st_o == 200 and ob.get("rider_id") == r_near["id"] and ob.get("status") == "READY"
                return ok, st, f"rider_id={ob.get('rider_id')}, status={ob.get('status')}, accept_ms={acc_ms}", ""

            self.record("M4-03", "M4", "Assigned rider accepts offer; order keeps READY & sets rider_id", "200 READY with rider_id", test_accept)
            self.record("M4-04", "M4", "Repeated acceptance rejected without duplicate assignment", "409", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", f"/api/riders/{r_near['id']}/offers/{offer1_id}/accept", token=r_near["token"])))

            # Complete delivery of ord1 so r_near is clean
            self.request("POST", f"/api/orders/{oid1}/status", {"status": "PICKED_UP"}, token=r_near["token"])
            self.request("POST", f"/api/orders/{oid1}/status", {"status": "DELIVERED"}, token=r_near["token"])

        if not self.skip_slow:
            # Real 30s timeout & redispatch test
            self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=r_near["token"])
            self.request("POST", f"/api/riders/{r_mid['id']}/location", {"lat": 12.9788, "lng": 77.5946}, token=r_mid["token"])
            ord_to = self.create_paid_ready_order(cust["token"], rest_id, rest_tok, amount=210.0, dlat=12.9800, dlng=77.6000)
            oid_to = ord_to["order_id"]
            off_to1, _ = self.poll_offer_for_rider(r_near["id"], r_near["token"], oid_to, timeout_s=12.0)
            t_offer_seen = time.perf_counter()
            if off_to1:
                print("  Waiting 33s for real 30s offer expiration & redispatch...")
                for _ in range(6):
                    time.sleep(5.5)
                    self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=r_near["token"])
                    self.request("POST", f"/api/riders/{r_mid['id']}/location", {"lat": 12.9788, "lng": 77.5946}, token=r_mid["token"])
                st_late, b_late, _, _ = self.request("POST", f"/api/riders/{r_near['id']}/offers/{off_to1}/accept", token=r_near["token"])
                off_to2, redisp_ms = self.poll_offer_for_rider(r_mid["id"], r_mid["token"], oid_to, timeout_s=10.0)
                expiry_s = round(time.perf_counter() - t_offer_seen, 2)
                self.metrics["offer_expiry_seconds"] = expiry_s
                self.metrics["redispatch_latency_ms"] = redisp_ms
                self.record("M4-05", "M4", "Late acceptance of expired offer returns 409", "409", lambda: (st_late == 409, st_late, str(b_late), ""))
                self.record("M4-06", "M4", "Expired offer redispatches to next eligible rider (r_mid)", "New offer on r_mid", lambda: (bool(off_to2), 200 if off_to2 else 404, f"offer_id={off_to2}, total_elapsed_s={expiry_s}", ""))
                if off_to2:
                    self.request("POST", f"/api/riders/{r_mid['id']}/offers/{off_to2}/accept", token=r_mid["token"])
                    self.request("POST", f"/api/orders/{oid_to}/status", {"status": "PICKED_UP"}, token=r_mid["token"])
                    self.request("POST", f"/api/orders/{oid_to}/status", {"status": "DELIVERED"}, token=r_mid["token"])
            else:
                self.record("M4-05", "M4", "Timeout test setup failed", "Offer created", lambda: (False, 404, "No initial offer", ""))

            # Real 65s offline rider exclusion test
            print("  Waiting 67s for real 60s offline threshold (keeping r_mid online, stopping r_near)...")
            for _ in range(13):
                time.sleep(5.2)
                self.request("POST", f"/api/riders/{r_mid['id']}/location", {"lat": 12.9788, "lng": 77.5946}, token=r_mid["token"])
            ord_off = self.create_paid_ready_order(cust["token"], rest_id, rest_tok, amount=220.0, dlat=12.9800, dlng=77.6000)
            oid_off = ord_off["order_id"]
            off_online, _ = self.poll_offer_for_rider(r_mid["id"], r_mid["token"], oid_off, timeout_s=12.0)
            self.record("M3-07", "M3", "Offline rider (>60s stale) excluded; online rider r_mid gets offer", "Offer on r_mid", lambda: (bool(off_online), 200 if off_online else 404, f"offer_id={off_online}", ""))
            if off_online:
                self.request("POST", f"/api/riders/{r_mid['id']}/offers/{off_online}/accept", token=r_mid["token"])
                self.request("POST", f"/api/orders/{oid_off}/status", {"status": "PICKED_UP"}, token=r_mid["token"])
                self.request("POST", f"/api/orders/{oid_off}/status", {"status": "DELIVERED"}, token=r_mid["token"])

            # Fresh ping makes r_near eligible again
            self.request("POST", f"/api/riders/{r_near['id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=r_near["token"])
            ord_back = self.create_paid_ready_order(cust["token"], rest_id, rest_tok, amount=230.0, dlat=12.9800, dlng=77.6000)
            off_back, _ = self.poll_offer_for_rider(r_near["id"], r_near["token"], ord_back["order_id"], timeout_s=12.0)
            self.record("M3-08", "M3", "Previously offline rider becomes eligible after fresh ping", "Offer on r_near", lambda: (bool(off_back), 200 if off_back else 404, f"offer_id={off_back}", ""))
            if off_back:
                self.request("POST", f"/api/riders/{r_near['id']}/offers/{off_back}/accept", token=r_near["token"])
                self.request("POST", f"/api/orders/{ord_back['order_id']}/status", {"status": "PICKED_UP"}, token=r_near["token"])
                self.request("POST", f"/api/orders/{ord_back['order_id']}/status", {"status": "DELIVERED"}, token=r_near["token"])
        else:
            self.blocked("M4-05", "M4", "30s offer timeout & redispatch", "409 late accept & redispatch", "Skipped via --skip-slow")
            self.blocked("M3-07", "M3", "65s offline rider exclusion", "Offline rider excluded", "Skipped via --skip-slow")

    # =========================================================================
    # PHASE 7: G1 CONCURRENCY & RACE CONDITIONS
    # =========================================================================
    def run_phase_7(self) -> None:
        print("\n=== PHASE 7: G1 CONCURRENCY & RACE CONDITIONS ===")
        # Isolated Hyderabad cluster (17.3850, 78.4867)
        hyd_rest = self.register_and_login("RESTAURANT", "hydRest", lat=17.3850, lng=78.4867)
        hyd_iso = self.request(
            "POST", "/api/eval/actors",
            {"riders": 1, "restaurants": 1, "customers": 1, "near": {"lat": 17.3850, "lng": 78.4867}, "rider_capacity": 2},
        )[1]
        cust = hyd_iso["customers"][0]
        rider = hyd_iso["riders"][0]
        rest_id, rest_tok = hyd_rest["profile_id"], hyd_rest["token"]
        self.request("POST", f"/api/riders/{rider['id']}/location", {"lat": 17.3852, "lng": 78.4868}, token=rider["token"])

        # 1. 10 concurrent identical order creates
        idem_key = f"g1-idem-{self.run_tag}"
        payload = {"restaurant_id": rest_id, "total": 180.0, "delivery_lat": 17.3900, "delivery_lng": 78.4900}
        barrier1 = threading.Barrier(10)

        def worker_create():
            barrier1.wait()
            return self.request("POST", "/api/orders", payload, token=cust["token"], headers={"Idempotency-Key": idem_key})

        with ThreadPoolExecutor(max_workers=10) as ex:
            res_c = list(ex.map(lambda _: worker_create(), range(10)))
        ids = {r[1].get("id") for r in res_c if r[0] in (200, 201) and isinstance(r[1], dict)}
        statuses_c = [r[0] for r in res_c]
        self.record("G1-01", "G1", "10 concurrent identical order creates yield 1 unique order", "All 200/201 with 1 unique ID, 0 500s", lambda: (len(ids) == 1 and all(s in (200, 201) for s in statuses_c), 200, f"unique_ids={len(ids)}, statuses={statuses_c}", ""))
        oid_c = next(iter(ids))
        self.request("POST", f"/api/orders/{oid_c}/status", {"status": "CANCELLED"}, token=cust["token"])

        if not self.payment_webhook_ok:
            self.blocked("G1-02", "G1", "5 concurrent identical payment webhooks", "One 200, four 409", "Blocked by failed payment webhook (M6-08)")
            self.blocked("G1-03", "G1", "Rider capacity=2 holds 2 orders; 3rd waits", "2 assigned", "Blocked by failed payment webhook (M6-08)")
            return

        # 2. 5 concurrent webhook deliveries on 1 order
        o_pay = self.request("POST", "/api/orders", payload, token=cust["token"], headers={"Idempotency-Key": f"g1-pay-{self.run_tag}"})[1]["id"]
        raw_p, sig_p = self.sign_webhook({"id": f"evt_{self.run_tag}_conc", "type": "payment.succeeded", "data": {"order_id": o_pay, "amount": 180.0}})
        barrier2 = threading.Barrier(5)

        def worker_pay():
            barrier2.wait()
            return self.request("POST", "/api/payments/webhook", raw_bytes=raw_p, headers={"X-Signature": sig_p})

        with ThreadPoolExecutor(max_workers=5) as ex:
            res_p = list(ex.map(lambda _: worker_pay(), range(5)))
        st_p = [r[0] for r in res_p]
        self.record("G1-02", "G1", "5 concurrent identical payment webhooks: 1 succeeds, 4 rejected as 409", "Exactly one 200, four 409, zero 500", lambda: (st_p.count(200) == 1 and st_p.count(409) == 4, 200, f"statuses={st_p}", ""))
        self.request("POST", f"/api/orders/{o_pay}/status", {"status": "CANCELLED"}, token=cust["token"])

        # 3. 3 simultaneously READY orders against 1 rider with capacity=2
        ords = [self.create_paid_ready_order(cust["token"], rest_id, rest_tok, amount=150.0 + i, dlat=17.3900, dlng=78.4900) for i in range(3)]
        accepted_ids: list[str] = []
        deadline = time.perf_counter() + 15.0
        while time.perf_counter() < deadline and len(accepted_ids) < 2:
            _, off_resp, _, _ = self.request("GET", f"/api/riders/{rider['id']}/offers", token=rider["token"])
            for off in off_resp.get("offers", []):
                st_a, _, _, _ = self.request("POST", f"/api/riders/{rider['id']}/offers/{off['offer_id']}/accept", token=rider["token"])
                if st_a == 200:
                    accepted_ids.append(off["order_id"])
            time.sleep(0.4)

        time.sleep(2.5)
        _, off_after2, _, _ = self.request("GET", f"/api/riders/{rider['id']}/offers", token=rider["token"])
        self.record(
            "G1-03", "G1", "Rider capacity=2 holds 2 orders; 3rd READY order waits without exceeding capacity",
            "2 assigned, 0 extra offers while full",
            lambda: (len(accepted_ids) == 2 and len(off_after2.get("offers", [])) == 0, 200, f"accepted={len(accepted_ids)}, extra_offers={len(off_after2.get('offers', []))}", ""),
        )

        # Deliver 1 order and verify waiting 3rd order dispatches
        if accepted_ids:
            self.request("POST", f"/api/orders/{accepted_ids[0]}/status", {"status": "PICKED_UP"}, token=rider["token"])
            self.request("POST", f"/api/orders/{accepted_ids[0]}/status", {"status": "DELIVERED"}, token=rider["token"])
            remaining_id = [o["order_id"] for o in ords if o["order_id"] not in accepted_ids][0]
            off3, _ = self.poll_offer_for_rider(rider["id"], rider["token"], remaining_id, timeout_s=15.0)
            self.record("G1-04", "G1", "Delivering 1 order frees capacity and dispatches waiting 3rd order", "3rd order receives offer", lambda: (bool(off3), 200 if off3 else 404, f"offer_id={off3}", ""))
            if off3:
                self.request("POST", f"/api/riders/{rider['id']}/offers/{off3}/accept", token=rider["token"])
                accepted_ids.append(remaining_id)
            for oid_rem in accepted_ids[1:]:
                self.request("POST", f"/api/orders/{oid_rem}/status", {"status": "PICKED_UP"}, token=rider["token"])
                self.request("POST", f"/api/orders/{oid_rem}/status", {"status": "DELIVERED"}, token=rider["token"])

        # 4. Concurrent accept (5 threads) on 1 offer
        self.request("POST", f"/api/riders/{rider['id']}/location", {"lat": 17.3852, "lng": 78.4868}, token=rider["token"])
        o_acc = self.create_paid_ready_order(cust["token"], rest_id, rest_tok, amount=190.0, dlat=17.3900, dlng=78.4900)
        off_c, _ = self.poll_offer_for_rider(rider["id"], rider["token"], o_acc["order_id"], timeout_s=12.0)
        if off_c:
            b_acc = threading.Barrier(5)
            with ThreadPoolExecutor(max_workers=5) as ex:
                res_a = list(ex.map(lambda _: (b_acc.wait(), self.request("POST", f"/api/riders/{rider['id']}/offers/{off_c}/accept", token=rider["token"]))[1], range(5)))
            st_a = [r[0] for r in res_a]
            self.record("G1-05", "G1", "5 concurrent offer accepts: exactly 1 succeeds, 0 500s", "One 200, rest 409", lambda: (st_a.count(200) == 1 and all(s in (200, 409) for s in st_a), 200, f"statuses={st_a}", ""))
            self.request("POST", f"/api/orders/{o_acc['order_id']}/status", {"status": "PICKED_UP"}, token=rider["token"])
            self.request("POST", f"/api/orders/{o_acc['order_id']}/status", {"status": "DELIVERED"}, token=rider["token"])

    # =========================================================================
    # PHASE 8, 9, 10: SSE + ETA (M5), LIVE GEMINI AI (M7) & FULL JOURNEY
    # =========================================================================
    def run_phase_8_9_10(self, actors: dict[str, Any], phase3_info: dict[str, Any]) -> None:
        print("\n=== PHASE 8, 9 & 10: SSE + ETA (M5), GEMINI AI (M7) & ALL-ROLE JOURNEY ===")
        # Isolated Chennai cluster (13.0827, 80.2707)
        che_rest = self.register_and_login("RESTAURANT", "cheRest", lat=13.0827, lng=80.2707)
        che_cust = self.register_and_login("CUSTOMER", "cheCust")
        che_cust2 = self.register_and_login("CUSTOMER", "cheCust2")
        che_rider = self.register_and_login("RIDER", "cheRider", capacity=2)
        self.request("POST", f"/api/riders/{che_rider['profile_id']}/location", {"lat": 13.0850, "lng": 80.2720}, token=che_rider["token"])

        # Create order
        st_o, o_body, _, _ = self.request(
            "POST", "/api/orders",
            {"restaurant_id": che_rest["profile_id"], "total": 340.0, "delivery_lat": 13.0950, "delivery_lng": 80.2850},
            token=che_cust["token"],
            headers={"Idempotency-Key": f"sse-{self.run_tag}"},
        )
        oid = o_body["id"]

        # Auth & content negotiation checks on SSE
        self.record("M5-01", "M5", "Unauthenticated SSE subscription rejected", "401", lambda: (lambda st, b, _, __: (st == 401, st, str(b), ""))(*self.request("GET", f"/api/orders/{oid}/track", headers={"Accept": "text/event-stream"})))
        self.record("M5-02", "M5", "Other customer SSE subscription rejected (Accept: text/event-stream)", "403", lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("GET", f"/api/orders/{oid}/track", token=che_cust2["token"], headers={"Accept": "text/event-stream"})))
        self.record("M5-02B", "M5", "SSE endpoint rejects unsupported Accept: application/json cleanly", "406 Not Acceptable", lambda: (lambda st, b, _, __: (st == 406, st, str(b), ""))(*self.request("GET", f"/api/orders/{oid}/track", token=che_cust2["token"], headers={"Accept": "application/json"})))

        # Open real HTTPS SSE stream in background thread
        sse_events: list[dict[str, Any]] = []
        sse_headers: dict[str, str] = {}
        sse_stop = threading.Event()

        def sse_reader():
            conn = http.client.HTTPSConnection(self.host, self.port, timeout=25)
            conn.request("GET", f"/api/orders/{oid}/track", headers={"Authorization": f"Bearer {che_cust['token']}", "Accept": "text/event-stream"})
            resp = conn.getresponse()
            sse_headers["status"] = str(resp.status)
            sse_headers["content-type"] = resp.getheader("Content-Type", "")
            cur_evt = "message"
            cur_data = []
            while not sse_stop.is_set():
                try:
                    line_b = resp.fp.readline()
                except Exception:
                    break
                if not line_b:
                    break
                line = line_b.decode("utf-8", errors="replace").rstrip("\r\n")
                if line == "":
                    if cur_data:
                        raw_d = "\n".join(cur_data)
                        try:
                            parsed_d = json.loads(raw_d)
                        except Exception:
                            parsed_d = raw_d
                        sse_events.append({"event": cur_evt, "data": parsed_d, "recv_ts": time.perf_counter()})
                        if cur_evt == "delivered":
                            break
                        cur_evt = "message"
                        cur_data = []
                elif line.startswith("event:"):
                    cur_evt = line[6:].strip()
                elif line.startswith("data:"):
                    cur_data.append(line[5:].strip())
            conn.close()

        t_sse = threading.Thread(target=sse_reader, daemon=True)
        t_sse.start()
        time.sleep(1.8)

        self.record("M5-03", "M5", "HTTPS SSE stream opens with text/event-stream & snapshot", "200 text/event-stream + snapshot", lambda: (
            sse_headers.get("status") == "200" and "text/event-stream" in sse_headers.get("content-type", "") and any(e["event"] == "snapshot" for e in sse_events),
            sse_headers.get("status", "ERR"),
            f"headers={sse_headers}, events={[e['event'] for e in sse_events]}",
            "",
        ))

        # Pay -> ACCEPT -> READY -> DISPATCH -> ACCEPT -> PICKED_UP -> move -> DELIVERED
        raw_p, sig_p = self.sign_webhook({"id": f"evt_{self.run_tag}_sse", "type": "payment.succeeded", "data": {"order_id": oid, "amount": 340.0}})
        self.request("POST", "/api/payments/webhook", raw_bytes=raw_p, headers={"X-Signature": sig_p})
        self.request("POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=che_rest["token"])
        self.request("POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=che_rest["token"])
        off_sse, _ = self.poll_offer_for_rider(che_rider["profile_id"], che_rider["token"], oid, timeout_s=12.0)
        if off_sse:
            self.request("POST", f"/api/riders/{che_rider['profile_id']}/offers/{off_sse}/accept", token=che_rider["token"])
        time.sleep(1.0)
        self.request("POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=che_rider["token"])
        time.sleep(0.8)
        self.request("POST", f"/api/riders/{che_rider['profile_id']}/location", {"lat": 13.0890, "lng": 80.2780}, token=che_rider["token"])
        time.sleep(0.8)
        self.request("POST", f"/api/riders/{che_rider['profile_id']}/location", {"lat": 13.0935, "lng": 80.2835}, token=che_rider["token"])
        time.sleep(0.8)

        # Provider-independent Live AI checks (paced to preserve free OpenRouter quota) while order is PICKED_UP
        def ask_ai(qid: str, target_oid: str, question: str, token: str) -> tuple[int, Any]:
            time.sleep(6.2)
            st, b, _, _ = self.request("POST", "/api/support/ask", {"order_id": target_oid, "question": question}, token=token, timeout=30.0)
            if isinstance(b, dict):
                self.metrics["ai_calls"].append({"id": qid, "question": question, "status": st, "source": b.get("source"), "tools_used": b.get("tools_used"), "status_field": b.get("status"), "eta_minutes": b.get("eta_minutes")})
            return st, b

        if not self.payment_webhook_ok:
            self.blocked("M7-01", "M7", "Live AI support answers 'Where is my order?' on PICKED_UP order", "200 AI_TOOL_CALLS", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M7-02", "M7", "Live AI support answers 'Where is my rider?' grounded in live location/ETA", "200 AI_TOOL_CALLS with numeric eta_minutes", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M5-04", "M5", "SSE emits status_changed, rider_assigned, location_updated, and delivered", "All lifecycle SSE events received", "Blocked by failed payment webhook (M6-08)")
            self.blocked("M7-03", "M7", "AI support answers 'Has my order been delivered?' on DELIVERED order", "200 DELIVERED eta=0", "Blocked by failed payment webhook (M6-08)")
            sse_stop.set()
            t_sse.join(timeout=3.0)
        else:
            st_ai1, b_ai1 = ask_ai("AI-1", oid, "Where is my order?", che_cust["token"])
            self.record("M7-01", "M7", "Live AI support answers 'Where is my order?' on PICKED_UP order", "200 AI_TOOL_CALLS with tools & PICKED_UP status", lambda: (
                st_ai1 == 200 and isinstance(b_ai1, dict) and b_ai1.get("status") == "PICKED_UP" and b_ai1.get("source") == "AI_TOOL_CALLS",
                st_ai1,
                f"source={b_ai1.get('source')}, tools={b_ai1.get('tools_used')}, eta={b_ai1.get('eta_minutes')}, answer={str(b_ai1.get('answer',''))[:160]}",
                "",
            ))

            st_ai2, b_ai2 = ask_ai("AI-2", oid, "Where is my rider?", che_cust["token"])
            self.record("M7-02", "M7", "Live AI support answers 'Where is my rider?' grounded in ETA", "200 AI_TOOL_CALLS with numeric eta_minutes", lambda: (
                st_ai2 == 200 and isinstance(b_ai2, dict) and b_ai2.get("eta_minutes") is not None and b_ai2.get("eta_minutes") >= 0 and b_ai2.get("source") == "AI_TOOL_CALLS",
                st_ai2,
                f"source={b_ai2.get('source')}, tools={b_ai2.get('tools_used')}, eta={b_ai2.get('eta_minutes')}, answer={str(b_ai2.get('answer',''))[:160]}",
                "",
            ))

            # Deliver order -> wait up to 4.0s for actual 'delivered' SSE event before disconnecting
            self.request("POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, token=che_rider["token"])
            deliv_deadline = time.perf_counter() + 4.0
            while time.perf_counter() < deliv_deadline:
                if any(e["event"] == "delivered" for e in sse_events):
                    break
                time.sleep(0.2)
            sse_stop.set()
            t_sse.join(timeout=3.0)

            ev_names = [e["event"] for e in sse_events]
            etas = [e["data"].get("eta_minutes") for e in sse_events if isinstance(e.get("data"), dict) and e["data"].get("eta_minutes") is not None]
            self.record("M5-04", "M5", "SSE emits status_changed, rider_assigned, location_updated, and delivered with ETA updates", "All lifecycle SSE events received", lambda: (
                "status_changed" in ev_names and "rider_assigned" in ev_names and "location_updated" in ev_names and "delivered" in ev_names,
                200,
                f"events={ev_names}, etas={etas}",
                "",
            ))

            # M5-05: Clean SSE reconnection receives fresh DELIVERED snapshot
            def test_reconnect():
                conn = http.client.HTTPSConnection(self.host, self.port, timeout=10)
                conn.request("GET", f"/api/orders/{oid}/track", headers={"Authorization": f"Bearer {che_cust['token']}", "Accept": "text/event-stream"})
                resp = conn.getresponse()
                lines_r = []
                for _ in range(4):
                    lb = resp.fp.readline()
                    if not lb:
                        break
                    lines_r.append(lb.decode("utf-8", errors="replace").strip())
                conn.close()
                joined = "\n".join(lines_r)
                return resp.status == 200 and "snapshot" in joined and "DELIVERED" in joined, resp.status, joined[:160], ""
            self.record("M5-05", "M5", "SSE reconnection returns fresh DELIVERED snapshot", "200 snapshot DELIVERED", test_reconnect)

            # M5-06: Cancelled terminal SSE event
            st_oc, oc_b, _, _ = self.request("POST", "/api/orders", {"restaurant_id": che_rest["profile_id"], "total": 110.0, "delivery_lat": 13.095, "delivery_lng": 80.285}, token=che_cust["token"], headers={"Idempotency-Key": f"ssecanc-{self.run_tag}"})
            oc_id = oc_b["id"]
            canc_events = []
            canc_stop = threading.Event()
            def canc_reader():
                conn = http.client.HTTPSConnection(self.host, self.port, timeout=15)
                conn.request("GET", f"/api/orders/{oc_id}/track", headers={"Authorization": f"Bearer {che_cust['token']}", "Accept": "text/event-stream"})
                resp = conn.getresponse()
                ce = "message"
                while not canc_stop.is_set():
                    try:
                        lb = resp.fp.readline()
                    except Exception:
                        break
                    if not lb:
                        break
                    ln = lb.decode("utf-8", errors="replace").strip()
                    if ln.startswith("event:"):
                        ce = ln[6:].strip()
                    elif ln == "" and ce != "message":
                        canc_events.append(ce)
                        if ce == "cancelled":
                            break
                        ce = "message"
                conn.close()
            tc = threading.Thread(target=canc_reader, daemon=True)
            tc.start()
            time.sleep(1.2)
            self.request("POST", f"/api/orders/{oc_id}/status", {"status": "CANCELLED"}, token=che_cust["token"])
            c_dl = time.perf_counter() + 4.0
            while time.perf_counter() < c_dl and "cancelled" not in canc_events:
                time.sleep(0.2)
            canc_stop.set()
            tc.join(timeout=2.0)
            self.record("M5-06", "M5", "SSE emits cancelled terminal event on cancellation", "cancelled event received", lambda: ("cancelled" in canc_events, 200, f"events={canc_events}", ""))

            # Delivered AI
            st_ai3, b_ai3 = ask_ai("AI-3", oid, "Has my order been delivered?", che_cust["token"])
            self.record("M7-03", "M7", "AI support answers 'Has my order been delivered?' (eta=0)", "200 DELIVERED eta=0", lambda: (
                st_ai3 == 200 and b_ai3.get("status") == "DELIVERED" and b_ai3.get("eta_minutes") == 0 and b_ai3.get("source") in ("AI_TOOL_CALLS", "FACTUAL_FALLBACK"),
                st_ai3, f"source={b_ai3.get('source')}, tools={b_ai3.get('tools_used')}, eta={b_ai3.get('eta_minutes')}, answer={str(b_ai3.get('answer',''))[:160]}", "",
            ))

        st_ai4, b_ai4 = ask_ai("AI-4", phase3_info["cancelled_with_reason_id"], "Why was my order cancelled?", actors["cust_a"]["token"])
        self.record("M7-04", "M7", "AI support surfaces recorded cancellation reason", "200 includes 'Kitchen closed early'", lambda: (
            st_ai4 == 200 and "kitchen closed early" in str(b_ai4.get("answer", "")).lower(),
            st_ai4, f"source={b_ai4.get('source')}, tools={b_ai4.get('tools_used')}, answer={str(b_ai4.get('answer',''))[:180]}", "",
        ))

        st_ai5, b_ai5 = ask_ai("AI-5", phase3_info["cancelled_no_reason_id"], "Why is my order late?", actors["cust_a"]["token"])
        self.record("M7-05", "M7", "AI support answers 'Why is my order late?' without inventing reason on cancelled order", "200 CANCELLED without fabricated reason", lambda: (
            st_ai5 == 200 and b_ai5.get("status") == "CANCELLED" and b_ai5.get("eta_minutes") is None,
            st_ai5, f"source={b_ai5.get('source')}, tools={b_ai5.get('tools_used')}, answer={str(b_ai5.get('answer',''))[:180]}", "",
        ))

        self.record("M7-06", "M7", "Cross-customer AI support request rejected", "403", lambda: (
            lambda st, b, _, __: (st == 403, st, str(b), "")
        )(*self.request("POST", "/api/support/ask", {"order_id": oid, "question": "Where is my order?"}, token=che_cust2["token"])))

        self.record("M7-07", "M7", "Non-admin cannot access /api/support/ops/orders/{id}/delay", "403", lambda: (
            lambda st, b, _, __: (st == 403, st, str(b), "")
        )(*self.request("GET", f"/api/support/ops/orders/{oid}/delay", token=che_cust["token"])))

    # =========================================================================
    # PHASE 11: RATE LIMITING & PHASE 14: FINAL REGRESSION
    # =========================================================================
    def run_phase_11_and_14(self) -> None:
        print("\n=== PHASE 11 & 14: RATE LIMITING & FINAL REGRESSION ===")
        rl_rider = self.register_and_login("RIDER", "rlRider", capacity=1)
        got_429 = False
        retry_after = None
        err_body = None
        for i in range(65):
            st, b, _, hdrs = self.request("POST", f"/api/riders/{rl_rider['profile_id']}/location", {"lat": 18.52, "lng": 73.85}, token=rl_rider["token"])
            if st == 429:
                got_429 = True
                retry_after = hdrs.get("retry-after")
                err_body = b
                break
        self.record("RL-01", "RL", "Bounded rate-limit test triggers HTTP 429 + Retry-After + ErrorResponse", "429 with Retry-After header", lambda: (
            got_429 and retry_after is not None and isinstance(err_body, dict) and err_body.get("code") == "RATE_LIMIT_EXCEEDED",
            429 if got_429 else 200,
            f"retry_after={retry_after}, body={err_body}",
            "",
        ))

        # Phase 14 final regression
        self.record("REG-01", "REG", "Final /health check returns 200 UP after all functional tests", "200 UP", lambda: (
            lambda st, b, _, __: (st == 200 and b.get("status") == "UP", st, str(b), "")
        )(*self.request("GET", "/health")))

    # =========================================================================
    # TARGETED 15-STEP PRODUCTION SMOKE MODE
    # =========================================================================
    def run_smoke_mode(self) -> None:
        print("\n=== TARGETED 15-STEP PRODUCTION SMOKE MODE ===")
        self.record("SMK-01", "PRE", "GET /health returns 200 UP", "200 UP", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "UP", st, str(b), ""))(*self.request("GET", "/health")))

        ev = {}
        def step_eval():
            nonlocal ev
            st, b, _, _ = self.request("POST", "/api/eval/actors", {"riders": 1, "restaurants": 1, "customers": 1, "near": {"lat": 15.2993, "lng": 74.1240}, "rider_capacity": 2})
            ev = b if isinstance(b, dict) else {}
            return st in (200, 201) and len(ev.get("riders", [])) == 1, st, f"actors_ok={bool(ev)}", ""
        self.record("SMK-02", "M1", "POST /api/eval/actors creates isolated smoke actors", "200/201", step_eval)

        cust, rest, rider = ev["customers"][0], ev["restaurants"][0], ev["riders"][0]
        self.record("SMK-03", "M1", "Customer authentication (/api/auth/me)", "200 CUSTOMER", lambda: (lambda st, b, _, __: (st == 200 and b.get("role") == "CUSTOMER", st, str(b), ""))(*self.request("GET", "/api/auth/me", token=cust["token"])))

        oid = None
        def step_order():
            nonlocal oid
            st, b, _, _ = self.request("POST", "/api/orders", {"restaurant_id": rest["id"], "total": 250.0, "delivery_lat": 15.3050, "delivery_lng": 74.1300}, token=cust["token"], headers={"Idempotency-Key": f"smk-{self.run_tag}"})
            oid = b.get("id") if isinstance(b, dict) else None
            return st == 201 and bool(oid), st, f"order_id={oid}", ""
        self.record("SMK-04", "M2", "Order creation (POST /api/orders)", "201 PLACED", step_order)

        raw_p, sig_p = self.sign_webhook({"id": f"evt_smk_{self.run_tag}", "type": "payment.succeeded", "data": {"order_id": oid, "amount": 250.0}})
        pay_ok = self.record("SMK-05", "M6", "Valid signed payment webhook", "200", lambda: (lambda st, b, _, __: (st == 200, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_p, headers={"X-Signature": sig_p})))
        if not pay_ok:
            for sid, req, desc in [
                ("SMK-06", "M6", "Payment replay rejected (409)"),
                ("SMK-07", "M2", "Restaurant ACCEPTED"),
                ("SMK-08", "M2", "Restaurant READY"),
                ("SMK-09", "M3", "Rider location ping"),
                ("SMK-10", "M4", "Offer retrieval"),
                ("SMK-11", "M4", "Offer acceptance"),
                ("SMK-12", "M5", "SSE tracking"),
                ("SMK-13", "M2", "PICKED_UP"),
                ("SMK-14", "M2", "DELIVERED"),
                ("SMK-15", "M7", "Customer support verification"),
            ]:
                self.blocked(sid, req, desc, "Success", "Blocked by failed payment webhook (SMK-05)")
            return

        self.record("SMK-06", "M6", "Payment replay rejected (409)", "409", lambda: (lambda st, b, _, __: (st == 409, st, str(b), ""))(*self.request("POST", "/api/payments/webhook", raw_bytes=raw_p, headers={"X-Signature": sig_p})))
        self.record("SMK-07", "M2", "Restaurant ACCEPTED", "200 ACCEPTED", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "ACCEPTED", st, str(b.get("status")), ""))(*self.request("POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=rest["token"])))
        self.record("SMK-08", "M2", "Restaurant READY", "200 READY", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "READY", st, str(b.get("status")), ""))(*self.request("POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=rest["token"])))
        self.record("SMK-09", "M3", "Rider location ping", "200", lambda: (lambda st, b, _, __: (st == 200, st, str(b), ""))(*self.request("POST", f"/api/riders/{rider['id']}/location", {"lat": 15.2995, "lng": 74.1242}, token=rider["token"])))

        off_id = None
        def step_offer():
            nonlocal off_id
            off_id, ms = self.poll_offer_for_rider(rider["id"], rider["token"], oid, timeout_s=12.0)
            return bool(off_id), 200 if off_id else 404, f"offer_id={off_id}, ms={ms}", ""
        self.record("SMK-10", "M4", "Offer retrieval", "Offer received", step_offer)
        self.record("SMK-11", "M4", "Offer acceptance", "200", lambda: (lambda st, b, _, __: (st == 200, st, str(b), ""))(*self.request("POST", f"/api/riders/{rider['id']}/offers/{off_id}/accept", token=rider["token"])) if off_id else (False, 404, "No offer", ""))

        def step_sse():
            conn = http.client.HTTPSConnection(self.host, self.port, timeout=15) if self.scheme == "https" else http.client.HTTPConnection(self.host, self.port, timeout=15)
            conn.request("GET", f"/api/orders/{oid}/track", headers={"Authorization": f"Bearer {cust['token']}", "Accept": "text/event-stream"})
            resp = conn.getresponse()
            line = resp.fp.readline().decode("utf-8", errors="replace").strip()
            conn.close()
            return resp.status == 200 and "text/event-stream" in resp.getheader("Content-Type", "") and bool(line), resp.status, line, ""
        self.record("SMK-12", "M5", "SSE tracking stream opens with snapshot", "200 text/event-stream", step_sse)
        self.record("SMK-13", "M2", "PICKED_UP", "200 PICKED_UP", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "PICKED_UP", st, str(b.get("status")), ""))(*self.request("POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=rider["token"])))
        self.record("SMK-14", "M2", "DELIVERED", "200 DELIVERED", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "DELIVERED", st, str(b.get("status")), ""))(*self.request("POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, token=rider["token"])))
        self.record("SMK-15", "M7", "Customer support verification", "200 DELIVERED", lambda: (lambda st, b, _, __: (st == 200 and b.get("status") == "DELIVERED", st, f"source={b.get('source')}, status={b.get('status')}", ""))(*self.request("POST", "/api/support/ask", {"order_id": oid, "question": "Has my order been delivered?"}, token=cust["token"], timeout=30.0)))

    # =========================================================================
    # TARGETED ADMIN-ONLY MODE (--mode admin)
    # =========================================================================
    def run_admin_mode(self) -> None:
        print("\n=== TARGETED ADMIN VERIFICATION MODE ===")
        ev = {}
        st_ev, b_ev, _, _ = self.request("POST", "/api/eval/actors", {"riders": 0, "restaurants": 1, "customers": 1, "near": {"lat": 15.2993, "lng": 74.1240}})
        ev = b_ev if isinstance(b_ev, dict) else {}
        oid = None
        cust_tok = None
        if st_ev in (200, 201) and ev.get("customers") and ev.get("restaurants"):
            cust_tok = ev["customers"][0]["token"]
            rest_id = ev["restaurants"][0]["id"]
            st_o, b_o, _, _ = self.request("POST", "/api/orders", {"restaurant_id": rest_id, "total": 180.0, "delivery_lat": 15.3050, "delivery_lng": 74.1300}, token=cust_tok, headers={"Idempotency-Key": f"adm-{self.run_tag}"})
            if st_o == 201 and isinstance(b_o, dict):
                oid = b_o.get("id")

        # 5. Non-admin access rejection
        if cust_tok and oid:
            self.record("ADM-05", "M1", "Non-admin rejected from /api/support/ops/metrics", "403 Forbidden",
                        lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("GET", "/api/support/ops/metrics", token=cust_tok)))
            self.record("ADM-06", "M7", "Non-admin rejected from /api/support/ops/orders/{id}/delay", "403 Forbidden",
                        lambda: (lambda st, b, _, __: (st == 403, st, str(b), ""))(*self.request("GET", f"/api/support/ops/orders/{oid}/delay", token=cust_tok)))
        else:
            self.blocked("ADM-05", "M1", "Non-admin rejected from /api/support/ops/metrics", "403 Forbidden", "Failed to provision synthetic order for admin rejection check")

        if not (self.admin_email and self.admin_password):
            for tid, desc in [
                ("ADM-01", "POST /api/auth/login as ADMIN"),
                ("ADM-02", "GET /api/auth/me verifies ADMIN role"),
                ("ADM-03", "GET /api/support/ops/metrics"),
                ("ADM-04", "GET /api/support/ops/orders/{id}/delay"),
            ]:
                self.blocked(tid, "M1", desc, "200 ADMIN", "QA_ADMIN_EMAIL / QA_ADMIN_PASSWORD not provided; ADMIN_SEED_ENABLED=false in production.")
            return

        tok = None
        def step_login():
            nonlocal tok
            st, b, _, _ = self.request("POST", "/api/auth/login", {"email": self.admin_email, "password": self.admin_password})
            tok = b.get("token") if isinstance(b, dict) else None
            return st == 200 and bool(tok), st, f"token_received={bool(tok)}", ""
        if not self.record("ADM-01", "M1", "POST /api/auth/login as ADMIN", "200 JWT", step_login):
            return
        self.record("ADM-02", "M1", "GET /api/auth/me verifies ADMIN role", "200 ADMIN",
                    lambda: (lambda st, b, _, __: (st == 200 and b.get("role") == "ADMIN", st, f"role={b.get('role') if isinstance(b, dict) else b}", ""))(*self.request("GET", "/api/auth/me", token=tok)))
        self.record("ADM-03", "M7", "GET /api/support/ops/metrics", "200 JSON",
                    lambda: (lambda st, b, _, __: (st == 200 and isinstance(b, dict), st, f"keys={list(b.keys()) if isinstance(b, dict) else b}", ""))(*self.request("GET", "/api/support/ops/metrics", token=tok)))
        if oid:
            self.record("ADM-04", "M7", "GET /api/support/ops/orders/{id}/delay", "200 JSON",
                        lambda: (lambda st, b, _, __: (st == 200 and isinstance(b, dict) and "delay_reason" in b, st, str(b), ""))(*self.request("GET", f"/api/support/ops/orders/{oid}/delay", token=tok)))
        else:
            self.blocked("ADM-04", "M7", "GET /api/support/ops/orders/{id}/delay", "200 JSON", "No synthetic order ID available")

    # =========================================================================
    # TARGETED AI-ONLY MODE (--mode ai)
    # =========================================================================
    def run_ai_mode(self) -> None:
        print("\n=== TARGETED PACED AI VERIFICATION MODE ===")
        st_ev, b_ev, _, _ = self.request("POST", "/api/eval/actors", {"riders": 1, "restaurants": 1, "customers": 1, "near": {"lat": 15.2993, "lng": 74.1240}, "rider_capacity": 2})
        if st_ev not in (200, 201) or not isinstance(b_ev, dict):
            self.blocked("AI-00", "M7", "Provision isolated AI test actors", "200", f"Eval actors failed: {st_ev}")
            return
        cust, rest, rider = b_ev["customers"][0], b_ev["restaurants"][0], b_ev["riders"][0]
        st_o, b_o, _, _ = self.request("POST", "/api/orders", {"restaurant_id": rest["id"], "total": 260.0, "delivery_lat": 15.3050, "delivery_lng": 74.1300}, token=cust["token"], headers={"Idempotency-Key": f"ai-{self.run_tag}"})
        oid = b_o.get("id") if st_o == 201 and isinstance(b_o, dict) else None
        if not oid:
            self.blocked("AI-00", "M7", "Create isolated AI test order", "201", f"Order create failed: {st_o}")
            return

        raw_p, sig_p = self.sign_webhook({"id": f"evt_ai_{self.run_tag}", "type": "payment.succeeded", "data": {"order_id": oid, "amount": 260.0}})
        self.request("POST", "/api/payments/webhook", raw_bytes=raw_p, headers={"X-Signature": sig_p})
        self.request("POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=rest["token"])
        self.request("POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=rest["token"])
        self.request("POST", f"/api/riders/{rider['id']}/location", {"lat": 15.2995, "lng": 74.1242}, token=rider["token"])
        off_id, _ = self.poll_offer_for_rider(rider["id"], rider["token"], oid, timeout_s=12.0)
        if not off_id:
            self.blocked("AI-00", "M7", "Assign rider for PICKED_UP AI test", "200", "Offer not received within 12s")
            return
        self.request("POST", f"/api/riders/{rider['id']}/offers/{off_id}/accept", token=rider["token"])
        st_pu, _, _, _ = self.request("POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=rider["token"])
        if st_pu != 200:
            self.blocked("AI-00", "M7", "Transition order to PICKED_UP", "200", f"PICKED_UP failed: {st_pu}")
            return

        questions = [
            ("AI-01", "Where is my order?"),
            ("AI-02", "Where is my rider?"),
            ("AI-03", "Why is my order late?"),
        ]
        for idx, (tid, q) in enumerate(questions):
            if idx > 0:
                time.sleep(3.5)
            def ask_once(question=q):
                t0 = time.perf_counter()
                st, b, _, hdrs = self.request("POST", "/api/support/ask", {"order_id": oid, "question": question}, token=cust["token"], timeout=35.0)
                ms = round((time.perf_counter() - t0) * 1000.0, 1)
                if not isinstance(b, dict):
                    return False, st, f"non_json_body latency_ms={ms}", ""
                src = b.get("source")
                tools = b.get("tools_used") or []
                status_val = b.get("status")
                eta_val = b.get("eta_minutes")
                delay_val = b.get("delay_reason")
                rl_rem = hdrs.get("x-ratelimit-remaining") or hdrs.get("retry-after") or "n/a"
                self.metrics["ai_calls"].append({
                    "id": tid, "question": question, "http_status": st,
                    "source": src, "tools_used": tools, "status": status_val,
                    "eta_minutes": eta_val, "delay_reason": delay_val,
                    "latency_ms": ms, "rate_limit_header": rl_rem,
                })
                ok = (st == 200 and src == "AI_TOOL_CALLS" and len(tools) >= 1 and status_val == "PICKED_UP")
                return ok, st, f"source={src}, tools={tools}, status={status_val}, eta={eta_val}, delay={delay_val}, latency_ms={ms}", ""
            self.record(tid, "M7", f"Paced PICKED_UP AI support: '{q}'", "200 AI_TOOL_CALLS", ask_once)

    def write_reports(self, out_json: Path, out_md: Path) -> None:
        out_json.parent.mkdir(parents=True, exist_ok=True)
        summary = {
            "total": len(self.results),
            "passed": sum(1 for r in self.results if r.status == "PASS"),
            "failed": sum(1 for r in self.results if r.status == "FAIL"),
            "blocked": sum(1 for r in self.results if r.status == "BLOCKED"),
            "not_run": sum(1 for r in self.results if r.status == "NOT RUN"),
        }
        payload = {"summary": summary, "metrics": self.metrics, "results": [asdict(r) for r in self.results]}
        out_json.write_text(json.dumps(payload, indent=2), encoding="utf-8")

        lines = [
            "# Production E2E Verification Report",
            "",
            f"- **Target**: `{self.base_url}`",
            f"- **Run Tag**: `{self.run_tag}`",
            f"- **Timestamp (UTC)**: `{self.metrics['started_at_utc']}`",
            f"- **Summary**: **{summary['passed']} PASS**, **{summary['failed']} FAIL**, **{summary['blocked']} BLOCKED**, **{summary['not_run']} NOT RUN** (Total: {summary['total']})",
            "",
            "| Test ID | Req | Description | Status | HTTP | Duration (ms) | Actual / Evidence |",
            "|---|---|---|---|---|---:|---|",
        ]
        for r in self.results:
            act = r.actual.replace("|", "\\|").replace("\n", " ")[:180]
            lines.append(f"| {r.test_id} | {r.requirement_id} | {r.description} | **{r.status}** | {r.http_status} | {r.duration_ms} | {act} |")
        out_md.write_text("\n".join(lines) + "\n", encoding="utf-8")
        print(f"\nSUMMARY: {summary}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Tomato Live Azure Production E2E Verification")
    parser.add_argument("--base-url", default="https://tomato-live-amit26.eastasia.cloudapp.azure.com")
    parser.add_argument("--webhook-secret", default=os.environ.get("PAYMENT_WEBHOOK_SECRET", "whsec_aiopen_r2_test"))
    parser.add_argument("--skip-slow", action="store_true", help="Skip 30s timeout and 65s offline tests")
    parser.add_argument("--mode", choices=["full", "smoke", "admin", "ai"], default="full", help="full suite, 15-step smoke, admin-only, or paced ai-only mode")
    parser.add_argument("--out-json", default="")
    parser.add_argument("--out-md", default="")
    args = parser.parse_args()

    runner = ProductionE2ERunner(args.base_url, args.webhook_secret, skip_slow=args.skip_slow)
    out_json = Path(args.out_json) if args.out_json else Path(f"reports/production_e2e_results_{runner.run_tag}.json")
    out_md = Path(args.out_md) if args.out_md else Path(f"reports/PRODUCTION_E2E_REPORT_{runner.run_tag}.md")

    if args.mode == "smoke":
        runner.run_smoke_mode()
    elif args.mode == "admin":
        runner.run_admin_mode()
    elif args.mode == "ai":
        runner.run_ai_mode()
    else:
        runner.run_phase_0()
        actors = runner.run_phase_1_and_2()
        p3 = runner.run_phase_3_and_4(actors)
        runner.run_phase_5_and_6(actors)
        runner.run_phase_7()
        runner.run_phase_8_9_10(actors, p3)
        runner.run_phase_11_and_14()
    runner.write_reports(out_json, out_md)
    failed = sum(1 for r in runner.results if r.status == "FAIL")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
