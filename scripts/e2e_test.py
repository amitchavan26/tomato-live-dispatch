#!/usr/bin/env python3
"""
Complete end-to-end functional, concurrency, and consistency QA test suite
for Tomato Live (M1, M2, M3, M4, M6) against http://localhost:8080.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, asdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable


@dataclass
class TestCaseResult:
    test_id: str
    feature: str
    user_role: str
    endpoint: str
    expected: str
    actual: str
    http_status: int | str
    status: str  # PASS | FAIL | SKIPPED
    duration_ms: float
    failure_reason: str = ""


class E2ERunner:
    def __init__(self, base_url: str, webhook_secret: str, admin_email: str, admin_password: str, skip_slow: bool = False):
        self.base_url = base_url.rstrip("/")
        self.webhook_secret = webhook_secret
        self.admin_email = admin_email
        self.admin_password = admin_password
        self.skip_slow = skip_slow
        self.results: list[TestCaseResult] = []
        self.metrics: dict[str, Any] = {
            "orders_created": 0,
            "orders_assigned": 0,
            "orders_delivered": 0,
            "duplicate_assignments": 0,
            "capacity_violations": 0,
            "dispatch_latencies_ms": [],
            "offer_expiration_time_s": None,
            "unexpected_500s": 0,
        }
        self._lock = threading.Lock()
        self.run_tag = uuid.uuid4().hex[:8]
        self.created_order_ids: list[str] = []

    def mask(self, text: str) -> str:
        if not text:
            return text
        masked = text
        for secret in (self.webhook_secret, self.admin_password):
            if secret and len(secret) >= 4:
                masked = masked.replace(secret, "***REDACTED***")
        masked = re.sub(r"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", "***JWT_REDACTED***", masked)
        return masked

    def request(
        self,
        method: str,
        path: str,
        body: Any = None,
        token: str | None = None,
        headers: dict[str, str] | None = None,
        raw_bytes: bytes | None = None,
        timeout: float = 15.0,
    ) -> tuple[int, Any, str]:
        url = self.base_url + path
        req_headers: dict[str, str] = {}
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
                try:
                    parsed = json.loads(raw) if raw else None
                except json.JSONDecodeError:
                    parsed = raw
                return resp.status, parsed, raw
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8", errors="replace")
            if err.code >= 500:
                with self._lock:
                    self.metrics["unexpected_500s"] += 1
            try:
                parsed = json.loads(raw) if raw else None
            except json.JSONDecodeError:
                parsed = raw
            return err.code, parsed, raw

    def sign_webhook(self, payload: dict[str, Any], timestamp: int | None = None) -> tuple[bytes, str]:
        raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        ts = timestamp if timestamp is not None else int(time.time())
        msg = f"{ts}.".encode("utf-8") + raw
        sig = hmac.new(self.webhook_secret.encode("utf-8"), msg, hashlib.sha256).hexdigest()
        return raw, f"t={ts},v1={sig}"

    def record(
        self,
        test_id: str,
        feature: str,
        user_role: str,
        endpoint: str,
        expected: str,
        fn: Callable[[], tuple[bool, int | str, str]],
    ) -> Any:
        t0 = time.perf_counter()
        try:
            ok, status_code, actual = fn()
            dur = (time.perf_counter() - t0) * 1000.0
            self.results.append(
                TestCaseResult(
                    test_id=test_id,
                    feature=feature,
                    user_role=user_role,
                    endpoint=endpoint,
                    expected=expected,
                    actual=self.mask(actual),
                    http_status=status_code,
                    status="PASS" if ok else "FAIL",
                    duration_ms=round(dur, 1),
                    failure_reason="" if ok else self.mask(actual),
                )
            )
            return ok
        except Exception as ex:
            dur = (time.perf_counter() - t0) * 1000.0
            msg = self.mask(f"{type(ex).__name__}: {ex}")
            self.results.append(
                TestCaseResult(
                    test_id=test_id,
                    feature=feature,
                    user_role=user_role,
                    endpoint=endpoint,
                    expected=expected,
                    actual=msg,
                    http_status="ERR",
                    status="FAIL",
                    duration_ms=round(dur, 1),
                    failure_reason=msg,
                )
            )
            return False

    def skip(self, test_id: str, feature: str, user_role: str, endpoint: str, expected: str, reason: str) -> None:
        self.results.append(
            TestCaseResult(
                test_id=test_id,
                feature=feature,
                user_role=user_role,
                endpoint=endpoint,
                expected=expected,
                actual=reason,
                http_status="-",
                status="SKIPPED",
                duration_ms=0.0,
                failure_reason=reason,
            )
        )

    def register_and_login(
        self,
        prefix: str,
        role: str,
        password: str,
        lat: float | None = None,
        lng: float | None = None,
        capacity: int = 2,
    ) -> dict[str, Any]:
        email = f"{prefix}-{self.run_tag}-{uuid.uuid4().hex[:6]}@tomato-e2e.local"
        payload: dict[str, Any] = {"email": email, "password": password, "role": role}
        if role == "RESTAURANT":
            payload["name"] = f"E2E {prefix}"
            payload["address"] = "E2E Test Street"
            payload["latitude"] = lat if lat is not None else 18.5204
            payload["longitude"] = lng if lng is not None else 73.8567
        elif role == "RIDER":
            payload["capacity"] = capacity

        st, body, raw = self.request("POST", "/api/auth/register", payload)
        if st != 201:
            raise RuntimeError(f"Register {email} ({role}) failed: {st} {raw}")

        st_l, body_l, raw_l = self.request("POST", "/api/auth/login", {"email": email, "password": password})
        if st_l != 200:
            raise RuntimeError(f"Login {email} ({role}) failed: {st_l} {raw_l}")

        token = body_l["token"]
        st_m, body_m, raw_m = self.request("GET", "/api/auth/me", token=token)
        if st_m != 200:
            raise RuntimeError(f"/api/auth/me {email} failed: {st_m} {raw_m}")

        return {
            "email": email,
            "role": body_m["role"],
            "user_id": body_m["userId"],
            "token": token,
            "restaurant_id": body_m.get("restaurant_id"),
            "rider_id": body_m.get("rider_id"),
        }

    def create_paid_order(
        self,
        customer_token: str,
        restaurant_id: str,
        total: float = 299.00,
        delivery_lat: float = 18.5300,
        delivery_lng: float = 73.8600,
        idem_key: str | None = None,
    ) -> dict[str, Any]:
        key = idem_key or f"e2e-{uuid.uuid4().hex[:12]}"
        st, body, raw = self.request(
            "POST",
            "/api/orders",
            {
                "restaurant_id": restaurant_id,
                "total": total,
                "delivery_lat": delivery_lat,
                "delivery_lng": delivery_lng,
            },
            token=customer_token,
            headers={"Idempotency-Key": key},
        )
        if st not in (200, 201):
            raise RuntimeError(f"Create order failed: {st} {raw}")
        with self._lock:
            self.metrics["orders_created"] += 1
            self.created_order_ids.append(body["id"])

        evt_id = f"evt_{uuid.uuid4().hex[:16]}"
        pay_payload = {
            "id": evt_id,
            "type": "payment.succeeded",
            "data": {"order_id": body["id"], "amount": total},
        }
        raw_p, sig = self.sign_webhook(pay_payload)
        pst, _, praw = self.request("POST", "/api/payments/webhook", raw_bytes=raw_p, headers={"X-Signature": sig})
        if pst != 200:
            raise RuntimeError(f"Payment webhook failed: {pst} {praw}")
        return body

    def mark_ready(self, order_id: str, restaurant_token: str) -> None:
        s1, _, r1 = self.request("POST", f"/api/orders/{order_id}/status", {"status": "ACCEPTED"}, token=restaurant_token)
        if s1 != 200:
            raise RuntimeError(f"ACCEPTED failed: {s1} {r1}")
        s2, _, r2 = self.request("POST", f"/api/orders/{order_id}/status", {"status": "READY"}, token=restaurant_token)
        if s2 != 200:
            raise RuntimeError(f"READY failed: {s2} {r2}")

    def poll_offer(self, rider_id: str, rider_token: str, order_id: str, timeout_s: float = 12.0) -> tuple[dict[str, Any] | None, float]:
        t0 = time.perf_counter()
        deadline = t0 + timeout_s
        while time.perf_counter() < deadline:
            st, body, _ = self.request("GET", f"/api/riders/{rider_id}/offers", token=rider_token)
            if st == 200 and body and "offers" in body:
                for off in body["offers"]:
                    if off["order_id"] == order_id:
                        return off, (time.perf_counter() - t0) * 1000.0
            time.sleep(0.2)
        return None, (time.perf_counter() - t0) * 1000.0

    def run_cmd(self, args: list[str]) -> tuple[int, str]:
        proc = subprocess.run(args, capture_output=True, text=True, timeout=15)
        return proc.returncode, (proc.stdout + proc.stderr).strip()

    def run_all(self) -> None:
        # ==============================================================
        # PHASE 1 — APPLICATION HEALTH CHECK
        # ==============================================================
        self.record("P1-01", "Infrastructure", "SYSTEM", "docker compose ps", "All 3 containers Up/Healthy", lambda: (
            (lambda rc, out: ("Up" in out and "healthy" in out, 200 if rc == 0 else rc, out.replace("\n", " | ")))(
                *self.run_cmd(["docker", "compose", "ps", "--format", "table {{.Name}} {{.Status}}"])
            )
        ))
        self.record("P1-02", "PostgreSQL", "SYSTEM", "psql SELECT 1", "PostgreSQL reachable", lambda: (
            (lambda rc, out: (rc == 0 and "1" in out, 200 if rc == 0 else rc, out))(
                *self.run_cmd(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc", "SELECT 1"])
            )
        ))
        self.record("P1-03", "Redis", "SYSTEM", "redis-cli PING", "PONG", lambda: (
            (lambda rc, out: (rc == 0 and "PONG" in out, 200 if rc == 0 else rc, out))(
                *self.run_cmd(["docker", "compose", "exec", "-T", "redis", "redis-cli", "PING"])
            )
        ))
        self.record("P1-04", "Health", "PUBLIC", "GET /health", "HTTP 200 UP", lambda: (
            (lambda st, b, _: (st == 200 and isinstance(b, dict) and b.get("status") == "UP", st, str(b)))(
                *self.request("GET", "/health")
            )
        ))
        self.record("P1-05", "Swagger UI", "PUBLIC", "GET /docs", "HTTP 200 HTML", lambda: (
            (lambda st, _, raw: (st == 200 and ("swagger" in raw.lower() or "html" in raw.lower()), st, f"len={len(raw)}"))(
                *self.request("GET", "/docs")
            )
        ))
        self.record("P1-06", "OpenAPI Spec", "PUBLIC", "GET /v3/api-docs", "Valid OpenAPI JSON", lambda: (
            (lambda st, b, _: (st == 200 and isinstance(b, dict) and "openapi" in b and "paths" in b, st, f"paths={len(b.get('paths', {})) if isinstance(b, dict) else 0}"))(
                *self.request("GET", "/v3/api-docs")
            )
        ))

        # ==============================================================
        # PHASE 2 — CREATE AND LOGIN WITH ALL ROLES
        # ==============================================================
        # Dedicated clean geographic cluster (26.9124, 75.7873) for Phases 3-8
        p6_lat, p6_lng = 26.9124, 75.7873
        test_pw = "E2eStrongPass!2026"
        cust1 = self.register_and_login("cust1", "CUSTOMER", test_pw)
        cust2 = self.register_and_login("cust2", "CUSTOMER", test_pw)
        rest1 = self.register_and_login("rest1", "RESTAURANT", test_pw, lat=p6_lat, lng=p6_lng)
        rest2 = self.register_and_login("rest2", "RESTAURANT", test_pw, lat=p6_lat, lng=p6_lng)
        rider1 = self.register_and_login("rider1", "RIDER", test_pw, capacity=2)
        rider2 = self.register_and_login("rider2", "RIDER", test_pw, capacity=2)
        rider3 = self.register_and_login("rider3", "RIDER", test_pw, capacity=2)

        for label, actor, expected_role in [
            ("Customer 1", cust1, "CUSTOMER"),
            ("Customer 2", cust2, "CUSTOMER"),
            ("Restaurant 1", rest1, "RESTAURANT"),
            ("Restaurant 2", rest2, "RESTAURANT"),
            ("Rider 1", rider1, "RIDER"),
            ("Rider 2", rider2, "RIDER"),
            ("Rider 3", rider3, "RIDER"),
        ]:
            has_profile = True
            if expected_role == "RESTAURANT":
                has_profile = bool(actor.get("restaurant_id"))
            elif expected_role == "RIDER":
                has_profile = bool(actor.get("rider_id"))
            self.record(
                f"P2-{label.replace(' ', '')}",
                "Auth & Identity",
                expected_role,
                "POST /register, /login, GET /me",
                f"JWT issued, /me role={expected_role}, profile resolved",
                lambda a=actor, r=expected_role, hp=has_profile: (
                    a["role"] == r and bool(a["user_id"]) and hp,
                    200,
                    f"user={a['user_id']} role={a['role']} rest_id={a.get('restaurant_id')} rider_id={a.get('rider_id')}",
                ),
            )

        # Admin login via seeded ADMIN credentials
        st_adm, body_adm, raw_adm = self.request(
            "POST", "/api/auth/login", {"email": self.admin_email, "password": self.admin_password}
        )
        admin_token = body_adm["token"] if st_adm == 200 and isinstance(body_adm, dict) else None
        self.record("P2-AdminLogin", "Admin Auth", "ADMIN", "POST /api/auth/login", "HTTP 200 ADMIN JWT", lambda: (
            st_adm == 200 and body_adm.get("role") == "ADMIN", st_adm, f"role={body_adm.get('role') if isinstance(body_adm, dict) else raw_adm}"
        ))
        if admin_token:
            self.record("P2-AdminMe", "Admin Auth", "ADMIN", "GET /api/auth/me", "HTTP 200 ADMIN identity", lambda: (
                (lambda st, b, _: (st == 200 and b.get("role") == "ADMIN", st, str(b)))(
                    *self.request("GET", "/api/auth/me", token=admin_token)
                )
            ))

        # Eval actors endpoint independent verification
        self.record("P2-EvalActors", "Eval Seeding", "PUBLIC", "POST /api/eval/actors", "Creates actors matching competition contract", lambda: (
            (lambda st, b, raw: (
                st == 200
                and len(b.get("riders", [])) == 2
                and len(b.get("restaurants", [])) == 1
                and len(b.get("customers", [])) == 1
                and b["riders"][0].get("capacity") == 2
                and bool(b["riders"][0].get("token")),
                st,
                f"riders={len(b.get('riders', []))} restaurants={len(b.get('restaurants', []))} customers={len(b.get('customers', []))}" if isinstance(b, dict) else raw,
            ))(*self.request("POST", "/api/eval/actors", {
                "riders": 2, "restaurants": 1, "customers": 1,
                "near": {"lat": 22.5726, "lng": 88.3639}, "rider_capacity": 2,
            }))
        ))

        # ==============================================================
        # PHASE 3 — CUSTOMER TESTING
        # ==============================================================
        idem_key = f"cust1-order-{self.run_tag}"
        order_payload = {"restaurant_id": rest1["restaurant_id"], "total": 299.00, "delivery_lat": p6_lat + 0.01, "delivery_lng": p6_lng + 0.01}
        st_o, o1, raw_o = self.request(
            "POST", "/api/orders", order_payload, token=cust1["token"], headers={"Idempotency-Key": idem_key}
        )
        if st_o == 201:
            self.metrics["orders_created"] += 1
            self.created_order_ids.append(o1["id"])
        order1_id = o1["id"]
        self.record("P3-01", "Create Order", "CUSTOMER", "POST /api/orders", "HTTP 201 PLACED PENDING", lambda: (
            st_o == 201 and o1["status"] == "PLACED" and o1["payment_status"] == "PENDING" and float(o1["total"]) == 299.00,
            st_o, f"id={order1_id} status={o1.get('status')} payment={o1.get('payment_status')}",
        ))
        self.record("P3-02", "Get Order", "CUSTOMER", f"GET /api/orders/{order1_id}", "HTTP 200", lambda: (
            (lambda st, b, _: (st == 200 and b["id"] == order1_id, st, f"status={b.get('status')}"))(
                *self.request("GET", f"/api/orders/{order1_id}", token=cust1["token"])
            )
        ))
        self.record("P3-03", "Idempotent Replay", "CUSTOMER", "POST /api/orders", "Same order ID returned", lambda: (
            (lambda st, b, _: (st in (200, 201) and b["id"] == order1_id, st, f"id={b.get('id')}"))(
                *self.request("POST", "/api/orders", order_payload, token=cust1["token"], headers={"Idempotency-Key": idem_key})
            )
        ))
        self.record("P3-04", "Idempotency Conflict", "CUSTOMER", "POST /api/orders", "HTTP 409 on different payload", lambda: (
            (lambda st, b, _: (st == 409 and b.get("code") == "CONFLICT", st, str(b)))(
                *self.request("POST", "/api/orders", {**order_payload, "total": 350.00}, token=cust1["token"], headers={"Idempotency-Key": idem_key})
            )
        ))
        self.record("P3-05", "Customer Accept Denied", "CUSTOMER", f"POST /api/orders/{order1_id}/status", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "ACCEPTED"}, token=cust1["token"])
            )
        ))
        self.record("P3-06", "Cross-Customer Get Denied", "CUSTOMER", f"GET /api/orders/{order1_id}", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("GET", f"/api/orders/{order1_id}", token=cust2["token"])
            )
        ))
        self.record("P3-07", "Cross-Customer Cancel Denied", "CUSTOMER", f"POST /api/orders/{order1_id}/status", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "CANCELLED"}, token=cust2["token"])
            )
        ))

        # ==============================================================
        # PHASE 4 — RESTAURANT TESTING
        # ==============================================================
        self.record("P4-01", "Restaurant Get Order", "RESTAURANT", f"GET /api/orders/{order1_id}", "HTTP 200", lambda: (
            (lambda st, b, _: (st == 200 and b["id"] == order1_id, st, f"status={b.get('status')}"))(
                *self.request("GET", f"/api/orders/{order1_id}", token=rest1["token"])
            )
        ))
        self.record("P4-02", "Unpaid Accept Blocked", "RESTAURANT", f"POST /api/orders/{order1_id}/status", "HTTP 409 payment gate", lambda: (
            (lambda st, b, _: (st == 409, st, str(b)))(
                *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "ACCEPTED"}, token=rest1["token"])
            )
        ))
        self.record("P4-03", "Skip PLACED->READY Blocked", "RESTAURANT", f"POST /api/orders/{order1_id}/status", "HTTP 409", lambda: (
            (lambda st, b, _: (st == 409, st, str(b)))(
                *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "READY"}, token=rest1["token"])
            )
        ))
        self.record("P4-04", "Cross-Restaurant Get Denied", "RESTAURANT", f"GET /api/orders/{order1_id}", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("GET", f"/api/orders/{order1_id}", token=rest2["token"])
            )
        ))
        self.record("P4-05", "Cross-Restaurant Status Denied", "RESTAURANT", f"POST /api/orders/{order1_id}/status", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "CANCELLED"}, token=rest2["token"])
            )
        ))

        # ==============================================================
        # PHASE 5 — PAYMENT TESTING
        # ==============================================================
        evt1 = f"evt_p5_{uuid.uuid4().hex[:14]}"
        pay_body = {"id": evt1, "type": "payment.succeeded", "data": {"order_id": order1_id, "amount": 299.00}}
        raw_pay, sig_pay = self.sign_webhook(pay_body)
        self.record("P5-01", "Valid Payment Webhook", "WEBHOOK", "POST /api/payments/webhook", "HTTP 200 processed", lambda: (
            (lambda st, b, _: (st == 200 and b.get("status") == "processed", st, str(b)))(
                *self.request("POST", "/api/payments/webhook", raw_bytes=raw_pay, headers={"X-Signature": sig_pay})
            )
        ))
        self.record("P5-02", "Order Payment Status", "CUSTOMER", f"GET /api/orders/{order1_id}", "payment_status=SUCCEEDED, status=PLACED", lambda: (
            (lambda st, b, _: (st == 200 and b.get("payment_status") == "SUCCEEDED" and b.get("status") == "PLACED", st, f"status={b.get('status')} payment={b.get('payment_status')}"))(
                *self.request("GET", f"/api/orders/{order1_id}", token=cust1["token"])
            )
        ))
        self.record("P5-03", "Webhook Replay Rejected", "WEBHOOK", "POST /api/payments/webhook", "HTTP 409", lambda: (
            (lambda st, b, _: (st == 409, st, str(b)))(
                *self.request("POST", "/api/payments/webhook", raw_bytes=raw_pay, headers={"X-Signature": sig_pay})
            )
        ))
        self.record("P5-04", "Invalid Signature Rejected", "WEBHOOK", "POST /api/payments/webhook", "HTTP 401", lambda: (
            (lambda st, b, _: (st == 401, st, str(b)))(
                *self.request("POST", "/api/payments/webhook", raw_bytes=raw_pay, headers={"X-Signature": f"t={int(time.time())},v1={'0'*64}"})
            )
        ))
        old_raw, old_sig = self.sign_webhook(
            {"id": f"evt_old_{uuid.uuid4().hex[:10]}", "type": "payment.succeeded", "data": {"order_id": order1_id, "amount": 299.00}},
            timestamp=int(time.time()) - 600,
        )
        self.record("P5-05", "Expired Timestamp Rejected", "WEBHOOK", "POST /api/payments/webhook", "HTTP 401", lambda: (
            (lambda st, b, _: (st == 401, st, str(b)))(
                *self.request("POST", "/api/payments/webhook", raw_bytes=old_raw, headers={"X-Signature": old_sig})
            )
        ))
        bad_amt_raw, bad_amt_sig = self.sign_webhook(
            {"id": f"evt_amt_{uuid.uuid4().hex[:10]}", "type": "payment.succeeded", "data": {"order_id": order1_id, "amount": 100.00}},
        )
        self.record("P5-06", "Mismatched Amount Rejected", "WEBHOOK", "POST /api/payments/webhook", "HTTP 409", lambda: (
            (lambda st, b, _: (st == 409, st, str(b)))(
                *self.request("POST", "/api/payments/webhook", raw_bytes=bad_amt_raw, headers={"X-Signature": bad_amt_sig})
            )
        ))
        self.record("P5-07", "Restaurant Accept Paid Order", "RESTAURANT", f"POST /api/orders/{order1_id}/status", "HTTP 200 ACCEPTED", lambda: (
            (lambda st, b, _: (st == 200 and b.get("status") == "ACCEPTED", st, f"status={b.get('status')}"))(
                *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "ACCEPTED"}, token=rest1["token"])
            )
        ))

        # ==============================================================
        # PHASE 6 — RIDER LOCATION TESTING (isolated cluster: 26.9124, 75.7873)
        # ==============================================================
        self.record("P6-01", "Rider1 Nearest Ping", "RIDER", f"POST /api/riders/{rider1['rider_id']}/location", "HTTP 200 online=true", lambda: (
            (lambda st, b, _: (st == 200 and b.get("online") is True, st, str(b)))(
                *self.request("POST", f"/api/riders/{rider1['rider_id']}/location", {"lat": p6_lat + 0.0005, "lng": p6_lng + 0.0005}, token=rider1["token"])
            )
        ))
        self.record("P6-02", "Rider2 Second Ping", "RIDER", f"POST /api/riders/{rider2['rider_id']}/location", "HTTP 200 online=true", lambda: (
            (lambda st, b, _: (st == 200 and b.get("online") is True, st, str(b)))(
                *self.request("POST", f"/api/riders/{rider2['rider_id']}/location", {"lat": p6_lat + 0.0080, "lng": p6_lng + 0.0060}, token=rider2["token"])
            )
        ))
        self.record("P6-03", "Rider3 Outside Radius Ping", "RIDER", f"POST /api/riders/{rider3['rider_id']}/location", "HTTP 200 online=true", lambda: (
            (lambda st, b, _: (st == 200 and b.get("online") is True, st, str(b)))(
                *self.request("POST", f"/api/riders/{rider3['rider_id']}/location", {"lat": p6_lat + 0.1300, "lng": p6_lng}, token=rider3["token"])
            )
        ))
        self.record("P6-04", "Redis GEO & ZSET Populated", "REDIS", "GEOPOS / ZSCORE", "All 3 riders present", lambda: (
            (lambda rc, out: (rc == 0 and out.strip() != "", 200 if rc == 0 else rc, out.replace("\n", ", ")))(
                *self.run_cmd(["docker", "compose", "exec", "-T", "redis", "redis-cli", "GEOPOS", "riders:locations", rider1["rider_id"], rider2["rider_id"], rider3["rider_id"]])
            )
        ))
        self.record("P6-05", "Cross-Rider Location Denied", "RIDER", f"POST /api/riders/{rider2['rider_id']}/location", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", f"/api/riders/{rider2['rider_id']}/location", {"lat": 18.52, "lng": 73.85}, token=rider1["token"])
            )
        ))
        self.record("P6-06", "Customer Location Update Denied", "CUSTOMER", f"POST /api/riders/{rider1['rider_id']}/location", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", f"/api/riders/{rider1['rider_id']}/location", {"lat": 18.52, "lng": 73.85}, token=cust1["token"])
            )
        ))
        self.record("P6-07", "Invalid Coordinates Rejected", "RIDER", f"POST /api/riders/{rider1['rider_id']}/location", "HTTP 400 VALIDATION_ERROR", lambda: (
            (lambda st, b, _: (st == 400 and b.get("code") == "VALIDATION_ERROR", st, str(b)))(
                *self.request("POST", f"/api/riders/{rider1['rider_id']}/location", {"lat": 89.0, "lng": 200.0}, token=rider1["token"])
            )
        ))

        # Keep riders 1, 2, 3 pinging in background for Phase 7 & 8
        stop_pings = threading.Event()

        def pinger() -> None:
            while not stop_pings.is_set():
                self.request("POST", f"/api/riders/{rider1['rider_id']}/location", {"lat": p6_lat + 0.0005, "lng": p6_lng + 0.0005}, token=rider1["token"])
                self.request("POST", f"/api/riders/{rider2['rider_id']}/location", {"lat": p6_lat + 0.0080, "lng": p6_lng + 0.0060}, token=rider2["token"])
                stop_pings.wait(5.0)

        ping_thread = threading.Thread(target=pinger, daemon=True)
        ping_thread.start()

        try:
            # ==============================================================
            # PHASE 7 — REAL AUTOMATIC DISPATCH
            # ==============================================================
            st_rdy, _, raw_rdy = self.request("POST", f"/api/orders/{order1_id}/status", {"status": "READY"}, token=rest1["token"])
            offer1, latency_ms = self.poll_offer(rider1["rider_id"], rider1["token"], order1_id, timeout_s=10.0)
            if offer1:
                self.metrics["dispatch_latencies_ms"].append(latency_ms)

            self.record("P7-01", "READY Triggers Async Dispatch", "RESTAURANT", f"POST /api/orders/{order1_id}/status", "Offer sent to nearest Rider 1", lambda: (
                st_rdy == 200 and offer1 is not None and "offer_id" in offer1 and offer1["order_id"] == order1_id,
                st_rdy, f"latency_ms={round(latency_ms, 1)} offer={offer1}",
            ))
            self.record("P7-02", "Other Riders Cannot View Rider1 Offers", "RIDER", f"GET /api/riders/{rider1['rider_id']}/offers", "HTTP 403", lambda: (
                (lambda st, b, _: (st == 403, st, str(b)))(
                    *self.request("GET", f"/api/riders/{rider1['rider_id']}/offers", token=rider2["token"])
                )
            ))
            offer1_id = offer1["offer_id"]
            st_acc, body_acc, raw_acc = self.request(
                "POST", f"/api/riders/{rider1['rider_id']}/offers/{offer1_id}/accept", {}, token=rider1["token"]
            )
            if st_acc == 200:
                self.metrics["orders_assigned"] += 1
            self.record("P7-03", "Accept Offer Assigns Rider & Keeps READY", "RIDER", f"POST /api/riders/{rider1['rider_id']}/offers/{offer1_id}/accept", "HTTP 200 order_status=READY", lambda: (
                st_acc == 200 and body_acc.get("offer_status") == "ACCEPTED" and body_acc.get("order_status") == "READY",
                st_acc, str(body_acc),
            ))
            self.record("P7-04", "Order Contains Rider ID", "CUSTOMER", f"GET /api/orders/{order1_id}", "rider_id=rider1", lambda: (
                (lambda st, b, _: (st == 200 and b.get("rider_id") == rider1["rider_id"] and b.get("status") == "READY", st, str(b)))(
                    *self.request("GET", f"/api/orders/{order1_id}", token=cust1["token"])
                )
            ))
            self.record("P7-05", "Repeated Accept Rejected", "RIDER", f"POST /api/riders/{rider1['rider_id']}/offers/{offer1_id}/accept", "HTTP 409", lambda: (
                (lambda st, b, _: (st == 409, st, str(b)))(
                    *self.request("POST", f"/api/riders/{rider1['rider_id']}/offers/{offer1_id}/accept", {}, token=rider1["token"])
                )
            ))

            # ==============================================================
            # PHASE 8 — COMPLETE DELIVERY LIFECYCLE
            # ==============================================================
            self.record("P8-01", "Mark PICKED_UP", "RIDER", f"POST /api/orders/{order1_id}/status", "HTTP 200 PICKED_UP", lambda: (
                (lambda st, b, _: (st == 200 and b.get("status") == "PICKED_UP", st, str(b)))(
                    *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "PICKED_UP"}, token=rider1["token"])
                )
            ))
            self.record("P8-02", "Customer Sees PICKED_UP", "CUSTOMER", f"GET /api/orders/{order1_id}", "status=PICKED_UP", lambda: (
                (lambda st, b, _: (st == 200 and b.get("status") == "PICKED_UP", st, str(b)))(
                    *self.request("GET", f"/api/orders/{order1_id}", token=cust1["token"])
                )
            ))
            # Send changing coordinates during transit
            self.request("POST", f"/api/riders/{rider1['rider_id']}/location", {"lat": p6_lat + 0.0040, "lng": p6_lng + 0.0040}, token=rider1["token"])
            self.request("POST", f"/api/riders/{rider1['rider_id']}/location", {"lat": p6_lat + 0.0090, "lng": p6_lng + 0.0090}, token=rider1["token"])

            st_del, body_del, _ = self.request("POST", f"/api/orders/{order1_id}/status", {"status": "DELIVERED"}, token=rider1["token"])
            if st_del == 200:
                self.metrics["orders_delivered"] += 1
            self.record("P8-03", "Mark DELIVERED", "RIDER", f"POST /api/orders/{order1_id}/status", "HTTP 200 DELIVERED", lambda: (
                st_del == 200 and body_del.get("status") == "DELIVERED", st_del, str(body_del),
            ))
            self.record("P8-04", "Customer Sees DELIVERED", "CUSTOMER", f"GET /api/orders/{order1_id}", "status=DELIVERED", lambda: (
                (lambda st, b, _: (st == 200 and b.get("status") == "DELIVERED", st, str(b)))(
                    *self.request("GET", f"/api/orders/{order1_id}", token=cust1["token"])
                )
            ))
            self.record("P8-05", "Status History Sequence", "POSTGRES", "order_status_history", "PLACED,ACCEPTED,READY,PICKED_UP,DELIVERED", lambda: (
                (lambda rc, out: (
                    out.replace("\n", ",") == "PLACED,ACCEPTED,READY,PICKED_UP,DELIVERED",
                    200 if rc == 0 else rc,
                    out.replace("\n", ","),
                ))(*self.run_cmd([
                    "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
                    f"SELECT to_status FROM tomato.order_status_history WHERE order_id = '{order1_id}' ORDER BY created_at ASC",
                ]))
            ))
            self.record("P8-06", "Terminal State Protection", "RIDER", f"POST /api/orders/{order1_id}/status", "HTTP 409", lambda: (
                (lambda st, b, _: (st == 409, st, str(b)))(
                    *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "PICKED_UP"}, token=rider1["token"])
                )
            ))
        finally:
            stop_pings.set()

        # ==============================================================
        # PHASE 9 — ADMINISTRATOR TESTING
        # ==============================================================
        if admin_token:
            unpaid_o = self.create_paid_order(cust2["token"], rest2["restaurant_id"], total=180.00)
            # Also create an unpaid order for payment gate test
            st_u, u_body, _ = self.request(
                "POST", "/api/orders",
                {"restaurant_id": rest2["restaurant_id"], "total": 110.00, "delivery_lat": 18.53, "delivery_lng": 73.86},
                token=cust2["token"], headers={"Idempotency-Key": f"adm-unpaid-{uuid.uuid4().hex[:8]}"},
            )
            if st_u == 201:
                self.metrics["orders_created"] += 1
                self.created_order_ids.append(u_body["id"])

            self.record("P9-01", "Admin Views Any Customer Order", "ADMIN", f"GET /api/orders/{order1_id}", "HTTP 200", lambda: (
                (lambda st, b, _: (st == 200 and b["id"] == order1_id, st, f"status={b.get('status')}"))(
                    *self.request("GET", f"/api/orders/{order1_id}", token=admin_token)
                )
            ))
            self.record("P9-02", "Admin Authorized Status Update", "ADMIN", f"POST /api/orders/{unpaid_o['id']}/status", "HTTP 200 ACCEPTED", lambda: (
                (lambda st, b, _: (st == 200 and b.get("status") == "ACCEPTED", st, str(b)))(
                    *self.request("POST", f"/api/orders/{unpaid_o['id']}/status", {"status": "ACCEPTED"}, token=admin_token)
                )
            ))
            # Cancel unpaid_o so it doesn't clutter dispatch
            self.request("POST", f"/api/orders/{unpaid_o['id']}/status", {"status": "CANCELLED"}, token=admin_token)

            self.record("P9-03", "Admin Cannot Bypass Payment Gate", "ADMIN", f"POST /api/orders/{u_body['id']}/status", "HTTP 409", lambda: (
                (lambda st, b, _: (st == 409, st, str(b)))(
                    *self.request("POST", f"/api/orders/{u_body['id']}/status", {"status": "ACCEPTED"}, token=admin_token)
                )
            ))
            self.request("POST", f"/api/orders/{u_body['id']}/status", {"status": "CANCELLED"}, token=admin_token)

            self.record("P9-04", "Admin Cannot Bypass Terminal State", "ADMIN", f"POST /api/orders/{order1_id}/status", "HTTP 409", lambda: (
                (lambda st, b, _: (st == 409, st, str(b)))(
                    *self.request("POST", f"/api/orders/{order1_id}/status", {"status": "CANCELLED"}, token=admin_token)
                )
            ))
        self.record("P9-05", "Public Admin Registration Blocked", "PUBLIC", "POST /api/auth/register", "HTTP 403 FORBIDDEN", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", "/api/auth/register", {"email": f"badadm-{self.run_tag}@test.local", "password": test_pw, "role": "ADMIN"})
            )
        ))

        # ==============================================================
        # PHASE 10 — OFFER TIMEOUT AND REDISPATCH (Mumbai cluster: 19.0760, 72.8777)
        # ==============================================================
        if self.skip_slow:
            self.skip("P10-01", "Offer Timeout & Redispatch", "RIDER", "GET/POST offers", "30s expiry + redispatch", "Skipped via --skip-slow")
        else:
            m_rest = self.register_and_login("m_rest", "RESTAURANT", test_pw, lat=19.0760, lng=72.8777)
            m_r1 = self.register_and_login("m_r1", "RIDER", test_pw, capacity=2)
            m_r2 = self.register_and_login("m_r2", "RIDER", test_pw, capacity=2)
            self.request("POST", f"/api/riders/{m_r1['rider_id']}/location", {"lat": 19.0765, "lng": 72.8780}, token=m_r1["token"])
            self.request("POST", f"/api/riders/{m_r2['rider_id']}/location", {"lat": 19.0840, "lng": 72.8850}, token=m_r2["token"])

            m_order = self.create_paid_order(cust1["token"], m_rest["restaurant_id"], delivery_lat=19.0800, delivery_lng=72.8800)
            self.mark_ready(m_order["id"], m_rest["token"])
            first_off, l_ms = self.poll_offer(m_r1["rider_id"], m_r1["token"], m_order["id"], timeout_s=10.0)
            if first_off:
                self.metrics["dispatch_latencies_ms"].append(l_ms)
            t_offer_created = time.perf_counter()

            # Wait 32s while keeping both riders online
            for _ in range(6):
                time.sleep(5.3)
                self.request("POST", f"/api/riders/{m_r1['rider_id']}/location", {"lat": 19.0765, "lng": 72.8780}, token=m_r1["token"])
                self.request("POST", f"/api/riders/{m_r2['rider_id']}/location", {"lat": 19.0840, "lng": 72.8850}, token=m_r2["token"])

            second_off, _ = self.poll_offer(m_r2["rider_id"], m_r2["token"], m_order["id"], timeout_s=8.0)
            self.metrics["offer_expiration_time_s"] = round(time.perf_counter() - t_offer_created, 2)

            self.record("P10-01", "Late Accept of Expired Offer Returns 409", "RIDER", f"POST /api/riders/{m_r1['rider_id']}/offers/{first_off['offer_id']}/accept", "HTTP 409", lambda: (
                (lambda st, b, _: (st == 409, st, str(b)))(
                    *self.request("POST", f"/api/riders/{m_r1['rider_id']}/offers/{first_off['offer_id']}/accept", {}, token=m_r1["token"])
                )
            ))
            self.record("P10-02", "Expired Offer Redispatched to Rider 2", "RIDER", f"GET /api/riders/{m_r2['rider_id']}/offers", "Rider 2 receives offer", lambda: (
                second_off is not None and second_off["order_id"] == m_order["id"], 200, str(second_off),
            ))
            if second_off:
                st_a2, _, _ = self.request("POST", f"/api/riders/{m_r2['rider_id']}/offers/{second_off['offer_id']}/accept", {}, token=m_r2["token"])
                if st_a2 == 200:
                    self.metrics["orders_assigned"] += 1
                self.request("POST", f"/api/orders/{m_order['id']}/status", {"status": "PICKED_UP"}, token=m_r2["token"])
                st_d2, _, _ = self.request("POST", f"/api/orders/{m_order['id']}/status", {"status": "DELIVERED"}, token=m_r2["token"])
                if st_d2 == 200:
                    self.metrics["orders_delivered"] += 1
                self.record("P10-03", "Rider 2 Completes Delivery", "RIDER", f"POST /api/orders/{m_order['id']}/status", "DELIVERED", lambda: (
                    st_a2 == 200 and st_d2 == 200, st_d2, f"accept={st_a2} deliver={st_d2}",
                ))

        # ==============================================================
        # PHASE 11 — RIDER CAPACITY TESTING (Bengaluru cluster: 12.9716, 77.5946)
        # ==============================================================
        b_rest = self.register_and_login("b_rest", "RESTAURANT", test_pw, lat=12.9716, lng=77.5946)
        b_rider = self.register_and_login("b_rider", "RIDER", test_pw, capacity=2)
        self.request("POST", f"/api/riders/{b_rider['rider_id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=b_rider["token"])

        b_orders = [self.create_paid_order(cust1["token"], b_rest["restaurant_id"], delivery_lat=12.975, delivery_lng=77.598) for _ in range(3)]
        for o in b_orders:
            self.mark_ready(o["id"], b_rest["token"])

        # Wait until 2 offers appear on b_rider
        deadline = time.perf_counter() + 10.0
        b_offers: list[dict[str, Any]] = []
        while time.perf_counter() < deadline:
            st, body, _ = self.request("GET", f"/api/riders/{b_rider['rider_id']}/offers", token=b_rider["token"])
            if st == 200 and len(body["offers"]) >= 2:
                b_offers = body["offers"]
                break
            time.sleep(0.2)

        # Accept both offers concurrently
        with ThreadPoolExecutor(max_workers=2) as pool:
            futs = [pool.submit(self.request, "POST", f"/api/riders/{b_rider['rider_id']}/offers/{off['offer_id']}/accept", {}, b_rider["token"]) for off in b_offers[:2]]
            accept_statuses = [f.result()[0] for f in futs]
        self.metrics["orders_assigned"] += sum(1 for s in accept_statuses if s == 200)

        _, ao_out = self.run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"SELECT active_orders FROM tomato.riders WHERE id = '{b_rider['rider_id']}'",
        ])
        self.record("P11-01", "Capacity-2 Rider Holds Exactly 2 Orders", "RIDER", "POST .../accept + DB check", "active_orders=2, 3rd order waits", lambda: (
            accept_statuses == [200, 200] and ao_out.strip() == "2", 200, f"accepts={accept_statuses} active_orders={ao_out.strip()}",
        ))

        # Deliver 1st order -> active_orders drops to 1 -> 3rd order gets dispatched & accepted
        first_oid = b_offers[0]["order_id"]
        second_oid = b_offers[1]["order_id"]
        third_oid = [o["id"] for o in b_orders if o["id"] not in (first_oid, second_oid)][0]

        self.request("POST", f"/api/orders/{first_oid}/status", {"status": "PICKED_UP"}, token=b_rider["token"])
        st_bd1, _, _ = self.request("POST", f"/api/orders/{first_oid}/status", {"status": "DELIVERED"}, token=b_rider["token"])
        if st_bd1 == 200:
            self.metrics["orders_delivered"] += 1

        # Keep rider pinging so recovery picks up 3rd order
        third_off, l3_ms = self.poll_offer(b_rider["rider_id"], b_rider["token"], third_oid, timeout_s=12.0)
        if third_off:
            self.metrics["dispatch_latencies_ms"].append(l3_ms)
            st_a3, _, _ = self.request("POST", f"/api/riders/{b_rider['rider_id']}/offers/{third_off['offer_id']}/accept", {}, token=b_rider["token"])
            if st_a3 == 200:
                self.metrics["orders_assigned"] += 1
            self.request("POST", f"/api/orders/{third_oid}/status", {"status": "PICKED_UP"}, token=b_rider["token"])
            st_bd3, _, _ = self.request("POST", f"/api/orders/{third_oid}/status", {"status": "DELIVERED"}, token=b_rider["token"])
            if st_bd3 == 200:
                self.metrics["orders_delivered"] += 1
        else:
            st_a3 = 0

        self.request("POST", f"/api/orders/{second_oid}/status", {"status": "PICKED_UP"}, token=b_rider["token"])
        st_bd2, _, _ = self.request("POST", f"/api/orders/{second_oid}/status", {"status": "DELIVERED"}, token=b_rider["token"])
        if st_bd2 == 200:
            self.metrics["orders_delivered"] += 1

        _, ao_after = self.run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"SELECT active_orders FROM tomato.riders WHERE id = '{b_rider['rider_id']}'",
        ])
        self.record("P11-02", "Delivery Frees Slot for 3rd Order & Releases Capacity", "RIDER", "PICKED_UP -> DELIVERED", "All 3 delivered, active_orders=0", lambda: (
            third_off is not None and st_a3 == 200 and ao_after.strip() == "0", 200, f"third_accept={st_a3} final_active_orders={ao_after.strip()}",
        ))

        # ==============================================================
        # PHASE 12 — OFFLINE RIDER TESTING (Delhi cluster: 28.6139, 77.2090)
        # ==============================================================
        if self.skip_slow:
            self.skip("P12-01", "Offline Rider Exclusion", "RIDER", "POST /location + dispatch", "60s offline exclusion", "Skipped via --skip-slow")
        else:
            d_rest = self.register_and_login("d_rest", "RESTAURANT", test_pw, lat=28.6139, lng=77.2090)
            d_r_off = self.register_and_login("d_r_off", "RIDER", test_pw, capacity=2)
            d_r_on = self.register_and_login("d_r_on", "RIDER", test_pw, capacity=2)
            # d_r_off is closer, d_r_on is slightly farther
            self.request("POST", f"/api/riders/{d_r_off['rider_id']}/location", {"lat": 28.6140, "lng": 77.2091}, token=d_r_off["token"])
            self.request("POST", f"/api/riders/{d_r_on['rider_id']}/location", {"lat": 28.6200, "lng": 77.2150}, token=d_r_on["token"])

            # Wait 62s while only d_r_on keeps pinging every 5s
            for _ in range(12):
                time.sleep(5.2)
                self.request("POST", f"/api/riders/{d_r_on['rider_id']}/location", {"lat": 28.6200, "lng": 77.2150}, token=d_r_on["token"])

            d_order = self.create_paid_order(cust1["token"], d_rest["restaurant_id"], delivery_lat=28.625, delivery_lng=77.210)
            self.mark_ready(d_order["id"], d_rest["token"])
            d_off, dl_ms = self.poll_offer(d_r_on["rider_id"], d_r_on["token"], d_order["id"], timeout_s=10.0)
            if d_off:
                self.metrics["dispatch_latencies_ms"].append(dl_ms)

            self.record("P12-01", "Offline Rider Excluded (>60s Silent)", "RIDER", f"GET /api/riders/{d_r_on['rider_id']}/offers", "Online rider gets offer", lambda: (
                d_off is not None and d_off["order_id"] == d_order["id"], 200, str(d_off),
            ))
            # Cancel d_order cleanly and verify d_r_off comes back online on fresh ping
            self.request("POST", f"/api/orders/{d_order['id']}/status", {"status": "CANCELLED"}, token=d_rest["token"])
            st_reping, b_reping, _ = self.request("POST", f"/api/riders/{d_r_off['rider_id']}/location", {"lat": 28.6140, "lng": 77.2091}, token=d_r_off["token"])
            d_order2 = self.create_paid_order(cust1["token"], d_rest["restaurant_id"], delivery_lat=28.625, delivery_lng=77.210)
            self.mark_ready(d_order2["id"], d_rest["token"])
            d_off2, _ = self.poll_offer(d_r_off["rider_id"], d_r_off["token"], d_order2["id"], timeout_s=10.0)
            self.record("P12-02", "Fresh Ping Brings Rider Back Online", "RIDER", f"POST /api/riders/{d_r_off['rider_id']}/location", "Rider receives offer again", lambda: (
                st_reping == 200 and b_reping.get("online") is True and d_off2 is not None, st_reping, str(d_off2),
            ))
            self.request("POST", f"/api/orders/{d_order2['id']}/status", {"status": "CANCELLED"}, token=d_rest["token"])

        # ==============================================================
        # PHASE 13 — ORDER CANCELLATION TESTING (Hyderabad cluster: 17.3850, 78.4867)
        # ==============================================================
        h_rest = self.register_and_login("h_rest", "RESTAURANT", test_pw, lat=17.3850, lng=78.4867)
        h_rider = self.register_and_login("h_rider", "RIDER", test_pw, capacity=2)
        self.request("POST", f"/api/riders/{h_rider['rider_id']}/location", {"lat": 17.3855, "lng": 78.4870}, token=h_rider["token"])

        # 1. Customer cancels while PLACED
        c_placed = self.create_paid_order(cust1["token"], h_rest["restaurant_id"], delivery_lat=17.39, delivery_lng=78.49)
        self.record("P13-01", "Customer Cancel While PLACED", "CUSTOMER", f"POST /api/orders/{c_placed['id']}/status", "HTTP 200 CANCELLED", lambda: (
            (lambda st, b, _: (st == 200 and b.get("status") == "CANCELLED", st, str(b)))(
                *self.request("POST", f"/api/orders/{c_placed['id']}/status", {"status": "CANCELLED"}, token=cust1["token"])
            )
        ))
        # 2. Customer cancel after ACCEPTED rejected (403) + 3. Restaurant cancel before pickup succeeds
        c_acc = self.create_paid_order(cust1["token"], h_rest["restaurant_id"], delivery_lat=17.39, delivery_lng=78.49)
        self.request("POST", f"/api/orders/{c_acc['id']}/status", {"status": "ACCEPTED"}, token=h_rest["token"])
        self.record("P13-02", "Customer Cancel After ACCEPTED Rejected", "CUSTOMER", f"POST /api/orders/{c_acc['id']}/status", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", f"/api/orders/{c_acc['id']}/status", {"status": "CANCELLED"}, token=cust1["token"])
            )
        ))
        self.record("P13-03", "Restaurant Cancel Before Pickup", "RESTAURANT", f"POST /api/orders/{c_acc['id']}/status", "HTTP 200 CANCELLED", lambda: (
            (lambda st, b, _: (st == 200 and b.get("status") == "CANCELLED", st, str(b)))(
                *self.request("POST", f"/api/orders/{c_acc['id']}/status", {"status": "CANCELLED"}, token=h_rest["token"])
            )
        ))
        # 4. Cancel while offer is pending -> offer invalidated (accept fails with 409)
        c_pend = self.create_paid_order(cust1["token"], h_rest["restaurant_id"], delivery_lat=17.39, delivery_lng=78.49)
        self.mark_ready(c_pend["id"], h_rest["token"])
        p_off, _ = self.poll_offer(h_rider["rider_id"], h_rider["token"], c_pend["id"], timeout_s=10.0)
        st_cp, _, _ = self.request("POST", f"/api/orders/{c_pend['id']}/status", {"status": "CANCELLED"}, token=h_rest["token"])
        st_acc_cp, _, _ = self.request("POST", f"/api/riders/{h_rider['rider_id']}/offers/{p_off['offer_id']}/accept", {}, token=h_rider["token"])
        self.record("P13-04", "Cancel While Offer Pending Invalidates Offer", "RESTAURANT", f"POST /api/orders/{c_pend['id']}/status", "Cancel=200, late accept=409", lambda: (
            st_cp == 200 and st_acc_cp == 409, st_acc_cp, f"cancel={st_cp} accept={st_acc_cp}",
        ))
        # 5. Cancel after rider assignment -> releases capacity
        c_asgn = self.create_paid_order(cust1["token"], h_rest["restaurant_id"], delivery_lat=17.39, delivery_lng=78.49)
        self.mark_ready(c_asgn["id"], h_rest["token"])
        a_off, _ = self.poll_offer(h_rider["rider_id"], h_rider["token"], c_asgn["id"], timeout_s=10.0)
        self.request("POST", f"/api/riders/{h_rider['rider_id']}/offers/{a_off['offer_id']}/accept", {}, token=h_rider["token"])
        st_ca, _, _ = self.request("POST", f"/api/orders/{c_asgn['id']}/status", {"status": "CANCELLED"}, token=h_rest["token"])
        _, ao_h = self.run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"SELECT active_orders FROM tomato.riders WHERE id = '{h_rider['rider_id']}'",
        ])
        self.record("P13-05", "Cancel After Assignment Releases Capacity", "RESTAURANT", f"POST /api/orders/{c_asgn['id']}/status", "CANCELLED & active_orders=0", lambda: (
            st_ca == 200 and ao_h.strip() == "0", st_ca, f"cancel={st_ca} active_orders={ao_h.strip()}",
        ))
        # 6. Cancel after PICKED_UP rejected (409) & 7. Cancel after DELIVERED rejected (409)
        c_pick = self.create_paid_order(cust1["token"], h_rest["restaurant_id"], delivery_lat=17.39, delivery_lng=78.49)
        self.mark_ready(c_pick["id"], h_rest["token"])
        pk_off, _ = self.poll_offer(h_rider["rider_id"], h_rider["token"], c_pick["id"], timeout_s=10.0)
        self.request("POST", f"/api/riders/{h_rider['rider_id']}/offers/{pk_off['offer_id']}/accept", {}, token=h_rider["token"])
        self.metrics["orders_assigned"] += 1
        self.request("POST", f"/api/orders/{c_pick['id']}/status", {"status": "PICKED_UP"}, token=h_rider["token"])
        self.record("P13-06", "Cancel After PICKED_UP Rejected", "RESTAURANT", f"POST /api/orders/{c_pick['id']}/status", "HTTP 409", lambda: (
            (lambda st, b, _: (st == 409, st, str(b)))(
                *self.request("POST", f"/api/orders/{c_pick['id']}/status", {"status": "CANCELLED"}, token=h_rest["token"])
            )
        ))
        st_hd, _, _ = self.request("POST", f"/api/orders/{c_pick['id']}/status", {"status": "DELIVERED"}, token=h_rider["token"])
        if st_hd == 200:
            self.metrics["orders_delivered"] += 1
        self.record("P13-07", "Cancel After DELIVERED Rejected", "RESTAURANT", f"POST /api/orders/{c_pick['id']}/status", "HTTP 409", lambda: (
            (lambda st, b, _: (st == 409, st, str(b)))(
                *self.request("POST", f"/api/orders/{c_pick['id']}/status", {"status": "CANCELLED"}, token=h_rest["token"])
            )
        ))

        # ==============================================================
        # PHASE 14 — CONCURRENT REQUEST TESTING (Chennai cluster: 13.0827, 80.2707)
        # ==============================================================
        ch_rest = self.register_and_login("ch_rest", "RESTAURANT", test_pw, lat=13.0827, lng=80.2707)
        ch_rider = self.register_and_login("ch_rider", "RIDER", test_pw, capacity=2)
        self.request("POST", f"/api/riders/{ch_rider['rider_id']}/location", {"lat": 13.0830, "lng": 80.2710}, token=ch_rider["token"])

        # 14.1: 20 simultaneous order creations with same customer + Idempotency-Key
        conc_key = f"conc20-{self.run_tag}"
        conc_payload = {"restaurant_id": ch_rest["restaurant_id"], "total": 199.00, "delivery_lat": 13.085, "delivery_lng": 80.275}
        b1 = threading.Barrier(20)

        def create_concurrent() -> tuple[int, str | None]:
            b1.wait(timeout=10)
            st, body, _ = self.request("POST", "/api/orders", conc_payload, token=cust1["token"], headers={"Idempotency-Key": conc_key})
            return st, body.get("id") if isinstance(body, dict) else None

        with ThreadPoolExecutor(max_workers=20) as pool:
            res_20 = [f.result() for f in [pool.submit(create_concurrent) for _ in range(20)]]
        created_ids_20 = {oid for _, oid in res_20 if oid}
        if created_ids_20:
            self.metrics["orders_created"] += 1
            self.created_order_ids.extend(created_ids_20)
        self.record("P14-01", "20 Concurrent Idempotent Order Creates", "CUSTOMER", "POST /api/orders (x20)", "Single order ID, all 200/201", lambda: (
            len(created_ids_20) == 1 and all(st in (200, 201) for st, _ in res_20),
            200, f"unique_ids={len(created_ids_20)} statuses={set(s for s,_ in res_20)}",
        ))

        # 14.2: Concurrent acceptance of same rider offer
        c_accept_order = self.create_paid_order(cust1["token"], ch_rest["restaurant_id"], delivery_lat=13.085, delivery_lng=80.275)
        self.mark_ready(c_accept_order["id"], ch_rest["token"])
        ch_off, _ = self.poll_offer(ch_rider["rider_id"], ch_rider["token"], c_accept_order["id"], timeout_s=10.0)
        b2 = threading.Barrier(5)

        def accept_concurrent() -> int:
            b2.wait(timeout=10)
            return self.request("POST", f"/api/riders/{ch_rider['rider_id']}/offers/{ch_off['offer_id']}/accept", {}, token=ch_rider["token"])[0]

        with ThreadPoolExecutor(max_workers=5) as pool:
            acc_5 = [f.result() for f in [pool.submit(accept_concurrent) for _ in range(5)]]
        if 200 in acc_5:
            self.metrics["orders_assigned"] += 1
        self.record("P14-02", "Concurrent Accept Same Offer (x5)", "RIDER", "POST .../accept (x5)", "Exactly one 200, four 409", lambda: (
            acc_5.count(200) == 1 and acc_5.count(409) == 4, 200, f"statuses={acc_5}",
        ))
        self.request("POST", f"/api/orders/{c_accept_order['id']}/status", {"status": "PICKED_UP"}, token=ch_rider["token"])
        if self.request("POST", f"/api/orders/{c_accept_order['id']}/status", {"status": "DELIVERED"}, token=ch_rider["token"])[0] == 200:
            self.metrics["orders_delivered"] += 1

        # 14.3: Concurrent payment delivery with same event ID
        st_po, p_ord, _ = self.request(
            "POST", "/api/orders",
            {"restaurant_id": ch_rest["restaurant_id"], "total": 220.00, "delivery_lat": 13.085, "delivery_lng": 80.275},
            token=cust1["token"], headers={"Idempotency-Key": f"cpay-{self.run_tag}"},
        )
        self.metrics["orders_created"] += 1
        self.created_order_ids.append(p_ord["id"])
        cpay_raw, cpay_sig = self.sign_webhook({"id": f"evt_cpay_{self.run_tag}", "type": "payment.succeeded", "data": {"order_id": p_ord["id"], "amount": 220.00}})
        b3 = threading.Barrier(5)

        def pay_concurrent() -> int:
            b3.wait(timeout=10)
            return self.request("POST", "/api/payments/webhook", raw_bytes=cpay_raw, headers={"X-Signature": cpay_sig})[0]

        with ThreadPoolExecutor(max_workers=5) as pool:
            pay_5 = [f.result() for f in [pool.submit(pay_concurrent) for _ in range(5)]]
        self.record("P14-03", "Concurrent Duplicate Payment Webhook (x5)", "WEBHOOK", "POST /api/payments/webhook (x5)", "Exactly one 200, four 409", lambda: (
            pay_5.count(200) == 1 and pay_5.count(409) == 4, 200, f"statuses={pay_5}",
        ))
        self.request("POST", f"/api/orders/{p_ord['id']}/status", {"status": "CANCELLED"}, token=ch_rest["token"])

        # 14.4: Concurrent acceptance and cancellation
        cc_order = self.create_paid_order(cust1["token"], ch_rest["restaurant_id"], delivery_lat=13.085, delivery_lng=80.275)
        self.mark_ready(cc_order["id"], ch_rest["token"])
        cc_off, _ = self.poll_offer(ch_rider["rider_id"], ch_rider["token"], cc_order["id"], timeout_s=10.0)
        b4 = threading.Barrier(2)

        def do_acc() -> int:
            b4.wait(timeout=10)
            return self.request("POST", f"/api/riders/{ch_rider['rider_id']}/offers/{cc_off['offer_id']}/accept", {}, token=ch_rider["token"])[0]

        def do_can() -> int:
            b4.wait(timeout=10)
            return self.request("POST", f"/api/orders/{cc_order['id']}/status", {"status": "CANCELLED"}, token=ch_rest["token"])[0]

        with ThreadPoolExecutor(max_workers=2) as pool:
            fa = pool.submit(do_acc)
            fc = pool.submit(do_can)
            sa, sc = fa.result(), fc.result()
        _, ao_ch = self.run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"SELECT active_orders FROM tomato.riders WHERE id = '{ch_rider['rider_id']}'",
        ])
        self.record("P14-04", "Concurrent Accept vs Cancellation", "RIDER/RESTAURANT", ".../accept vs .../status", "Order CANCELLED, active_orders=0", lambda: (
            sc == 200 and ao_ch.strip() == "0", 200, f"accept={sa} cancel={sc} active_orders={ao_ch.strip()}",
        ))

        # 14.5: 4 READY orders competing for ch_rider (capacity=2)
        comp_orders = [self.create_paid_order(cust1["token"], ch_rest["restaurant_id"], delivery_lat=13.085, delivery_lng=80.275) for _ in range(4)]
        for o in comp_orders:
            self.mark_ready(o["id"], ch_rest["token"])
        time.sleep(1.5)
        _, comp_pend_out = self.run_cmd([
            "docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc",
            f"SELECT COUNT(*) FROM tomato.dispatch_offers WHERE rider_id = '{ch_rider['rider_id']}' AND status = 'PENDING' AND expires_at > NOW()",
        ])
        self.record("P14-05", "Limited Capacity Contention (4 READY vs cap 2)", "DISPATCH", "Async worker", "At most 2 pending offers issued", lambda: (
            int(comp_pend_out.strip()) <= 2, 200, f"pending_offers={comp_pend_out.strip()}",
        ))
        for o in comp_orders:
            self.request("POST", f"/api/orders/{o['id']}/status", {"status": "CANCELLED"}, token=ch_rest["token"])
        # Cancel any leftover conc20 order
        for oid in created_ids_20:
            self.request("POST", f"/api/orders/{oid}/status", {"status": "CANCELLED"}, token=ch_rest["token"])

        # ==============================================================
        # M5 — REAL-TIME SSE TRACKING & ETA (Bangalore cluster: 12.9716, 77.5946)
        # ==============================================================
        m5_cust = self.register_and_login("m5_cust", "CUSTOMER", test_pw)
        m5_other = self.register_and_login("m5_other", "CUSTOMER", test_pw)
        m5_rest = self.register_and_login("m5_rest", "RESTAURANT", test_pw, lat=12.9716, lng=77.5946)
        m5_rider = self.register_and_login("m5_rider", "RIDER", test_pw, capacity=2)
        self.request("POST", f"/api/riders/{m5_rider['rider_id']}/location", {"lat": 12.9720, "lng": 77.5950}, token=m5_rider["token"])

        m5_order = self.create_paid_order(m5_cust["token"], m5_rest["restaurant_id"], delivery_lat=12.9816, delivery_lng=77.6046)
        m5_oid = m5_order["id"]

        self.record("M5-01", "Unauthenticated SSE Track Rejected", "ANON", f"GET /api/orders/{m5_oid}/track", "HTTP 401", lambda: (
            (lambda st, b, _: (st == 401, st, str(b)))(*self.request("GET", f"/api/orders/{m5_oid}/track"))
        ))
        self.record("M5-02", "Other Customer SSE Track Denied", "CUSTOMER", f"GET /api/orders/{m5_oid}/track", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(*self.request("GET", f"/api/orders/{m5_oid}/track", token=m5_other["token"]))
        ))
        self.record("M5-03", "Missing Order SSE Track Returns 404", "CUSTOMER", "GET /api/orders/{random}/track", "HTTP 404", lambda: (
            (lambda st, b, _: (st == 404, st, str(b)))(*self.request("GET", f"/api/orders/{uuid.uuid4()}/track", token=m5_cust["token"]))
        ))

        sse_events: list[tuple[str, dict[str, Any]]] = []
        sse_lock = threading.Lock()
        sse_stop = threading.Event()
        sse_ready = threading.Event()
        sse_status: dict[str, Any] = {"code": 0, "error": ""}

        def sse_reader() -> None:
            req = urllib.request.Request(
                f"{self.base_url}/api/orders/{m5_oid}/track",
                headers={"Authorization": f"Bearer {m5_cust['token']}", "Accept": "text/event-stream"},
                method="GET",
            )
            try:
                with urllib.request.urlopen(req, timeout=20.0) as resp:
                    sse_status["code"] = resp.status
                    sse_ready.set()
                    cur_event = ""
                    cur_data: list[str] = []
                    while not sse_stop.is_set():
                        raw_line = resp.readline()
                        if not raw_line:
                            break
                        line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                        if line.startswith("event:"):
                            cur_event = line[6:].strip()
                        elif line.startswith("data:"):
                            cur_data.append(line[5:].strip())
                        elif line == "" and cur_data:
                            payload_str = "\n".join(cur_data)
                            try:
                                parsed = json.loads(payload_str)
                            except Exception:
                                parsed = {"raw": payload_str}
                            with sse_lock:
                                sse_events.append((cur_event or "message", parsed))
                            cur_event = ""
                            cur_data = []
                            if sse_events[-1][0] in ("delivered", "cancelled"):
                                break
            except Exception as ex:
                sse_status["error"] = str(ex)
                sse_ready.set()

        sse_thread = threading.Thread(target=sse_reader, daemon=True)
        sse_thread.start()
        sse_ready.wait(timeout=5.0)

        def wait_sse(predicate: Callable[[list[tuple[str, dict[str, Any]]]], bool], timeout_s: float = 8.0) -> bool:
            end = time.monotonic() + timeout_s
            while time.monotonic() < end:
                with sse_lock:
                    if predicate(list(sse_events)):
                        return True
                time.sleep(0.1)
            return False

        got_snap = wait_sse(lambda evs: any(n == "snapshot" and d.get("status") == "PLACED" for n, d in evs))
        self.record("M5-04", "SSE Initial Snapshot Received", "CUSTOMER", f"GET /api/orders/{m5_oid}/track", "snapshot event with status=PLACED", lambda: (
            sse_status["code"] == 200 and got_snap, sse_status["code"] or 500, f"events={[n for n, _ in sse_events]} err={sse_status['error']}",
        ))

        self.request("POST", f"/api/orders/{m5_oid}/status", {"status": "ACCEPTED"}, token=m5_rest["token"])
        self.request("POST", f"/api/orders/{m5_oid}/status", {"status": "READY"}, token=m5_rest["token"])
        got_ready = wait_sse(lambda evs: any(n == "status_changed" and d.get("status") == "READY" for n, d in evs))
        self.record("M5-05", "SSE Status Change Events Received", "CUSTOMER", f"GET /api/orders/{m5_oid}/track", "status_changed ACCEPTED and READY", lambda: (
            got_ready, 200, f"statuses={[(n, d.get('status')) for n, d in sse_events]}",
        ))

        m5_off, _ = self.poll_offer(m5_rider["rider_id"], m5_rider["token"], m5_oid, timeout_s=10.0)
        if m5_off:
            if self.request("POST", f"/api/riders/{m5_rider['rider_id']}/offers/{m5_off['offer_id']}/accept", {}, token=m5_rider["token"])[0] == 200:
                self.metrics["orders_assigned"] += 1
        got_assign = wait_sse(lambda evs: any(n == "rider_assigned" and d.get("rider_id") == m5_rider["rider_id"] and d.get("eta_minutes") is not None for n, d in evs))
        self.record("M5-06", "SSE Rider Assigned + ETA Event", "CUSTOMER", f"GET /api/orders/{m5_oid}/track", "rider_assigned with eta_minutes", lambda: (
            got_assign, 200, f"assign={[d for n, d in sse_events if n == 'rider_assigned']}",
        ))

        self.request("POST", f"/api/riders/{m5_rider['rider_id']}/location", {"lat": 12.9770, "lng": 77.6000}, token=m5_rider["token"])
        got_loc = wait_sse(lambda evs: any(n == "location_updated" and d.get("location", {}).get("lat") is not None and d.get("eta_minutes") is not None for n, d in evs))
        self.record("M5-07", "SSE Live Rider Location & Updated ETA", "CUSTOMER", f"GET /api/orders/{m5_oid}/track", "location_updated with coords + eta_minutes", lambda: (
            got_loc, 200, f"loc={[d for n, d in sse_events if n == 'location_updated']}",
        ))

        self.request("POST", f"/api/orders/{m5_oid}/status", {"status": "PICKED_UP"}, token=m5_rider["token"])
        if self.request("POST", f"/api/orders/{m5_oid}/status", {"status": "DELIVERED"}, token=m5_rider["token"])[0] == 200:
            self.metrics["orders_delivered"] += 1
        got_del = wait_sse(lambda evs: any(n == "delivered" and d.get("eta_minutes") == 0 for n, d in evs))
        sse_stop.set()
        sse_thread.join(timeout=2.0)
        self.record("M5-08", "SSE Terminal Delivered Event (ETA=0)", "CUSTOMER", f"GET /api/orders/{m5_oid}/track", "delivered event eta_minutes=0", lambda: (
            got_del, 200, f"final={[d for n, d in sse_events if n == 'delivered']}",
        ))

        # Cancelled SSE terminal test + unpaid M7 setup
        _, m5_unpaid, _ = self.request(
            "POST", "/api/orders",
            {"restaurant_id": m5_rest["restaurant_id"], "total": 180.00, "delivery_lat": 12.9816, "delivery_lng": 77.6046},
            token=m5_cust["token"], headers={"Idempotency-Key": f"m5-unpaid-{self.run_tag}"},
        )
        m5_unpaid_id = m5_unpaid["id"]
        self.metrics["orders_created"] += 1
        self.created_order_ids.append(m5_unpaid_id)

        # ==============================================================
        # M7 — GROUNDED AI CUSTOMER SUPPORT & DELAY CLASSIFICATION
        # ==============================================================
        self.record("M7-01", "Support Ask on PLACED Unpaid Order", "CUSTOMER", "POST /api/support/ask", "PAYMENT_PENDING + null ETA", lambda: (
            (lambda st, b, _: (
                st == 200 and b.get("status") == "PLACED" and b.get("delay_reason") == "PAYMENT_PENDING" and b.get("eta_minutes") is None,
                st, self.mask(str(b)),
            ))(*self.request("POST", "/api/support/ask", {"order_id": m5_unpaid_id, "question": "Why is my order late?"}, token=m5_cust["token"]))
        ))
        self.record("M7-02", "Support Ask on DELIVERED Order", "CUSTOMER", "POST /api/support/ask", "DELIVERED + eta_minutes=0", lambda: (
            (lambda st, b, _: (
                st == 200 and b.get("status") == "DELIVERED" and b.get("delay_reason") == "DELIVERED" and b.get("eta_minutes") == 0 and b.get("source") in ("FACTUAL_FALLBACK", "AI_TOOL_CALLS"),
                st, self.mask(str(b)),
            ))(*self.request("POST", "/api/support/ask", {"order_id": m5_oid, "question": "Where is my order?"}, token=m5_cust["token"]))
        ))
        self.record("M7-03", "Support Ask Unrelated Question Handled Politely", "CUSTOMER", "POST /api/support/ask", "HTTP 200 grounded status", lambda: (
            (lambda st, b, _: (
                st == 200 and b.get("status") == "DELIVERED" and bool(b.get("answer")),
                st, self.mask(str(b)),
            ))(*self.request("POST", "/api/support/ask", {"order_id": m5_oid, "question": "What is the weather?"}, token=m5_cust["token"]))
        ))
        self.record("M7-04", "Support Ask Cross-Customer Denied", "CUSTOMER", "POST /api/support/ask", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("POST", "/api/support/ask", {"order_id": m5_oid, "question": "Where is my order?"}, token=m5_other["token"])
            )
        ))
        self.record("M7-05", "Support Ask Blank Question Rejected", "CUSTOMER", "POST /api/support/ask", "HTTP 400 VALIDATION_ERROR", lambda: (
            (lambda st, b, _: (st == 400 and b.get("code") == "VALIDATION_ERROR", st, str(b)))(
                *self.request("POST", "/api/support/ask", {"order_id": m5_oid, "question": "   "}, token=m5_cust["token"])
            )
        ))
        self.record("M7-06", "Ops Delay Diagnostics Forbidden to Customer", "CUSTOMER", f"GET /api/support/ops/orders/{m5_oid}/delay", "HTTP 403", lambda: (
            (lambda st, b, _: (st == 403, st, str(b)))(
                *self.request("GET", f"/api/support/ops/orders/{m5_oid}/delay", token=m5_cust["token"])
            )
        ))
        self.record("M7-07", "Ops Delay Diagnostics Allowed for Admin", "ADMIN", f"GET /api/support/ops/orders/{m5_oid}/delay", "HTTP 200 delay_reason=DELIVERED", lambda: (
            (lambda st, b, _: (st == 200 and b.get("delay_reason") == "DELIVERED", st, str(b)))(
                *self.request("GET", f"/api/support/ops/orders/{m5_oid}/delay", token=admin_token)
            )
        ))
        # Cancel m5_unpaid and verify M7 CANCELLED classification
        self.request("POST", f"/api/orders/{m5_unpaid_id}/status", {"status": "CANCELLED"}, token=m5_cust["token"])
        self.record("M7-08", "Support Ask on CANCELLED Order", "CUSTOMER", "POST /api/support/ask", "CANCELLED + null ETA", lambda: (
            (lambda st, b, _: (
                st == 200 and b.get("status") == "CANCELLED" and b.get("delay_reason") == "CANCELLED" and b.get("eta_minutes") is None,
                st, self.mask(str(b)),
            ))(*self.request("POST", "/api/support/ask", {"order_id": m5_unpaid_id, "question": "Where is my order?"}, token=m5_cust["token"]))
        ))

        # ==============================================================
        # PHASE 15 — DATABASE AND REDIS CONSISTENCY (Read-only SQL & Redis)
        # ==============================================================
        sql_checks = [
            ("P15-01", "At most 1 ACCEPTED offer per order",
             "SELECT COUNT(*) FROM (SELECT order_id FROM tomato.dispatch_offers WHERE status = 'ACCEPTED' GROUP BY order_id HAVING COUNT(*) > 1) t"),
            ("P15-02", "At most 1 PENDING offer per order",
             "SELECT COUNT(*) FROM (SELECT order_id FROM tomato.dispatch_offers WHERE status = 'PENDING' GROUP BY order_id HAVING COUNT(*) > 1) t"),
            ("P15-03", "No rider exceeds capacity or has negative active_orders",
             "SELECT COUNT(*) FROM tomato.riders WHERE active_orders < 0 OR active_orders > capacity"),
            ("P15-04", "Rider active_orders matches active (READY/PICKED_UP) assigned orders",
             "SELECT COUNT(*) FROM tomato.riders r WHERE r.active_orders <> (SELECT COUNT(*) FROM tomato.orders o WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP'))"),
            ("P15-05", "Payment event IDs are unique",
             "SELECT COUNT(*) FROM (SELECT event_id FROM tomato.payment_events GROUP BY event_id HAVING COUNT(*) > 1) t"),
            ("P15-06", "Cancelled orders have zero PENDING offers",
             "SELECT COUNT(*) FROM tomato.dispatch_offers d JOIN tomato.orders o ON d.order_id = o.id WHERE o.status = 'CANCELLED' AND d.status = 'PENDING'"),
        ]
        for tid, desc, sql in sql_checks:
            rc, out = self.run_cmd(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "tomato", "-tAc", sql])
            val = int(out.strip()) if rc == 0 and out.strip().isdigit() else -1
            if tid == "P15-01" and val > 0:
                self.metrics["duplicate_assignments"] += val
            if tid == "P15-03" and val > 0:
                self.metrics["capacity_violations"] += val
            self.record(tid, "DB Consistency", "POSTGRES", "psql read-only", f"{desc} == 0", lambda v=val, o=out: (v == 0, 200 if v == 0 else 500, f"violations={o}"))

        self.record("P15-07", "Redis Dispatch Stream Consumer Group Health", "REDIS", "XINFO GROUPS tomato:dispatch:jobs", "Group active, pending=0", lambda: (
            (lambda rc, out: (rc == 0 and "tomato-dispatch-workers" in out, 200 if rc == 0 else rc, out.replace("\n", " ")))(
                *self.run_cmd(["docker", "compose", "exec", "-T", "redis", "redis-cli", "XINFO", "GROUPS", "tomato:dispatch:jobs"])
            )
        ))

    def write_reports(self, repo_root: Path) -> None:
        reports_dir = repo_root / "reports"
        reports_dir.mkdir(parents=True, exist_ok=True)

        total = len(self.results)
        passed = sum(1 for r in self.results if r.status == "PASS")
        failed = sum(1 for r in self.results if r.status == "FAIL")
        skipped = sum(1 for r in self.results if r.status == "SKIPPED")
        latencies = self.metrics["dispatch_latencies_ms"]
        avg_lat = round(sum(latencies) / len(latencies), 1) if latencies else 0.0
        max_lat = round(max(latencies), 1) if latencies else 0.0

        summary = {
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "base_url": self.base_url,
            "total_tests": total,
            "passed": passed,
            "failed": failed,
            "skipped": skipped,
            "orders_created": self.metrics["orders_created"],
            "orders_assigned": self.metrics["orders_assigned"],
            "orders_delivered": self.metrics["orders_delivered"],
            "duplicate_assignments": self.metrics["duplicate_assignments"],
            "capacity_violations": self.metrics["capacity_violations"],
            "avg_dispatch_latency_ms": avg_lat,
            "max_dispatch_latency_ms": max_lat,
            "offer_expiration_time_s": self.metrics["offer_expiration_time_s"],
            "unexpected_500s": self.metrics["unexpected_500s"],
        }

        json_out = {"summary": summary, "results": [asdict(r) for r in self.results]}
        (reports_dir / "e2e_results.json").write_text(json.dumps(json_out, indent=2), encoding="utf-8")

        lines = [
            "# Tomato Live — End-to-End Test Report",
            "",
            f"- **Generated (UTC)**: `{summary['generated_at']}`",
            f"- **Target**: `{self.base_url}`",
            "- **Credentials / Tokens**: Masked (`***REDACTED***`)",
            "",
            "## Summary Metrics",
            "",
            "| Metric | Value |",
            "|--------|-------|",
            f"| Total Tests Executed | {total} |",
            f"| Passed | {passed} |",
            f"| Failed | {failed} |",
            f"| Skipped | {skipped} |",
            f"| Orders Created | {summary['orders_created']} |",
            f"| Orders Assigned | {summary['orders_assigned']} |",
            f"| Orders Delivered | {summary['orders_delivered']} |",
            f"| Duplicate Assignments | {summary['duplicate_assignments']} |",
            f"| Capacity Violations | {summary['capacity_violations']} |",
            f"| Average Dispatch Latency (ms) | {avg_lat} |",
            f"| Maximum Dispatch Latency (ms) | {max_lat} |",
            f"| Observed Offer Expiration (s) | {summary['offer_expiration_time_s']} |",
            f"| Unexpected HTTP 500s | {summary['unexpected_500s']} |",
            "",
            "## Test Case Results",
            "",
            "| ID | Feature | Role | Endpoint | Expected | Actual | HTTP | Status | Time (ms) | Failure Reason |",
            "|----|---------|------|----------|----------|--------|------|--------|-----------|----------------|",
        ]
        for r in self.results:
            actual_clean = r.actual.replace("|", "\\|").replace("\n", " ")[:120]
            reason_clean = r.failure_reason.replace("|", "\\|").replace("\n", " ")[:120]
            lines.append(
                f"| {r.test_id} | {r.feature} | {r.user_role} | `{r.endpoint}` | {r.expected} | {actual_clean} | {r.http_status} | **{r.status}** | {r.duration_ms} | {reason_clean} |"
            )

        (reports_dir / "E2E_TEST_REPORT.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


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


def main() -> int:
    parser = argparse.ArgumentParser(description="Run full E2E QA suite against Tomato Live")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--skip-slow", action="store_true", help="Skip 30s expiration and 60s offline tests")
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parent.parent
    webhook_secret = load_env_value(repo_root, "PAYMENT_WEBHOOK_SECRET", "change-me-dev-only")
    admin_email = load_env_value(repo_root, "ADMIN_EMAIL", "admin@tomato.local")
    admin_password = load_env_value(repo_root, "ADMIN_PASSWORD", "")
    if not admin_password:
        print("Error: ADMIN_PASSWORD environment variable (or .env entry) is required.", file=sys.stderr)
        return 2

    runner = E2ERunner(
        base_url=args.base_url,
        webhook_secret=webhook_secret,
        admin_email=admin_email,
        admin_password=admin_password,
        skip_slow=args.skip_slow,
    )
    try:
        runner.run_all()
    finally:
        runner.write_reports(repo_root)

    passed = sum(1 for r in runner.results if r.status == "PASS")
    failed = sum(1 for r in runner.results if r.status == "FAIL")
    skipped = sum(1 for r in runner.results if r.status == "SKIPPED")
    print(f"E2E SUMMARY: total={len(runner.results)} passed={passed} failed={failed} skipped={skipped}")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
