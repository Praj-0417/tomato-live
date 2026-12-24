#!/usr/bin/env python3
"""Dispatch load: 100 moving riders, 300 orders in 2 minutes, then assert nobody was double assigned.

  load.py [--riders 100] [--orders 300] [--minutes 2] [--ignore 0.05]

Independent of the repo's own Simulator. Riders fire duplicate parallel accepts, keep some offers
unanswered and carry orders for 5 to 20 s, so capacity is really under pressure. Verdicts come from
GET /api/orders and the timelines, not from what the riders believe.
Refuses a non-local target unless QA_ALLOW_LIVE_LOAD=1. For a second opinion in SQL see assert.sql.
"""
import argparse, collections, concurrent.futures as cf, os, random, sys, threading, time
import qalib as q

p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
p.add_argument("--riders", type=int, default=100)
p.add_argument("--orders", type=int, default=300)
p.add_argument("--minutes", type=float, default=2)
p.add_argument("--ignore", type=float, default=0.05)
a = p.parse_args()
if not q.IS_LOCAL and os.environ.get("QA_ALLOW_LIVE_LOAD") != "1":
    sys.exit("Not a local target. Set QA_ALLOW_LIVE_LOAD=1 only when the owner has asked for a live load run.")

act = q.actors(a.riders, 10, 50, capacity=2)
stop = threading.Event()
lock = threading.Lock()
created, ready_at, assigned_at, codes, errors = [], {}, {}, collections.Counter(), []
delivered, breaches, slow = set(), [], []


def rider_loop(r):
    lat, lng = q.north(act["near"], random.uniform(-1500, 1500))
    carrying, ignored, next_ping = {}, set(), time.time() + random.uniform(0, 5)
    pool = cf.ThreadPoolExecutor(3)
    while not stop.is_set():
        try:
            if time.time() >= next_ping:
                lat += random.uniform(-3e-4, 3e-4)
                lng += random.uniform(-3e-4, 3e-4)
                t = time.time()
                codes["ping", q.ping(r, lat, lng).status] += 1
                slow.append(time.time() - t)
                next_ping += 5
            for o in q.offers(r):
                if o["offer_id"] in ignored:
                    continue
                if random.random() < a.ignore:
                    ignored.add(o["offer_id"])
                    continue
                rs = list(pool.map(lambda _: q.accept(r, o["offer_id"]), range(3)))
                wins = sum(x.status == 200 for x in rs)
                for x in rs:
                    codes["accept", x.status, x.code] += 1
                if wins:
                    carrying[o["order_id"]] = time.time() + random.uniform(5, 20)
                    with lock:
                        if o["order_id"] in assigned_at or wins > 1:
                            breaches.append(("accepted twice", o["order_id"]))
                        assigned_at[o["order_id"]] = time.time()
                    if len(carrying) > 2:
                        breaches.append(("over capacity", r["id"]))
            for oid, due in list(carrying.items()):
                if time.time() >= due:
                    s = [q.set_status(oid, x, r).status for x in ("PICKED_UP", "DELIVERED")]
                    codes["deliver", *s] += 1
                    if s == [200, 200]:
                        delivered.add(oid)
                    del carrying[oid]
        except Exception as e:  # noqa: BLE001
            errors.append(repr(e))
        time.sleep(random.uniform(0.5, 1))


def place(i):
    c, s = act["customers"][i % 50], act["restaurants"][i % 10]
    try:
        o = q.ready_order(c, s)
        with lock:
            ready_at[o["id"]] = time.time()
            created.append((o["id"], c))
    except Exception as e:  # noqa: BLE001
        errors.append(repr(e))


threads = [threading.Thread(target=rider_loop, args=(r,), daemon=True) for r in act["riders"]]
for t in threads:
    t.start()
t0 = time.time()
with cf.ThreadPoolExecutor(20) as ex:
    for i in range(a.orders):
        ex.submit(place, i)
        time.sleep(max(0, t0 + (i + 1) * a.minutes * 60 / a.orders - time.time()))
print(f"{len(created)} orders READY after {time.time() - t0:.0f} s; draining", flush=True)
end = time.time() + 150
while time.time() < end and len(delivered) < len(created):
    time.sleep(1)
stop.set()
for t in threads:
    t.join(10)

double, not_delivered = [], []
for oid, c in created:
    ev = q.get(f"/api/orders/{oid}/timeline", c["token"]).json
    if sum(e["type"] == "RIDER_ASSIGNED" for e in ev["events"]) != 1:
        double.append(oid)
    if ev["status"] != "DELIVERED":
        not_delivered.append((oid, ev["status"]))
lat = sorted(assigned_at[o] - ready_at[o] for o in assigned_at if o in ready_at)
slow.sort()
pc = lambda xs, f: xs[int(len(xs) * f)] if xs else float("nan")
print(f"orders {len(created)}/{a.orders}, delivered {len(created) - len(not_delivered)}, elapsed {time.time() - t0:.0f} s")
print(f"READY to accepted: p50 {pc(lat, .5):.2f} s, p95 {pc(lat, .95):.2f} s, max {pc(lat, .999):.2f} s")
print(f"ping latency: p50 {pc(slow, .5) * 1000:.0f} ms, p99 {pc(slow, .99) * 1000:.0f} ms")
print("responses:", dict(codes))
print("client errors:", len(errors), errors[:3], "| 5xx:", q.server_errors)
print("not assigned exactly once:", len(double), "| over capacity or double accept:", breaches, "| undelivered:", not_delivered[:5])
ok = not (double or breaches or not_delivered or errors or q.server_errors) and len(created) == a.orders
print("RESULT:", "PASS" if ok else "FAIL")
sys.exit(0 if ok else 1)
