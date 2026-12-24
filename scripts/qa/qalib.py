"""Shared helpers for the QA scripts. Python 3.9+ standard library only."""
import base64, hashlib, hmac, http.client, json, os, random, ssl, threading, time, urllib.parse, uuid

HERE = os.path.dirname(os.path.abspath(__file__))


def load_env():
    path = os.path.join(HERE, "qa.env")
    if os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                os.environ.setdefault(k.strip(), v.strip())


load_env()
BASE = os.environ.get("BASE_URL", "http://localhost:8080").rstrip("/")
SECRET = os.environ.get("WEBHOOK_SECRET", "whsec_aiopen_r2_test")
URL = urllib.parse.urlsplit(BASE)
IS_LOCAL = URL.hostname in ("localhost", "127.0.0.1")
_local = threading.local()
bad_shapes = {}  # "METHOD path -> status": body, for every error that is not in the one agreed shape
server_errors = {}  # every 5xx seen
_lock = threading.Lock()


class Res:
    def __init__(self, status, headers, raw):
        self.status, self.headers, self.raw = status, headers, raw
        try:
            self.json = json.loads(raw)
        except ValueError:
            self.json = None

    @property
    def code(self):
        try:
            return self.json["error"]["code"]
        except (TypeError, KeyError):
            return None

    def __repr__(self):
        return f"{self.status} {self.raw[:200].decode('utf-8', 'replace')}"


def connect(timeout=30):
    if URL.scheme == "https":
        ctx = ssl.create_default_context()
        if IS_LOCAL:  # Caddy's own local certificate
            ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
        return http.client.HTTPSConnection(URL.hostname, URL.port, timeout=timeout, context=ctx)
    return http.client.HTTPConnection(URL.hostname, URL.port, timeout=timeout)


def error_shape_ok(r):
    e = r.json.get("error") if isinstance(r.json, dict) else None
    return isinstance(e, dict) and set(e) == {"code", "message", "details", "request_id"} and set(r.json) == {"error"}


def call(method, path, body=None, token=None, headers=None, raw=None):
    """One request. `body` is sent as JSON; `raw` (bytes) is sent untouched."""
    h = {}
    data = raw
    if body is not None:
        data = json.dumps(body).encode()
    if data is not None:
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    h.update(headers or {})
    if method == "POST" and data is None:
        data = b""
    for attempt in (0, 1):
        c = getattr(_local, "conn", None) or connect()
        _local.conn = c
        try:
            c.request(method, path, body=data, headers=h)
            resp = c.getresponse()
            r = Res(resp.status, {k.lower(): v for k, v in resp.getheaders()}, resp.read())
            break
        except (http.client.RemoteDisconnected, http.client.CannotSendRequest, BrokenPipeError, ConnectionResetError):
            c.close()
            _local.conn = None
            if attempt:
                raise
    if r.status >= 400 and method != "HEAD":
        key = f"{method} {path.split('?')[0]} -> {r.status}"
        with _lock:
            if not error_shape_ok(r):
                bad_shapes[key] = r.raw[:160].decode("utf-8", "replace")
            if r.status >= 500:
                server_errors[key] = r.raw[:160].decode("utf-8", "replace")
    return r


def get(path, token=None, **k):
    return call("GET", path, token=token, **k)


def post(path, body=None, token=None, **k):
    return call("POST", path, body, token, **k)


def sign(raw, t=None, secret=None):
    """X-Signature for exactly these bytes: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>."""
    t = int(time.time()) if t is None else t
    mac = hmac.new((secret or SECRET).encode(), str(t).encode() + b"." + raw, hashlib.sha256).hexdigest()
    return f"t={t},v1={mac}"


def webhook_body(order_id, amount, event_id=None, type_="payment.succeeded"):
    return json.dumps({"id": event_id or "evt_" + uuid.uuid4().hex, "type": type_,
                       "data": {"order_id": order_id, "amount": amount}}).encode()


def pay(order, **kw):
    raw = webhook_body(order["id"], order["total"], **kw)
    return post("/api/payments/webhook", raw=raw, headers={"X-Signature": sign(raw)})


def actors(riders=0, restaurants=0, customers=0, near=None, capacity=2):
    near = near or random_place()
    for _ in range(8):
        r = post("/api/eval/actors", {"riders": riders, "restaurants": restaurants, "customers": customers,
                                      "near": {"lat": near[0], "lng": near[1]}, "rider_capacity": capacity})
        if r.status != 429:
            break
        time.sleep(int(r.headers.get("retry-after", 10)) + 1)
    assert r.status in (200, 201), r
    r.json["near"] = near
    return r.json


def random_place():
    """A point far from other checks' riders, so scenarios cannot disturb each other."""
    return round(random.uniform(10, 40), 5), round(random.uniform(60, 100), 5)


def restaurant_at(lat, lng):
    """A restaurant at a known point (eval restaurants have a random, undisclosed one)."""
    for _ in range(8):
        r = post("/api/auth/register", {"name": "QA restaurant", "email": f"qa-{uuid.uuid4().hex}@example.com",
                                        "password": "qa-pass-" + uuid.uuid4().hex[:8], "role": "restaurant",
                                        "location": {"lat": lat, "lng": lng}})
        if r.status != 429:
            break
        time.sleep(int(r.headers.get("retry-after", 10)) + 1)
    assert r.status == 201, r
    return {"id": r.json["user_id"], "token": r.json["token"]}


def new_order(customer, restaurant, drop=None, total=250, key=None):
    b = {"restaurant_id": restaurant["id"], "total": total,
         "items": [{"name": "Biryani", "price": total, "quantity": 1}]}
    if drop:
        b["delivery"] = {"lat": drop[0], "lng": drop[1]}
    r = post("/api/orders", b, customer["token"], headers={"Idempotency-Key": key or uuid.uuid4().hex})
    assert r.status == 201, r
    return r.json


def set_status(order_id, status, who, **extra):
    return post(f"/api/orders/{order_id}/status", {"status": status, **extra}, who["token"])


def ready_order(customer, restaurant, **kw):
    o = new_order(customer, restaurant, **kw)
    assert pay(o).status == 200
    for s in ("ACCEPTED", "READY"):
        r = set_status(o["id"], s, restaurant)
        assert r.status == 200, r
    return o


def ping(rider, lat, lng, **extra):
    return post(f"/api/riders/{rider['id']}/location", {"lat": lat, "lng": lng, **extra}, rider["token"])


def offers(rider):
    r = get(f"/api/riders/{rider['id']}/offers", rider["token"])
    assert r.status == 200, r
    return r.json["offers"]


def wait_offer(rider, order_id=None, timeout=8, every=0.1):
    end = time.time() + timeout
    while time.time() < end:
        for o in offers(rider):
            if order_id is None or o["order_id"] == order_id:
                return o
        time.sleep(every)
    return None


def accept(rider, offer_id):
    return post(f"/api/riders/{rider['id']}/offers/{offer_id}/accept", None, rider["token"])


def order(order_id, who):
    return get(f"/api/orders/{order_id}", who["token"]).json


def north(point, metres):
    return point[0] + metres / 111_195.0, point[1]


def jwt(claims, secret):
    b = lambda x: base64.urlsafe_b64encode(x).rstrip(b"=")
    msg = b(b'{"alg":"HS256"}') + b"." + b(json.dumps(claims).encode())
    return (msg + b"." + b(hmac.new(secret.encode(), msg, hashlib.sha256).digest())).decode()


def jwt_claims(token):
    p = token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))


class Stream(threading.Thread):
    """Reads one SSE tracking stream and keeps (time, event, data)."""

    def __init__(self, order_id, token):
        super().__init__(daemon=True)
        self.events, self.closed_at, self.error = [], None, None
        self.conn = connect(timeout=60)
        self.conn.request("GET", f"/api/orders/{order_id}/track",
                          headers={"Authorization": "Bearer " + token, "Accept": "text/event-stream"})
        self.resp = self.conn.getresponse()
        self.status = self.resp.status
        self.start()

    def run(self):
        name, data = None, None
        try:
            while True:
                line = self.resp.readline()
                if not line:
                    break
                line = line.decode().rstrip("\r\n")
                if line.startswith(":"):
                    self.events.append((time.time(), "heartbeat", line))
                elif line.startswith("event:"):
                    name = line[6:].strip()
                elif line.startswith("data:"):
                    data = line[5:].strip()
                elif not line and data is not None:
                    self.events.append((time.time(), name, json.loads(data)))
                    name = data = None
        except Exception as e:  # noqa: BLE001 - recorded and reported by the check
            self.error = repr(e)
        self.closed_at = time.time()

    def of(self, name):
        return [d for _, n, d in list(self.events) if n == name]

    def wait(self, name, count=1, timeout=6):
        end = time.time() + timeout
        while time.time() < end and len(self.of(name)) < count:
            time.sleep(0.05)
        return self.of(name)
