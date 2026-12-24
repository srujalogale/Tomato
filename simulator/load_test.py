#!/usr/bin/env python3
"""
Tomato dispatch load simulator (zero external dependencies, Python 3 stdlib only).

Simulates:
- 100 riders pinging every 5s, moving slowly, polling offers, accepting them,
  and marking assigned orders PICKED_UP -> DELIVERED after short delays.
- 300 orders spread over 2 minutes, each paid with a signed HMAC-SHA256 webhook,
  moved to ACCEPTED and READY by the restaurant.

Verifies at the end:
- No order has two riders.
- No rider ever held more than its capacity.
- Every order got a rider or is clearly waiting (READY with no rider).
- Prints error counts and p50 / p95 / max dispatch latency (READY -> offer).

Usage:
    WEBHOOK_SECRET="<secret>" python3 simulator/load_test.py
Optional env vars:
    BASE_URL (default: https://tomato-api-production-25732b69.up.railway.app)
    RIDERS (default: 100)
    ORDERS (default: 300)
    DURATION_SECONDS (default: 120)
    RIDER_CAPACITY (default: 2)
    RESTAURANTS (default: 10)
    PING_INTERVAL_SECONDS (default: 5)
    PICKUP_DELAY_SECONDS (default: 1.5)
    DELIVER_DELAY_SECONDS (default: 2.5)
    INITIAL_WAIT_SECONDS (default: 90)
    DRAIN_SECONDS (default: 30)
"""

from __future__ import annotations

import hashlib
import hmac
import json
import math
import os
import random
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor

BASE_URL = os.environ.get("BASE_URL", "https://tomato-api-production-25732b69.up.railway.app").rstrip("/")
WEBHOOK_SECRET = os.environ.get("WEBHOOK_SECRET", "")
NUM_RIDERS = int(os.environ.get("RIDERS", "100"))
NUM_RESTAURANTS = int(os.environ.get("RESTAURANTS", "10"))
NUM_ORDERS = int(os.environ.get("ORDERS", "300"))
DURATION_SECONDS = float(os.environ.get("DURATION_SECONDS", "120"))
RIDER_CAPACITY = int(os.environ.get("RIDER_CAPACITY", "2"))
PING_INTERVAL = float(os.environ.get("PING_INTERVAL_SECONDS", "5"))
PICKUP_DELAY = float(os.environ.get("PICKUP_DELAY_SECONDS", "1.5"))
DELIVER_DELAY = float(os.environ.get("DELIVER_DELAY_SECONDS", "2.5"))
INITIAL_WAIT_SECONDS = float(os.environ.get("INITIAL_WAIT_SECONDS", "90"))
DRAIN_SECONDS = float(os.environ.get("DRAIN_SECONDS", "30"))
CENTER_LAT = float(os.environ.get("CENTER_LAT", "12.97"))
CENTER_LNG = float(os.environ.get("CENTER_LNG", "77.59"))


def http_json(method: str, path: str, body: dict | None = None, token: str | None = None,
              extra_headers: dict[str, str] | None = None, raw_body: bytes | None = None,
              timeout: float = 20.0) -> tuple[int, dict | list | str]:
    headers: dict[str, str] = {}
    data: bytes | None = None
    if raw_body is not None:
        data = raw_body
        headers["Content-Type"] = "application/json"
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(BASE_URL + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
            try:
                return resp.status, json.loads(text)
            except json.JSONDecodeError:
                return resp.status, text
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8", errors="replace")
        try:
            return e.code, json.loads(text)
        except json.JSONDecodeError:
            return e.code, text
    except Exception as e:
        return 0, str(e)


def sign_webhook(raw_body: bytes, secret: str) -> str:
    ts = int(time.time())
    mac = hmac.new(secret.encode("utf-8"), digestmod=hashlib.sha256)
    mac.update(f"{ts}.".encode("utf-8"))
    mac.update(raw_body)
    return f"t={ts},v1={mac.hexdigest()}"


def percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = math.ceil((pct / 100.0) * len(s)) - 1
    return s[max(0, min(idx, len(s) - 1))]


def main() -> int:
    if not WEBHOOK_SECRET:
        print("ERROR: Set WEBHOOK_SECRET env var before running.", file=sys.stderr)
        return 2

    print(f"Target: {BASE_URL}")
    print(f"Config: riders={NUM_RIDERS} (cap={RIDER_CAPACITY}), restaurants={NUM_RESTAURANTS}, "
          f"orders={NUM_ORDERS} over {DURATION_SECONDS:.0f}s, ping={PING_INTERVAL:.1f}s, "
          f"initial_wait={INITIAL_WAIT_SECONDS:.0f}s")

    if INITIAL_WAIT_SECONDS > 0:
        print(f"Waiting {INITIAL_WAIT_SECONDS:.0f}s before provisioning actors so earlier test riders go offline...")
        time.sleep(INITIAL_WAIT_SECONDS)

    # 1. Provision actors
    status, actors = http_json("POST", "/api/eval/actors", {
        "riders": NUM_RIDERS,
        "restaurants": NUM_RESTAURANTS,
        "customers": NUM_ORDERS,
        "near": {"lat": CENTER_LAT, "lng": CENTER_LNG},
        "rider_capacity": RIDER_CAPACITY,
    }, timeout=60.0)
    if status != 200 or not isinstance(actors, dict):
        print(f"FATAL: POST /api/eval/actors failed with HTTP {status}: {actors}")
        return 1

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    print(f"Created actors: {len(riders)} riders, {len(restaurants)} restaurants, {len(customers)} customers")

    # Shared state protected by lock
    lock = threading.Lock()
    stop_riders = threading.Event()
    errors: Counter[str] = Counter()
    order_meta: dict[int, dict] = {}           # order_id -> {customer, restaurant, ready_at, offer_seen_at, ...}
    accept_winners: dict[int, list[int]] = defaultdict(list)  # order_id -> [rider_id, ...]
    rider_active: dict[int, int] = defaultdict(int)
    rider_peak: dict[int, int] = defaultdict(int)
    delivery_tasks: list[tuple[int, dict, float]] = []  # (order_id, rider, accepted_at)

    def record_error(label: str, code: int) -> None:
        with lock:
            errors[f"{label}:HTTP_{code}"] += 1

    # 2. Rider worker loop
    def rider_loop(idx: int, rider: dict) -> None:
        rng = random.Random(idx + 1000)
        rid = rider["id"]
        token = rider["token"]
        # Spread riders around the center within ~2 km
        lat = CENTER_LAT + rng.uniform(-0.015, 0.015)
        lng = CENTER_LNG + rng.uniform(-0.015, 0.015)
        my_active: list[tuple[int, float, bool]] = []  # (order_id, accepted_at, picked_up)
        next_ping = time.monotonic() + rng.uniform(0.0, 1.5)
        next_poll = time.monotonic() + rng.uniform(0.2, 1.5)

        while not stop_riders.is_set():
            now = time.monotonic()

            # Slow location ping every PING_INTERVAL
            if now >= next_ping:
                lat += rng.uniform(-0.0008, 0.0008)
                lng += rng.uniform(-0.0008, 0.0008)
                # Keep inside ~2.5 km of center
                lat = max(CENTER_LAT - 0.022, min(CENTER_LAT + 0.022, lat))
                lng = max(CENTER_LNG - 0.022, min(CENTER_LNG + 0.022, lng))
                st, _ = http_json("POST", f"/api/riders/{rid}/location", {"lat": lat, "lng": lng}, token=token)
                if st != 200:
                    record_error("location", st)
                next_ping = now + PING_INTERVAL

            # Progress my active orders (PICKED_UP -> DELIVERED)
            updated_active: list[tuple[int, float, bool]] = []
            for oid, accepted_at, picked_up in my_active:
                elapsed = time.monotonic() - accepted_at
                if not picked_up and elapsed >= PICKUP_DELAY:
                    st, _ = http_json("POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=token)
                    if st == 200:
                        picked_up = True
                    else:
                        record_error("pickup", st)
                if picked_up and elapsed >= PICKUP_DELAY + DELIVER_DELAY:
                    st, _ = http_json("POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, token=token)
                    if st == 200:
                        with lock:
                            rider_active[rid] -= 1
                        continue
                    else:
                        record_error("deliver", st)
                updated_active.append((oid, accepted_at, picked_up))
            my_active = updated_active

            # Poll offers and accept if available
            if now >= next_poll:
                st, resp = http_json("GET", f"/api/riders/{rid}/offers", token=token)
                if st == 200 and isinstance(resp, dict):
                    offers = resp.get("offers", [])
                    for offer in offers:
                        oid = offer["order_id"]
                        offer_id = offer["offer_id"]
                        seen_at = time.monotonic()
                        with lock:
                            meta = order_meta.get(oid)
                            if meta is not None and meta["offer_seen_at"] is None:
                                meta["offer_seen_at"] = seen_at

                        ast, _ = http_json("POST", f"/api/riders/{rid}/offers/{offer_id}/accept", token=token)
                        if ast == 200:
                            accepted_at = time.monotonic()
                            with lock:
                                accept_winners[oid].append(rid)
                                rider_active[rid] += 1
                                if rider_active[rid] > rider_peak[rid]:
                                    rider_peak[rid] = rider_active[rid]
                                delivery_tasks.append((oid, rider, accepted_at))
                            my_active.append((oid, accepted_at, False))
                        elif ast in (409, 410):
                            # Normal race/capacity/expiry rejection
                            with lock:
                                errors[f"accept_rejected:HTTP_{ast}"] += 1
                        else:
                            record_error("accept", ast)
                else:
                    record_error("get_offers", st)
                next_poll = time.monotonic() + 1.5 + rng.uniform(0.0, 0.5)

            time.sleep(0.15)

        # Drain remaining assigned orders before exiting
        for oid, accepted_at, picked_up in my_active:
            if not picked_up:
                st, _ = http_json("POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=token)
                if st != 200:
                    record_error("pickup_drain", st)
            st, _ = http_json("POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, token=token)
            if st == 200:
                with lock:
                    rider_active[rid] -= 1
            else:
                record_error("deliver_drain", st)

    # 3. Order producer function
    def submit_order(idx: int) -> None:
        cust = customers[idx]
        rest = restaurants[idx % len(restaurants)]
        item_price = 100.0 + (idx % 5) * 25.0
        body = {
            "restaurant_id": rest["id"],
            "items": [{"name": "Meal", "quantity": 1, "price": item_price}],
            "delivery_lat": CENTER_LAT + random.uniform(-0.015, 0.015),
            "delivery_lng": CENTER_LNG + random.uniform(-0.015, 0.015),
        }
        st, resp = http_json(
            "POST",
            "/api/orders",
            body=body,
            token=cust["token"],
            extra_headers={"Idempotency-Key": f"sim-{int(time.time() * 1000)}-{idx}"},
        )
        if st not in (200, 201) or not isinstance(resp, dict):
            record_error("create_order", st)
            return
        oid = resp["id"]
        total = resp["total"]

        # Signed payment webhook
        wh_payload = {
            "id": f"evt_sim_{oid}_{int(time.time() * 1000)}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": total},
        }
        raw = json.dumps(wh_payload, separators=(",", ":")).encode("utf-8")
        sig = sign_webhook(raw, WEBHOOK_SECRET)
        wst, _ = http_json("POST", "/api/payments/webhook", raw_body=raw, extra_headers={"X-Signature": sig})
        if wst != 200:
            record_error("webhook", wst)
            return

        # ACCEPTED
        ast, _ = http_json("POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=rest["token"])
        if ast != 200:
            record_error("status_accepted", ast)
            return

        # READY
        rst, _ = http_json("POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=rest["token"])
        if rst != 200:
            record_error("status_ready", rst)
            return

        ready_at = time.monotonic()
        with lock:
            order_meta[oid] = {
                "customer": cust,
                "restaurant": rest,
                "ready_at": ready_at,
                "offer_seen_at": None,
            }

    # Start riders first so they are online in Redis GEO
    rider_threads = [
        threading.Thread(target=rider_loop, args=(i, r), daemon=True)
        for i, r in enumerate(riders)
    ]
    for t in rider_threads:
        t.start()
    print("Riders warming up (6s)...")
    time.sleep(6.0)

    # Submit orders spread over DURATION_SECONDS
    interval = DURATION_SECONDS / max(NUM_ORDERS, 1)
    start_orders = time.monotonic()
    print(f"Submitting {NUM_ORDERS} orders over {DURATION_SECONDS:.0f}s (every {interval:.2f}s)...")
    with ThreadPoolExecutor(max_workers=20) as order_pool:
        futures = []
        for i in range(NUM_ORDERS):
            target_t = start_orders + i * interval
            sleep_for = target_t - time.monotonic()
            if sleep_for > 0:
                time.sleep(sleep_for)
            futures.append(order_pool.submit(submit_order, i))
            if (i + 1) % 50 == 0 or i + 1 == NUM_ORDERS:
                print(f"  submitted {i + 1}/{NUM_ORDERS} orders ({time.monotonic() - start_orders:.1f}s elapsed)")
        for f in futures:
            f.result()

    print(f"All orders submitted. Draining riders for {DRAIN_SECONDS:.0f}s...")
    time.sleep(DRAIN_SECONDS)
    stop_riders.set()
    for t in rider_threads:
        t.join(timeout=15.0)

    # 4. Final verification across every created order
    print("Verifying final order states...")
    status_counts: Counter[str] = Counter()
    assigned_count = 0
    waiting_count = 0
    missing_or_unexpected = 0
    duplicate_rider_orders: list[int] = []
    latencies_ms: list[float] = []

    def check_order(oid: int, meta: dict) -> tuple[str, bool, bool]:
        st, resp = http_json("GET", f"/api/orders/{oid}", token=meta["customer"]["token"])
        if st != 200 or not isinstance(resp, dict):
            record_error("final_get", st)
            return f"GET_ERR_{st}", False, False
        return resp["status"], resp.get("rider_id") is not None, resp.get("status") == "READY" and resp.get("rider_id") is None

    with ThreadPoolExecutor(max_workers=20) as check_pool:
        results = list(check_pool.map(lambda kv: (kv[0], check_order(kv[0], kv[1])), order_meta.items()))

    for oid, (final_status, has_rider, is_waiting) in results:
        status_counts[final_status] += 1
        if has_rider:
            assigned_count += 1
        elif is_waiting:
            waiting_count += 1
        else:
            missing_or_unexpected += 1

        if len(accept_winners.get(oid, [])) > 1:
            duplicate_rider_orders.append(oid)

        meta = order_meta[oid]
        if meta["offer_seen_at"] is not None:
            latencies_ms.append(max(0.0, (meta["offer_seen_at"] - meta["ready_at"]) * 1000.0))

    max_peak_active = max(rider_peak.values(), default=0)
    capacity_violations = {rid: peak for rid, peak in rider_peak.items() if peak > RIDER_CAPACITY}

    print("\n================ SIMULATION REPORT ================")
    print(f"Orders reached READY:    {len(order_meta)} / {NUM_ORDERS}")
    print(f"Final status breakdown:  {dict(status_counts)}")
    print(f"Assigned to a rider:     {assigned_count}")
    print(f"Clearly waiting (READY): {waiting_count}")
    print(f"Unexpected/missing:      {missing_or_unexpected}")
    print(f"Orders with >1 rider:    {len(duplicate_rider_orders)} {duplicate_rider_orders[:5]}")
    print(f"Max rider active peak:   {max_peak_active} (capacity={RIDER_CAPACITY})")
    print(f"Capacity violations:     {len(capacity_violations)}")
    if latencies_ms:
        print(f"Dispatch latency (READY->offer, n={len(latencies_ms)}): "
              f"p50={percentile(latencies_ms, 50):.0f}ms, "
              f"p95={percentile(latencies_ms, 95):.0f}ms, "
              f"max={max(latencies_ms):.0f}ms")
    else:
        print("Dispatch latency:        no offers observed")
    print(f"Error / reject counts:   {dict(errors)}")
    print("===================================================")

    failed = False
    if len(duplicate_rider_orders) > 0:
        print("FAIL: Some orders had more than one rider!")
        failed = True
    if capacity_violations:
        print(f"FAIL: Riders exceeded capacity: {capacity_violations}")
        failed = True
    if missing_or_unexpected > 0:
        print("FAIL: Some orders neither got a rider nor remained cleanly waiting in READY!")
        failed = True
    if len(order_meta) < NUM_ORDERS:
        print(f"FAIL: Only {len(order_meta)}/{NUM_ORDERS} orders reached READY!")
        failed = True

    if failed:
        return 1
    print("PASS: All invariants held!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
