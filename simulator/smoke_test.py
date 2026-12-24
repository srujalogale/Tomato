#!/usr/bin/env python3
"""
Smoke test for a deployed Tomato dispatch backend.
Prints HTTP status codes and support answer source only (never prints tokens).

Usage:
    WEBHOOK_SECRET="<secret>" python3 -u simulator/smoke_test.py
"""

import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("BASE_URL", "https://tomato-api-production-25732b69.up.railway.app").rstrip("/")
SECRET = os.environ.get("WEBHOOK_SECRET", "")

# Deliberately far (>= 0.5 deg) from the load simulator's default area (12.97, 77.59)
SMOKE_LAT = float(os.environ.get("SMOKE_LAT", "13.57"))
SMOKE_LNG = float(os.environ.get("SMOKE_LNG", "78.19"))


def req(method, path, body=None, headers=None, raw_bytes=None):
    hdrs = dict(headers or {})
    data = raw_bytes
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    r = urllib.request.Request(BASE + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(r, timeout=20) as resp:
            txt = resp.read().decode("utf-8")
            return resp.status, (json.loads(txt) if txt.startswith("{") else txt)
    except urllib.error.HTTPError as e:
        txt = e.read().decode("utf-8")
        return e.code, (json.loads(txt) if txt.startswith("{") else txt)


def sign(raw):
    ts = str(int(time.time()))
    mac = hmac.new(SECRET.encode("utf-8"), (ts + ".").encode("utf-8") + raw, hashlib.sha256).hexdigest()
    return f"t={ts},v1={mac}"


def main() -> int:
    if not SECRET:
        print("ERROR: Set WEBHOOK_SECRET env var before running.", file=sys.stderr)
        return 2

    for p in ["/docs", "/customer.html", "/restaurant.html", "/rider.html"]:
        st, _ = req("GET", p)
        print(f"GET {p} -> {st}")

    st, actors = req(
        "POST",
        "/api/eval/actors",
        {
            "riders": 2,
            "restaurants": 1,
            "customers": 1,
            "near": {"lat": SMOKE_LAT, "lng": SMOKE_LNG},
            "rider_capacity": 2,
        },
    )
    print(f"POST /api/eval/actors -> {st}")
    if st != 200 or not isinstance(actors, dict):
        return 1
    rest = actors["restaurants"][0]
    cust = actors["customers"][0]

    st, order = req(
        "POST",
        "/api/orders",
        {
            "restaurant_id": rest["id"],
            "items": [{"name": "Smoke Dosa", "quantity": 1, "price": 100.00}],
        },
        {
            "Authorization": f"Bearer {cust['token']}",
            "Idempotency-Key": f"smoke-{int(time.time() * 1000)}",
        },
    )
    oid = order["id"]
    print(f"POST /api/orders -> {st} (order_id={oid})")

    bad_raw = json.dumps(
        {
            "id": f"bad-{oid}-{int(time.time())}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": 100.00},
        }
    ).encode("utf-8")
    st, _ = req(
        "POST",
        "/api/payments/webhook",
        headers={
            "Content-Type": "application/json",
            "X-Signature": f"t={int(time.time())},v1=deadbeef",
        },
        raw_bytes=bad_raw,
    )
    print(f"POST /api/payments/webhook (bad sig) -> {st}")

    good_raw = json.dumps(
        {
            "id": f"good-{oid}-{int(time.time())}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": 100.00},
        }
    ).encode("utf-8")
    st, _ = req(
        "POST",
        "/api/payments/webhook",
        headers={"Content-Type": "application/json", "X-Signature": sign(good_raw)},
        raw_bytes=good_raw,
    )
    print(f"POST /api/payments/webhook (valid sig) -> {st}")

    st, _ = req(
        "POST",
        f"/api/orders/{oid}/status",
        {"status": "ACCEPTED"},
        {"Authorization": f"Bearer {rest['token']}"},
    )
    print(f"POST /api/orders/{oid}/status (ACCEPTED) -> {st}")

    st, _ = req(
        "POST",
        f"/api/orders/{oid}/status",
        {"status": "READY"},
        {"Authorization": f"Bearer {rest['token']}"},
    )
    print(f"POST /api/orders/{oid}/status (READY) -> {st}")

    assigned_rider = None
    offer_id = None
    for _ in range(30):
        for r_actor in actors["riders"]:
            st, offers_resp = req(
                "GET",
                f"/api/riders/{r_actor['id']}/offers",
                headers={"Authorization": f"Bearer {r_actor['token']}"},
            )
            if isinstance(offers_resp, dict):
                for o in offers_resp.get("offers", []):
                    if o["order_id"] == oid:
                        assigned_rider = r_actor
                        offer_id = o["offer_id"]
                        break
            if offer_id is not None:
                break
        if offer_id is not None:
            print(f"GET /api/riders/{assigned_rider['id']}/offers -> {st}")
            break
        time.sleep(0.5)

    if assigned_rider is None:
        print("ERROR: Timed out waiting for rider offer", file=sys.stderr)
        return 1

    st, _ = req(
        "POST",
        f"/api/riders/{assigned_rider['id']}/offers/{offer_id}/accept",
        headers={"Authorization": f"Bearer {assigned_rider['token']}"},
    )
    print(f"POST /api/riders/{assigned_rider['id']}/offers/{offer_id}/accept -> {st}")

    st, _ = req(
        "POST",
        f"/api/orders/{oid}/status",
        {"status": "PICKED_UP"},
        {"Authorization": f"Bearer {assigned_rider['token']}"},
    )
    print(f"POST /api/orders/{oid}/status (PICKED_UP) -> {st}")

    st, _ = req(
        "POST",
        f"/api/orders/{oid}/status",
        {"status": "DELIVERED"},
        {"Authorization": f"Bearer {assigned_rider['token']}"},
    )
    print(f"POST /api/orders/{oid}/status (DELIVERED) -> {st}")

    st, sup = req(
        "POST",
        "/api/support/ask",
        {"question": "Where is my order?", "order_id": oid},
        {"Authorization": f"Bearer {cust['token']}"},
    )
    print(
        f"POST /api/support/ask -> {st} (source={sup.get('source')}, delay_reason={sup.get('delay_reason')})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
