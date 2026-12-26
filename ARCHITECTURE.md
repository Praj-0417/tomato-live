# Tomato Live: architecture

A modular monolith: one Spring Boot app, one package per module. PostgreSQL holds the
truth and every safety rule. Redis holds hot, rebuildable state: rider positions,
presence and tracking fan-out. Dispatch is a Postgres job queue drained by a scheduled
worker inside the same app, never inside an HTTP request. Decisions are recorded in
[docs/adr](docs/adr/), and the background reading is in [RESEARCH.md](docs/RESEARCH.md).

## Components

```mermaid
flowchart LR
  subgraph Clients
    CU[Customer]
    RE[Restaurant]
    RI[Rider app]
    PP[Mock payment provider]
    GR[Grader scripts]
  end
  subgraph VM["Azure VM: Docker Compose"]
    CADDY["Caddy :80/:443<br/>auto TLS, flush_interval -1, no encode"]
    subgraph APP["app: Spring Boot, 1..N instances"]
      AUTH[auth]
      ORDER[order]
      PAY[payment]
      LOC[location]
      DISP["dispatch<br/>worker + offers"]
      TRACK["tracking<br/>SSE gateway"]
      SUP["support<br/>(AI + delay classifier)"]
      EVAL["eval<br/>(EVAL_ENABLED)"]
    end
    PG[("PostgreSQL 16<br/>orders, offers, jobs, keys")]
    RD[("Redis 7<br/>GEO, last-seen, pub/sub")]
  end
  AOAI["LLM: OpenAI-compatible e.g. Gemini, or Azure OpenAI (optional)"]

  CU & RE & RI & PP & GR --> CADDY --> APP
  ORDER -->|"CAS status, events, enqueue job"| PG
  PAY -->|"payment_events + PAID"| PG
  DISP -->|"claim jobs SKIP LOCKED, offers, accept"| PG
  DISP -->|GEOSEARCH| RD
  LOC -->|"pipelined GEOADD/ZADD/HSET, PUBLISH"| RD
  LOC -.->|"only on online/offline change"| PG
  TRACK -->|"PSUBSCRIBE track:order:*"| RD
  SUP --> PG
  SUP --> RD
  SUP -.-> AOAI
```

## Modules

| Package | Responsibility |
|---|---|
| `auth` | Register/login, HS256 JWT (`sub` = user id, `role` claim) via Spring Security's resource server, admin bootstrap from env. `?access_token=` is accepted only on the track route. |
| `common` | The one error shape `{"error":{"code","message","details","request_id"}}` (`GlobalExceptionHandler`, `LockConflictHandler`), request ids, `IdempotencyService`, `AfterCommit`, OpenAPI config, `Geo`/`LatLng`. |
| `order` | Idempotent create, read, list, timeline, and the state machine (`OrderTransitions`, compare-and-set in `OrderRepository.transition`). Publishes `OrderEvents` (`Cancelling` before the CAS, `StatusChanged` after it); it never calls dispatch or tracking. |
| `payment` | Signed webhook: HMAC over raw bytes, tolerance window, dedupe by event id, amount check (ADR 0004). |
| `dispatch` | `dispatch_jobs` queue, `DispatchWorker` (poll + offer-expiry sweep), `DispatchService` (one job, one transaction), `NearestRiderStrategy`, offers, and the accept transaction (`OfferService`). `OrderLifecycleListener` reacts to order events in the same transaction: READY enqueues a job; CANCELLED/DELIVERED cancel offers and release the rider slot. |
| `rider` | Rider state shared by several modules: `RiderRepository` (capacity counter, online flag) and `RiderPresence` (Redis GEO, last-seen ZSET, location hash). Depends on no feature module. |
| `location` | Ping ingestion, rolling speed, `OfflineSweeper` (60 s without a location ping → offline, atomic Lua sweep), rebuilds lost tracking projections from Postgres. |
| `tracking` | SSE endpoint, the Redis pub/sub → SSE gateway, tracking projections in Redis (`TrackingState`), `EtaCalculator`. `OrderTrackingListener` pushes status events after commit. Streams close on DELIVERED/CANCELLED, timeout and shutdown; each client has its own bounded outbox and virtual-thread writer, and only location updates are ever dropped. |
| `eval` | `POST /api/eval/actors` grader hook. The bean exists only when `EVAL_ENABLED=true`. |
| `spike` | `/spike/db`, `/spike/redis`, `/spike/sse` deployment checks, profile `spike` only. |
| `support` | AI support (`/api/support/ask`), delay classifier, see below. |

### Endpoints

| Method + path | Who | Notes |
|---|---|---|
| `POST /api/auth/register`, `POST /api/auth/login` | public | Returns `{user_id, role, token}` |
| `POST /api/orders` | customer | `Idempotency-Key` required (ADR 0002) |
| `GET /api/orders`, `GET /api/orders/{id}`, `GET /api/orders/{id}/timeline` | owner customer/restaurant, assigned rider (or one holding the offer), admin | List is filtered by role |
| `POST /api/orders/{id}/status` | per ADR 0003 | Body `{"status": "READY"}` (aliases `to`, `new_status`, `state`) |
| `GET /api/orders/{id}/track` | as GET order | SSE (ADR 0008) |
| `POST /api/riders/{id}/location` | that rider | Ping (ADR 0007) |
| `GET /api/riders/{id}/offers` | that rider, admin | `{"offers":[{"offer_id","order_id"}]}`, live offers only |
| `POST /api/riders/{id}/offers/{offerId}/accept` / `.../reject` | that rider | |
| `POST /api/payments/webhook` | signature | `X-Signature: t=…,v1=…` |
| `POST /api/eval/actors` | public, when `EVAL_ENABLED=true` | Grader hook |
| `POST /api/support/ask` | customer (own orders), restaurant (own), admin | AI support, 10/min per user |
| `GET /api/support/orders/{id}/delay` | as GET order | Delay classification for one order |
| `GET /api/support/delays` | admin | Ops view of delayed active orders |
| `/docs`, `/v3/api-docs`, `/actuator/health` | public | |

## Flow (a): order → payment → READY → dispatch → accept or timeout → delivery

```mermaid
sequenceDiagram
  autonumber
  actor Cu as Customer
  actor Re as Restaurant
  participant PP as Payment provider
  participant API as App (HTTP)
  participant PG as Postgres
  participant W as Dispatch worker
  participant RD as Redis
  actor A as Rider A
  actor B as Rider B

  Cu->>API: POST /api/orders (Idempotency-Key)
  API->>PG: one tx: key row + order PLACED + event + stored response
  API-->>Cu: 201 {id, status: PLACED, total}
  PP->>API: POST /api/payments/webhook (X-Signature)
  API->>PG: one tx: INSERT payment_events (PK = event id), payment_status = PAID
  API-->>PP: 200 (replay: 409 DUPLICATE_EVENT)
  Re->>API: POST /api/orders/:id/status ACCEPTED
  API->>PG: CAS PLACED to ACCEPTED AND payment_status = PAID
  Re->>API: POST /api/orders/:id/status READY
  API->>PG: one tx: CAS ACCEPTED to READY + INSERT dispatch_jobs
  loop every 250 ms on every instance
    W->>PG: claim due jobs (FOR UPDATE SKIP LOCKED, 15 s lease)
  end
  W->>RD: GEOSEARCH around restaurant (1, 2, 4, 8 km)
  W->>PG: one tx: lock order, lock rider A (SKIP LOCKED), INSERT offer, expires_at = now() + 30 s
  A->>API: GET /api/riders/A/offers
  alt A accepts within 30 s
    A->>API: POST /api/riders/A/offers/:offerId/accept
    API->>PG: one tx: offer to ACCEPTED, order.rider_id = A, active_orders + 1, job DONE
    API->>RD: after commit: rider:A:orders, order:id:track, PUBLISH rider_assigned
    API-->>A: 200
  else no answer in 30 s
    W->>PG: expiry sweep: offer to EXPIRED, wake job
    W->>RD: GEOSEARCH again (A already tried, skipped)
    W->>PG: INSERT offer for rider B
    A->>API: late accept
    API-->>A: 409 OFFER_EXPIRED
    B->>API: POST /api/riders/B/offers/:offerId/accept
    API-->>B: 200 (same three guarded UPDATEs)
  end
  A->>API: POST /api/orders/:id/status PICKED_UP (the assigned rider, A or B)
  A->>API: POST /api/orders/:id/status DELIVERED
  API->>PG: CAS PICKED_UP to DELIVERED, active_orders - 1
```

## Flow (b): rider ping → Redis → pub/sub → customer SSE

```mermaid
sequenceDiagram
  actor D as Rider app
  participant I1 as App instance 1
  participant RD as Redis
  participant I2 as App instance 2
  actor C as Customer (EventSource)

  Note over I1,I2: every instance PSUBSCRIBEs track:order:* once at startup
  C->>I2: GET /api/orders/:id/track?access_token=JWT
  I2->>I2: access check, snapshot from Postgres + rider:id:loc
  I2-->>C: event: snapshot
  loop every 5 s
    D->>I1: POST /api/riders/:id/location {lat, lng}
    I1->>RD: HGETALL rider:id:loc, ZSCORE riders:last_seen
    I1->>RD: pipeline: GEOADD riders:geo, ZADD riders:last_seen, HSET + EXPIRE rider:id:loc
    I1->>RD: SMEMBERS rider:id:orders
    I1->>RD: per order: HGETALL order:oid:track, PUBLISH track:order:oid {lat, lng, eta_seconds}
    I1-->>D: 200 {online, speed_mps, tracked_orders}
    RD-->>I2: pmessage track:order:oid
    I2-->>C: event: location
  end
  Note over I2,C: ":heartbeat" comment every 15 s keeps the stream open
```

## Data model (`V1__init.sql`)

```mermaid
erDiagram
  users ||--o| restaurants : "is a"
  users ||--o| riders : "is a"
  users ||--o{ orders : "customer_id"
  restaurants ||--o{ orders : "restaurant_id"
  riders |o--o{ orders : "rider_id"
  orders ||--o{ order_events : "timeline"
  orders ||--o{ payment_events : "paid by"
  orders ||--o{ dispatch_jobs : "queued as"
  orders ||--o{ offers : "offered as"
  riders ||--o{ offers : "receives"
  users ||--o{ idempotency_keys : "owns"

  users {
    uuid id PK
    text role "CUSTOMER RESTAURANT RIDER ADMIN"
    text name
    text email UK
    text password_hash
    float8 home_lat "default drop-off"
    float8 home_lng
    timestamptz created_at
  }
  restaurants {
    uuid id PK, FK "users.id"
    text name
    float8 lat
    float8 lng
    timestamptz created_at
  }
  riders {
    uuid id PK, FK "users.id"
    int capacity "1 to 10"
    int active_orders "CHECK 0 to capacity"
    text status "ONLINE OFFLINE"
    timestamptz status_at
    timestamptz created_at
  }
  orders {
    uuid id PK
    uuid customer_id FK
    uuid restaurant_id FK
    uuid rider_id FK "null until accept"
    text status "PLACED .. DELIVERED, CANCELLED"
    text payment_status "PENDING PAID"
    numeric total "must be positive"
    jsonb items
    float8 drop_lat
    float8 drop_lng
    timestamptz created_at
    timestamptz updated_at
    timestamptz ready_at
    timestamptz assigned_at
    timestamptz picked_up_at
    timestamptz delivered_at
    timestamptz cancelled_at
  }
  order_events {
    bigserial id PK
    uuid order_id FK
    text type
    text from_status
    text to_status
    uuid actor_id
    text actor_role
    jsonb data
    timestamptz created_at
  }
  idempotency_keys {
    uuid user_id PK, FK
    text idem_key PK
    text request_hash
    int response_status
    jsonb response_body
    timestamptz created_at
  }
  payment_events {
    text event_id PK "replay dedupe"
    uuid order_id FK
    text type
    numeric amount
    timestamptz received_at
  }
  dispatch_jobs {
    bigserial id PK
    uuid order_id FK "one open job per order"
    text status "PENDING RUNNING DONE CANCELLED"
    timestamptz run_at
    timestamptz locked_until "lease"
    int attempts
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
  offers {
    uuid id PK
    uuid order_id FK "one PENDING and one ACCEPTED per order"
    uuid rider_id FK
    text status "PENDING ACCEPTED EXPIRED REJECTED CANCELLED"
    float8 distance_m
    timestamptz created_at
    timestamptz expires_at "compared with DB now()"
    timestamptz responded_at
  }
```

The rules that live in the schema:
- `offers_one_accepted_per_order`: unique on `(order_id) WHERE status = 'ACCEPTED'`. Never two riders for one order.
- `offers_one_pending_per_order`: unique on `(order_id) WHERE status = 'PENDING'`. One live offer at a time.
- `riders_capacity_not_exceeded`: `CHECK (active_orders >= 0 AND active_orders <= capacity)`.
- `dispatch_jobs_one_open_per_order`: unique on `(order_id) WHERE status IN ('PENDING','RUNNING')`.
- `idempotency_keys` PK `(user_id, idem_key)` and `payment_events` PK `event_id`.

## Scaling

**Orders.** 50,000 orders/day ÷ 86,400 s ≈ **0.6 orders/s** on average. Meal peaks might
run 5–10× that (our assumption): about 3–6 orders/s. The grader's run is 300 orders in
2 minutes, 2.5 orders/s. One order makes about 25 small Postgres writes on the happy path
(create 4, payment 3, accept by restaurant 2, READY 3, offer ≈4, rider accept 5, pickup 2,
delivery 3). That is ~15 writes/s on average and ~150/s at a 10× peak, which one Postgres
handles easily. **Postgres is touched only on state changes**, never per ping.

**Pings.** 5,000 online riders ÷ 5 s = **1,000 pings/s**. Each ping does three small reads,
one pipelined write (GEOADD + ZADD + HSET + EXPIRE), and per carried order an HGETALL + PUBLISH.
That is roughly 7–9k Redis commands/s, comfortably within one Redis node. The single-row
Postgres update happens only when a rider comes back online after silence.

**Dispatch.** Each instance polls every 250 ms and claims up to 20 jobs; each job is one
short transaction. GEOSEARCH cost depends on the riders near the restaurant, not on fleet size.

**N app instances stay correct, but only one is run and tested.** Jobs are claimed with
SKIP LOCKED, and the order and rider row locks and partial unique indexes stop double offers
and double assignment; `DispatchIT` runs 9 concurrent pollers against one database. The
sweepers are idempotent (the offline sweep is one atomic Lua script). SSE fan-out goes
through Redis pub/sub, so no sticky sessions, but every instance receives every tracking
message, which is the first thing to change before scaling out (below). Production runs one
instance on one VM, which is what the brief needs.

**What to shard next, in order:**
1. Location by zone: `riders:geo:{zone}` keys and a zone column on jobs so workers own zones.
2. Pub/sub: subscribe per order on connect instead of `track:order:*` on every instance, or use
   Redis Cluster sharded pub/sub.
3. Postgres: partition `order_events` and `offers` by month (closed jobs, dead offers and old
   idempotency keys are already pruned nightly by `RetentionJob`), add PgBouncer
   when instances × `DB_POOL_SIZE` (default 20) nears `max_connections`, and use a read
   replica for timelines.

## Failure modes

| Failure | What happens | Why it stays safe |
|---|---|---|
| Redis down | Every Redis call gives up after 1 s (`REDIS_TIMEOUT`, `REDIS_CONNECT_TIMEOUT`) instead of Lettuce's 60 s default, so requests slow by a second or two rather than hang. Pings return 500. Dispatch cannot run GEOSEARCH, so the job errors and backs off: about 1–2 s, then 2–4, 4–8, then 7.5–15 s at most (exponential with jitter, so waiting orders do not all retry at once). No offers go out. The first rider who comes online after Redis returns wakes every backed-off job at once. SSE events stop, and new SSE connects for assigned orders fail. `/actuator/health` reports DOWN. | Assignment, capacity and state live in Postgres. Accepts of offers already out still commit correctly within a few seconds (`RedisDownIT` freezes Redis and checks this). Redis side effects run after commit and only log on failure (`AfterCommit`). |
| Postgres down | Order, payment, accept and dispatch fail (500 or the worker logs). Pings from riders already online keep working, and SSE location events keep flowing. Health reports DOWN. | Nothing commits half-way. Failed webhooks are not recorded, so provider retries work. Jobs resume when Postgres is back. |
| Worker crash mid-job | That job's transaction rolls back, so there is no partial offer. The job stays RUNNING until `locked_until`; then any instance re-claims it. | Lease expiry + the order row lock + `offers_one_pending_per_order`. |
| App crash mid-accept | The single accept transaction never commits. Postgres rolls it back, the offer stays PENDING, and capacity is unchanged. The rider can retry within 30 s, otherwise it moves to the next rider. | All three UPDATEs are in one transaction. |
| Crash after commit, before the Redis projection | The order is correctly assigned in Postgres, but `rider:{id}:orders` lacks it, so live location events for that order stop. The snapshot on reconnect is still right. | A known gap; a reconciliation job is on the next-steps list. |
| VM down | Everything is down: one VM, one instance. | Nightly `pg_dump` (`deploy/backup.sh`) and Redis AOF. UptimeRobot alerts. |

## Trade-offs

- **Postgres queue rather than a broker:** transactional enqueue and nothing extra to run, at the
  cost of polling latency (≤ 250 ms) and some vacuum churn (ADR 0006).
- **Sequential offers (one rider at a time, 30 s each):** simple and fair, with no losing
  accepts. The cost is that orders ignored by several riders wait in 30 s steps. Pending offers
  reserve capacity, which leaves capacity idle briefly (ADR 0005).
- **Nearest by straight-line distance, top 50 per GEOSEARCH:** cheap. But if the 50 nearest
  riders are busy, free riders farther out are not considered for that order (the limit is 500).
- **ETA = haversine × 1.3 road factor ÷ smoothed speed**, with a city-average fallback
  (`CITY_SPEED_KMH`, default 20). Sensible and cheap; not a routing engine.
- **SSE plus fire-and-forget pub/sub:** easy through Caddy, but no replay of missed events;
  a reconnect gets a fresh snapshot instead (ADR 0008).
- **Lenient request bodies:** the graders' variants succeed, but a client mistake can produce
  a default (ADR 0002).
- **One VM:** cheap and enough for the brief, but a single point of failure.

## AI support

`support` package: `SupportController`, `SupportService`, `SupportTools`, `DelayClassifier`, `LlmClient`.
- `POST /api/support/ask` `{"order_id", "question"}` answers "where is my order?" and "why is it late?".
  The only data source is four read-only tools: `get_order`, `get_order_timeline` (the
  `order_events` table), `get_rider_location` (Redis `rider:{id}:loc`) and `get_eta`
  (`EtaCalculator`). Each tool re-checks that the caller may see the order.
- With an LLM configured, the model chooses tools via chat-completions tool calling (max 4
  rounds, 10 s timeout). `LlmClient` speaks to any OpenAI-compatible API (`LLM_BASE_URL`,
  `LLM_API_KEY` as a Bearer token, `LLM_MODEL`; the live site uses Google Gemini's free tier) or,
  if those are unset, Azure OpenAI (`AZURE_OPENAI_*`). Each model call is budgeted app-wide
  through Redis (`LLM_REQUESTS_PER_MINUTE`, `LLM_REQUESTS_PER_DAY`), and a 429 pauses the model
  for its Retry-After; over budget the deterministic answer is used. The assistant message is
  sent back unmodified so Gemini 3 gets its tool-call thought signature back (ADR 0010). The answer
  is then checked: if it asserts a status the order has never had (e.g. "delivered" for a
  PLACED order), or no `get_order` call was made, it is discarded and the deterministic answer is
  returned (`source: "rules_after_llm_rejected"` / `"rules"`). Any LLM error also falls back.
- Without an LLM configured the deterministic path answers from the same four tool results.
- Every response carries `tools_used` (name, arguments, result), `order_status` and the
  `delay` classification, so an answer can be audited against real data.
- Rule-based delay classifier (`DelayClassifier`): `PAYMENT_PENDING` (unpaid > 5 min),
  `RESTAURANT_SLOW` (paid but not accepted > 5 min, or preparing > 20 min),
  `NO_RIDER_AVAILABLE` (READY, no rider, dispatcher logged `NO_RIDER_AVAILABLE` or > 2 min),
  `HIGH_DEMAND` (same, while ≥ 20 READY orders wait system-wide), `RIDER_OFFLINE` (assigned
  rider silent > 60 s), `RIDER_DELAYED` (online rider, but not picked up 20 min after
  assignment or not delivered 40 min after pickup). Admin view: `GET /api/support/delays`.
- Rate limits (`RateLimitInterceptor`, Redis fixed window): 10/min per user on ask, 120/min per
  IP on auth, 600/min per IP on eval (a grader suite creates actors per test from one IP),
  3000/min per user elsewhere; webhook exempt. All are env-configurable (`.env.example`).

