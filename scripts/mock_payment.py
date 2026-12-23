#!/usr/bin/env python3
"""Mock payment provider script that sends a signed payment.succeeded webhook."""

import argparse
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid


def main() -> int:
    parser = argparse.ArgumentParser(description="Send a signed Tomato Live payment webhook.")
    parser.add_argument("--base-url", default="http://localhost:8080", help="Base URL of the API (default: http://localhost:8080)")
    parser.add_argument("--order-id", required=True, help="Target order UUID")
    parser.add_argument("--amount", required=True, type=float, help="Payment amount (must match order total)")
    parser.add_argument("--event-id", default=None, help="Optional explicit event ID")
    args = parser.parse_args()

    secret = os.environ.get("PAYMENT_WEBHOOK_SECRET")
    if not secret:
        print("Error: PAYMENT_WEBHOOK_SECRET environment variable is not set.", file=sys.stderr)
        return 1

    event_id = args.event_id or f"evt_{uuid.uuid4().hex[:16]}"
    payload = {
        "id": event_id,
        "type": "payment.succeeded",
        "data": {
            "order_id": args.order_id,
            "amount": round(args.amount, 2),
        },
    }
    raw_body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    timestamp = str(int(time.time()))
    signed_message = f"{timestamp}.".encode("utf-8") + raw_body
    signature = hmac.new(secret.encode("utf-8"), signed_message, hashlib.sha256).hexdigest()

    url = args.base_url.rstrip("/") + "/api/payments/webhook"
    req = urllib.request.Request(
        url,
        data=raw_body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "X-Signature": f"t={timestamp},v1={signature}",
        },
    )

    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            body = resp.read().decode("utf-8")
            print(f"HTTP {resp.status}: {body}")
            return 0
    except urllib.error.HTTPError as err:
        body = err.read().decode("utf-8", errors="replace")
        print(f"HTTP {err.code}: {body}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
