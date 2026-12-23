#!/usr/bin/env python3
"""
Tomato Live load simulator (G2).
Spawns moving riders pinging every 5s, places orders over the configured window,
signs payment webhooks, transitions ACCEPTED -> READY, polls & accepts offers,
and completes PICKED_UP -> DELIVERED.

Verifies zero double-assignment and zero rider overload, and prints p50/p95 time-to-assign.
Zero third-party dependencies (Python 3 stdlib only).

Usage:
  python3 scripts/simulate.py --url http://localhost:3000 --riders 100 --orders 300 --duration 120
  python3 scripts/simulate.py --url http://localhost:3000 --fast
"""
import argparse
import concurrent.futures
import hashlib
import hmac
import json
import math
import random
import statistics
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid


def req(base, method, path, body=None, token=None, headers=None, timeout=15):
    hdrs = {"Content-Type": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if headers:
        hdrs.update(headers)
    data = body.encode("utf-8") if isinstance(body, str) else (json.dumps(body).encode("utf-8") if body is not None else None)
    r = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="ignore")
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw
    except Exception as e:
        return 0, str(e)


def sign_webhook(secret, raw_body):
    ts = str(int(time.time()))
    sig = hmac.new(secret.encode("utf-8"), f"{ts}.{raw_body}".encode("utf-8"), hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def percentile(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    k = (len(s) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return s[int(k)]
    return s[f] * (c - k) + s[c] * (k - f)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:3000")
    ap.add_argument("--riders", type=int, default=100)
    ap.add_argument("--orders", type=int, default=300)
    ap.add_argument("--restaurants", type=int, default=20)
    ap.add_argument("--customers", type=int, default=50)
    ap.add_argument("--capacity", type=int, default=2)
    ap.add_argument("--duration", type=int, default=120, help="seconds to spread order creation over")
    ap.add_argument("--secret", default="whsec_aiopen_r2_test")
    ap.add_argument("--fast", action="store_true", help="quick 25-rider, 60-order, 15s smoke run")
    args = ap.parse_args()

    if args.fast:
        args.riders, args.orders, args.restaurants, args.customers, args.duration = 25, 60, 10, 20, 15

    base = args.url.rstrip("/")
    # Fresh coordinates so prior test data never interferes
    near = {"lat": round(11.0 + random.random() * 12.0, 4), "lng": round(73.0 + random.random() * 12.0, 4)}

    st, health = req(base, "GET", "/health")
    if st != 200:
        print(f"FAIL: /health returned {st}: {health}")
        sys.exit(1)

    print(f"Seeding {args.riders} riders (cap={args.capacity}), {args.restaurants} restaurants, {args.customers} customers near {near}...")
    st, actors = req(base, "POST", "/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "rider_capacity": args.capacity,
        "near": near,
    })
    if st != 200:
        print(f"FAIL: /api/eval/actors returned {st}: {actors}")
        sys.exit(1)

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    stop_ev = threading.Event()
    lock = threading.Lock()
    ready_at = {}          # order_id -> timestamp when marked READY
    assign_latencies = []  # seconds from READY to accepted
    assigned_by = {}       # order_id -> rider_id
    double_assigned = []
    rider_active = {r["id"]: set() for r in riders}
    max_rider_load = {r["id"]: 0 for r in riders}
    delivered_count = 0
    errors = []

    def rider_loop(r):
        nonlocal delivered_count
        rid, tok = r["id"], r["token"]
        lat = near["lat"] + (random.random() * 2 - 1) * 0.008
        lng = near["lng"] + (random.random() * 2 - 1) * 0.008
        last_ping = 0.0
        while not stop_ev.is_set():
            now = time.time()
            # Ping location every 5s along a random walk
            if now - last_ping >= 5.0:
                lat += (random.random() * 2 - 1) * 0.0006
                lng += (random.random() * 2 - 1) * 0.0006
                req(base, "POST", f"/api/riders/{rid}/location", {"lat": lat, "lng": lng, "speed": 22.0}, token=tok)
                last_ping = now

            # Poll live offers and accept
            st_o, body_o = req(base, "GET", f"/api/riders/{rid}/offers", token=tok)
            if st_o == 200 and body_o and body_o.get("offers"):
                for off in body_o["offers"]:
                    oid = off["order_id"]
                    st_a, _ = req(base, "POST", f"/api/riders/{rid}/offers/{off['offer_id']}/accept", token=tok)
                    if st_a == 200:
                        t_acc = time.time()
                        with lock:
                            if oid in assigned_by and assigned_by[oid] != rid:
                                double_assigned.append((oid, assigned_by[oid], rid))
                            assigned_by[oid] = rid
                            rider_active[rid].add(oid)
                            if len(rider_active[rid]) > max_rider_load[rid]:
                                max_rider_load[rid] = len(rider_active[rid])
                            if oid in ready_at:
                                assign_latencies.append(max(0.0, t_acc - ready_at[oid]))

                        # Pick up and deliver quickly so slots recycle during the run
                        time.sleep(random.uniform(0.3, 1.0))
                        req(base, "POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, token=tok)
                        time.sleep(random.uniform(0.5, 1.5))
                        st_d, _ = req(base, "POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, token=tok)
                        if st_d == 200:
                            with lock:
                                rider_active[rid].discard(oid)
                                delivered_count += 1
            time.sleep(0.4)

    def place_one(idx):
        cust = random.choice(customers)
        rest = random.choice(restaurants)
        price = random.choice([120, 180, 240, 310])
        st_c, order = req(base, "POST", "/api/orders", {
            "restaurant_id": rest["id"],
            "items": [{"name": f"meal-{idx}", "qty": 1, "price": price}],
        }, token=cust["token"], headers={"Idempotency-Key": str(uuid.uuid4())})
        if st_c != 201:
            with lock:
                errors.append(f"create {idx}: {st_c}")
            return None
        oid = order["id"]
        raw_wh = json.dumps({
            "id": f"sim_{uuid.uuid4()}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": price},
        })
        st_p, _ = req(base, "POST", "/api/payments/webhook", raw_wh, headers={"X-Signature": sign_webhook(args.secret, raw_wh)})
        if st_p != 200:
            with lock:
                errors.append(f"pay {oid}: {st_p}")
            return oid
        req(base, "POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=rest["token"])
        st_r, _ = req(base, "POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=rest["token"])
        if st_r == 200:
            with lock:
                ready_at[oid] = time.time()
        return oid

    print(f"Starting {args.riders} rider threads and placing {args.orders} orders over {args.duration}s...")
    t0 = time.time()
    rider_pool = concurrent.futures.ThreadPoolExecutor(max_workers=args.riders)
    rider_futs = [rider_pool.submit(rider_loop, r) for r in riders]

    order_pool = concurrent.futures.ThreadPoolExecutor(max_workers=20)
    order_futs = []
    gap = args.duration / max(1, args.orders)
    for i in range(args.orders):
        order_futs.append(order_pool.submit(place_one, i))
        if gap > 0:
            time.sleep(gap)

    for f in order_futs:
        f.result()
    order_pool.shutdown(wait=True)

    # Drain window so remaining READY orders finish dispatch & delivery
    drain_until = time.time() + 25
    while time.time() < drain_until:
        with lock:
            if delivered_count >= len(ready_at):
                break
        time.sleep(0.5)

    stop_ev.set()
    for f in rider_futs:
        f.result()
    rider_pool.shutdown(wait=True)
    elapsed = time.time() - t0

    overloaded = [rid for rid, m in max_rider_load.items() if m > args.capacity]
    p50 = percentile(assign_latencies, 50)
    p95 = percentile(assign_latencies, 95)

    print("\n=== Tomato Live Simulation Report ===")
    print(f"Target:            {base}")
    print(f"Elapsed:           {elapsed:.1f}s")
    print(f"Orders READY:      {len(ready_at)} / {args.orders}")
    print(f"Orders Assigned:   {len(assigned_by)}")
    print(f"Orders Delivered:  {delivered_count}")
    print(f"Assign latency:    p50={p50:.2f}s  p95={p95:.2f}s  max={(max(assign_latencies) if assign_latencies else 0):.2f}s")
    print(f"Double assigned:   {len(double_assigned)}")
    print(f"Overloaded riders: {len(overloaded)}")
    print(f"Errors:            {len(errors)}")

    if double_assigned or overloaded or len(assigned_by) == 0:
        print("RESULT: FAIL")
        sys.exit(1)
    print("RESULT: PASS")


if __name__ == "__main__":
    main()
