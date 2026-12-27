# Tomato Live: order dispatch and live tracking backend

Backend for a food-delivery platform: idempotent orders, a strict order state machine,
signed payment webhooks, rider location ingestion in Redis GEO, an async dispatch worker
that offers each READY order to the nearest free rider (30 s to accept, then the next rider),
live tracking over Server-Sent Events with an updating ETA, and AI support grounded in tool
calls. Built for the India AI Open Round 2 brief ([docs/BRIEF.md](docs/BRIEF.md)).

- **Live:** https://tomato-live-pranav.malaysiawest.cloudapp.azure.com · API docs at **`/docs`** · health at `/actuator/health`
- **Design:** [ARCHITECTURE.md](ARCHITECTURE.md) · [WALKTHROUGH.md](docs/WALKTHROUGH.md)
  (double assignment, late accepts, location write scaling) · [ADRs](docs/adr) · [research](docs/RESEARCH.md)

## Guarantees, and where they live

| Guarantee | Mechanism |
|---|---|
| An order never gets two riders | Accept = one transaction of three conditional UPDATEs (offer PENDING and unexpired, order unassigned and READY, rider under capacity) + unique partial index "one ACCEPTED offer per order" |
| A rider never exceeds capacity | `UPDATE riders ... WHERE active_orders < capacity` + `CHECK (active_orders <= capacity)` |
| Late accept after 30 s is refused | `expires_at > now()` (database clock) inside the accept UPDATE → 409 `OFFER_EXPIRED` |
| Dispatch never runs in a request | READY inserts a row in `dispatch_jobs`; a `@Scheduled` worker claims jobs with `FOR UPDATE SKIP LOCKED` (9 concurrent pollers tested) |
| No duplicate orders | `Idempotency-Key` row + order insert + stored response in one transaction, keyed per user |
| Payment is processed once | HMAC over the raw body, 300 s tolerance, event id primary key; replay → 409 `DUPLICATE_EVENT` |
| No Postgres write per location ping | Redis GEO + last-seen ZSET; no location ping for 60 s → offline (atomic Lua sweep) |
| Customers pay what the items cost | Priced items set a floor; a lower `total` → 422 `TOTAL_MISMATCH`. There is no menu in the brief, so **item prices come from the client** and the floor only catches inconsistent bodies, not a client that lies about prices (ADR 0002) |
| Money on a cancelled order is not kept silently | Payment after cancel, or cancel after payment → `payment_status = REFUND_REQUIRED` + timeline event |
| Modules stay separate | Order publishes events; dispatch and tracking listen; ArchUnit fails the build on package cycles |

## Run locally

Requirements: Java 21, Docker.

```bash
docker run -d --name pg -e POSTGRES_USER=tomato -e POSTGRES_PASSWORD=tomato -e POSTGRES_DB=tomato -p 5432:5432 postgres:16-alpine
docker run -d --name redis -p 6379:6379 redis:7-alpine
export JWT_SECRET=$(openssl rand -hex 32) PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test EVAL_ENABLED=true \
       ADMIN_EMAIL=admin@tomato.local ADMIN_PASSWORD=admin-pass-123 LOG_FORMAT=
./mvnw spring-boot:run          # http://localhost:8080/docs
```

Or the production stack (app + Postgres + Redis + Caddy):
`cp .env.example .env` (fill it in), then `docker compose -f deploy/docker-compose.prod.yml --env-file .env up -d --build`.
Every variable is documented in [.env.example](.env.example); VM setup is in [docs/AZURE_HANDOFF.md](docs/AZURE_HANDOFF.md).

## Test logins

- **Any role, instantly:** `POST /api/eval/actors` (when `EVAL_ENABLED=true`) returns riders, restaurants
  and customers with JWTs. Riders start online within ~1.5 km of `near`.
  **Riders must keep pinging** `POST /api/riders/{id}/location` at least every 60 s to stay
  dispatchable (the brief's M3 rule). An eval rider that hasn't pinged for 60 s after creation is
  offline, and its orders wait with `NO_RIDER_AVAILABLE` until a rider pings again.
- **Admin:** the account from `ADMIN_EMAIL` / `ADMIN_PASSWORD`, via `POST /api/auth/login`.
- **Self sign-up:** `POST /api/auth/register` with role `customer`, `restaurant` (needs `location`) or `rider`.

## API walkthrough (curl)

```bash
B=http://localhost:8080
A=$(curl -s -X POST $B/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}')
CUST=$(echo $A | jq -r '.customers[0].token');   REST=$(echo $A | jq -r '.restaurants[0].token')
RID=$(echo $A | jq -r '.restaurants[0].id');     RIDER=$(echo $A | jq -r '.riders[0].id')
RTOK=$(echo $A | jq -r '.riders[0].token')

# Auth
curl -s -X POST $B/api/auth/register -H 'Content-Type: application/json' \
  -d '{"name":"Asha","email":"asha@example.com","password":"secret123","role":"customer"}'
curl -s -X POST $B/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"asha@example.com","password":"secret123"}'

# 1. Place an order (idempotent). Same key + same body → same order; same key + other body → 422.
O=$(curl -s -X POST $B/api/orders -H "Authorization: Bearer $CUST" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $(uuidgen)" \
  -d "{\"restaurant_id\":\"$RID\",\"items\":[{\"name\":\"Masala dosa\",\"price\":120,\"quantity\":2}],\"delivery\":{\"lat\":12.98,\"lng\":77.60}}")
OID=$(echo $O | jq -r .id); TOTAL=$(echo $O | jq -r .total)

# 2. Mock payment provider: signed webhook
BODY="{\"id\":\"evt_$OID\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"$OID\",\"amount\":$TOTAL}}"
T=$(date +%s); SIG=$(printf '%s' "$T.$BODY" | openssl dgst -sha256 -hmac whsec_aiopen_r2_test -hex | awk '{print $NF}')
curl -s -X POST $B/api/payments/webhook -H 'Content-Type: application/json' -H "X-Signature: t=$T,v1=$SIG" -d "$BODY"

# 3. Restaurant: accept (only after payment), then READY (enqueues dispatch)
curl -s -X POST $B/api/orders/$OID/status -H "Authorization: Bearer $REST" -H 'Content-Type: application/json' -d '{"status":"ACCEPTED"}'
curl -s -X POST $B/api/orders/$OID/status -H "Authorization: Bearer $REST" -H 'Content-Type: application/json' -d '{"status":"READY"}'

# 4. Riders: ping location; the worker offers the order to the nearest one within ~1 s; accept within 30 s
curl -s -X POST $B/api/riders/$RIDER/location -H "Authorization: Bearer $RTOK" -H 'Content-Type: application/json' -d '{"lat":12.972,"lng":77.595}'
sleep 1
for i in 0 1; do   # whichever rider got the offer: {"offers":[{"offer_id","order_id"}]}
  RIDER=$(echo $A | jq -r ".riders[$i].id"); RTOK=$(echo $A | jq -r ".riders[$i].token")
  OFFER=$(curl -s $B/api/riders/$RIDER/offers -H "Authorization: Bearer $RTOK" | jq -r '.offers[0].offer_id // empty')
  [ -n "$OFFER" ] && break
done
curl -s -X POST $B/api/riders/$RIDER/offers/$OFFER/accept -H "Authorization: Bearer $RTOK"
# or decline so the next rider gets it at once: POST .../offers/$OFFER/reject

# 5. Track (SSE). Browsers: new EventSource(`/api/orders/${id}/track?access_token=${jwt}`)
curl -N $B/api/orders/$OID/track -H "Authorization: Bearer $CUST"

# 6. Pickup and delivery (assigned rider)
curl -s -X POST $B/api/orders/$OID/status -H "Authorization: Bearer $RTOK" -H 'Content-Type: application/json' -d '{"status":"PICKED_UP"}'
curl -s -X POST $B/api/orders/$OID/status -H "Authorization: Bearer $RTOK" -H 'Content-Type: application/json' -d '{"status":"DELIVERED"}'

# Read
curl -s $B/api/orders/$OID -H "Authorization: Bearer $CUST"            # always has id, status, total
curl -s $B/api/orders/$OID/timeline -H "Authorization: Bearer $CUST"
curl -s "$B/api/orders?limit=20" -H "Authorization: Bearer $CUST"

# AI support and ops
curl -s -X POST $B/api/support/ask -H "Authorization: Bearer $CUST" -H 'Content-Type: application/json' \
  -d "{\"order_id\":\"$OID\",\"question\":\"Why is my order late?\"}"
curl -s $B/api/support/orders/$OID/delay -H "Authorization: Bearer $CUST"
ADMIN=$(curl -s -X POST $B/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin@tomato.local","password":"admin-pass-123"}' | jq -r .token)
curl -s "$B/api/support/delays?all=true" -H "Authorization: Bearer $ADMIN"
curl -s "$B/api/ops/surge?lat=12.9716&lng=77.5946" -H "Authorization: Bearer $ADMIN"   # bonus: surge level
```

`GET /api/riders/{id}/offers` returns exactly the brief's shape, `{"offers": [{"offer_id", "order_id"}]}`.
Whether an offer is a batch (`kind` `SOLO`/`BATCH`, `batched_with`) and the surge level are stored
on the offer and shown in the order's `OFFER_CREATED` timeline event. Batching only happens when
waiting orders are at least as many as free riders nearby; otherwise the nearest available rider
always gets the offer.

### Tracking events (SSE)

`GET /api/orders/{id}/track` (owner customer, owner restaurant, assigned rider, admin). Token via
`Authorization: Bearer` or `?access_token=` (this route only, since `EventSource` cannot set headers).

| Event | When | Data |
|---|---|---|
| `snapshot` | on connect | status, payment_status, rider_id, rider_location, eta_seconds |
| `rider_assigned` | a rider accepted | rider_id, status |
| `location` | every rider ping (~5 s) | lat, lng, eta_seconds, remaining_meters, speed_mps, speed_source |
| `status` | every status change | status, rider_id; the stream ends after DELIVERED or CANCELLED |
| `payment` | payment confirmed | payment_status |
| `:heartbeat` comment | every 15 s | keeps proxies from closing the stream (streams also end after 30 min; EventSource reconnects) |

ETA = remaining route (rider → restaurant → customer before pickup, rider → customer after)
× 1.3 road factor ÷ the rider's smoothed speed, falling back to a 20 km/h city average.

### Errors

Every error has one shape, and every response carries `X-Request-Id`:

```json
{"error":{"code":"OFFER_EXPIRED","message":"The 30 second window to accept this offer has passed","details":{"expired_at":"..."},"request_id":"..."}}
```

| Status | Codes |
|---|---|
| 400 | `VALIDATION_ERROR`, `MALFORMED_JSON`, `IDEMPOTENCY_KEY_REQUIRED`, `MISSING_HEADER` |
| 401 | `UNAUTHORIZED`, `INVALID_CREDENTIALS`, `INVALID_SIGNATURE`, `STALE_SIGNATURE` |
| 403 | `FORBIDDEN` (wrong role or not your order) |
| 404 | `NOT_FOUND`, `RESTAURANT_NOT_FOUND`, `ORDER_NOT_FOUND`, `OFFER_NOT_FOUND` |
| 409 | `ILLEGAL_TRANSITION`, `PAYMENT_PENDING`, `RIDER_NOT_ASSIGNED`, `OFFER_EXPIRED`, `ORDER_ALREADY_ASSIGNED`, `RIDER_AT_CAPACITY`, `ORDER_NOT_AVAILABLE`, `DUPLICATE_EVENT`, `CONCURRENT_UPDATE`, `EMAIL_TAKEN` |
| 422 | `IDEMPOTENCY_KEY_REUSED`, `AMOUNT_MISMATCH`, `TOTAL_MISMATCH` |
| 429 | `RATE_LIMITED` (with `Retry-After`) |

## Order state machine

```
PLACED ──(restaurant, after payment)──► ACCEPTED ──(restaurant)──► READY ──(assigned rider)──► PICKED_UP ──(assigned rider)──► DELIVERED
  │                                        │                          │
  └─► CANCELLED (customer, restaurant)     └─► CANCELLED (restaurant)  └─► CANCELLED (restaurant; frees the rider)
```
Admins can make any legal move. Anything else → 409 `ILLEGAL_TRANSITION`. Details in [ADR 0003](docs/adr/0003-order-state-machine.md).

## Tests and simulator

```bash
./mvnw test      # unit tests (fast)
./mvnw verify    # + Testcontainers integration tests against real Postgres 16 and Redis 7 (needs Docker)

# Simulator (G2): 200 orders, 100 moving riders. Stress: --orders 300 --minutes 2 --ignore 0.1
./mvnw -q test-compile exec:java -Dexec.classpathScope=test -Dexec.mainClass=com.tomato.live.sim.Simulator \
  -Dexec.args="--base http://localhost:8080 --riders 100 --orders 200 --minutes 2"
```

CI runs the simulator (30 riders, 90 orders) on every push against the real jar and checks the
invariants in SQL. Last local stress run (prod compose stack, batching and surge on, 5% of offers
ignored on purpose): 100 riders, 300 orders in 2 minutes → 300 assigned and delivered,
**0 double assignments, 0 capacity breaches**, READY → assigned p50 ≈ 0.5 s.

`./mvnw verify`: 226 tests (148 unit, 78 integration), 90% instruction coverage
(report in `target/site/jacoco-merged`).

## Feature status

| Requirement | Status | Where |
|---|---|---|
| M1 Auth, roles, validation, one error format | Done | `auth`, `common` |
| M2 State machine, idempotent creation | Done | `order`, `common/IdempotencyService` |
| M3 Locations in Redis GEO, offline after 60 s | Done | `location`, `rider` |
| M4 Dispatch: nearest rider, 30 s accept, race-safe | Done | `dispatch` |
| M5 Live tracking (SSE) with ETA | Done | `tracking` |
| M6 Signed webhook, idempotent, accept only after payment | Done | `payment` |
| M7 AI support via tool calls + delay classifier | Done (any OpenAI-compatible model such as Gemini, or Azure OpenAI, when configured; deterministic fallback otherwise) | `support` |
| Eval hook `POST /api/eval/actors` | Done (only when `EVAL_ENABLED=true`) | `eval` |
| G1 Integration tests for dispatch races | Done | `src/test/.../dispatch` |
| G2 Simulator (200 orders, 100 moving riders) | Done | `src/test/.../sim/Simulator.java` |
| Bonus: rate limiting | Done | `common/RateLimitInterceptor` |
| Bonus: surge-aware assignment | Done ([ADR 0009](docs/adr/0009-batching-and-surge.md)) | `dispatch/SurgeMonitor`, `SurgeAwareStrategy`, `GET /api/ops/surge` |
| Bonus: batching 2 orders on one route | Done ([ADR 0009](docs/adr/0009-batching-and-surge.md)) | `dispatch/SurgeAwareStrategy` |
| Live deployment | Done: every push to main that passes CI deploys to the Azure VM | `deploy/`, `.github/workflows/deploy.yml` |

## AI usage log

| Date | Tool | Task | What the human changed or decided |
|---|---|---|---|
| 2026-12-21 | Claude Code (Opus) | Agent team setup (AGENTS.md, subagents, hooks) | Wrote the orchestration prompt, stack and non-negotiables |
| 2026-12-21 | Claude Code (Opus) | Schema, auth, orders, idempotency, webhook, dispatch, tracking, support, tests, deploy files | Chose the stack and the 3-UPDATE accept design up front; chose 409 for replayed webhooks after Claude flagged the brief's wording |
| 2026-12-21 | Claude subagents | Concurrency, security and spec reviews; docs drafts | Findings fixed: worker deadlock on rider locks, cancel-vs-offer race, placeholder secrets, query-token scope |
| 2026-12-21 | Claude (separate review session) | Harsh tech-lead review with probe tests | Asked for the review; all 9 major findings were fixed (offline = no location ping, price floor, refund flag, SSE shutdown and ordering, self-healing tracking, logging, module cycles, missing tests) |
| 2026-12-22 | Claude Code (Opus) | Minor review fixes, CI simulator, coverage, batching + surge bonus | Asked for everything except the live deploy; trade-offs Claude chose are recorded in ADRs 0002, 0007 and 0009 |
| 2026-12-23 | Claude Code (DevOps thread) | Azure VM, Compose + Caddy, OIDC deploy via run-command, backups, uptime monitor | Chose Azure for Students, approved each paid resource, kept SSH closed (no stored key), picked Gemini free tier and entered the key on the server |
| 2026-12-24 | Claude (separate QA and review sessions) | QA against the brief (13 bugs) and a second code review | Set the rule "test against the brief, not the README"; approved one live load run; all bugs except the deliberate N2 trade-off fixed |
| 2026-12-25 | Claude Code (Opus) | AI answer guards (Hindi/Hinglish, echo, script, injection), batching rule, offers shape | Chose "batch only when busy" so the nearest rider wins in quiet times; asked for the offers list to be exactly `{offer_id, order_id}`; ran live Gemini probes until 0 false statuses |
| 2026-12-26 | Claude Code (Opus) | 1 s Redis timeout with `RedisDownIT`; dispatch retry backoff with jitter; design and onboarding docs | Found the Redis hang while studying the code; asked for exponential backoff with jitter; decided not to build a Postgres location fallback |
