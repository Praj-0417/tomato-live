# Walkthrough: interview prep

Plain-language answers to the three questions the brief says the walkthrough will ask, with
pointers to classes and methods (`Class.method`), which stay valid when lines move. Classes
live under `src/main/java/com/tomato/live/<module>/`. Background is in
[ARCHITECTURE.md](../ARCHITECTURE.md) and [adr/](adr/).

## 1. How do you prevent double assignment?

**Short answer:** accepting an offer is one database transaction made of three conditional
UPDATEs. If any of them touches 0 rows, the whole transaction rolls back. Schema constraints
sit behind them, so even buggy code could not break the rule.

The accept transaction, `dispatch/OfferService.acceptInTx`:

1. **Offer guard**, `OfferRepository.acceptIfLive`:
   `UPDATE offers SET status='ACCEPTED' WHERE id=? AND rider_id=? AND status='PENDING' AND expires_at > now()`.
   Only your own, still-pending, unexpired offer can be accepted.
2. **Order guard**, `order/OrderRepository.assignRider`:
   `UPDATE orders SET rider_id=? WHERE id=? AND rider_id IS NULL AND status='READY'`.
   Only an order with no rider, still READY, can be taken.
3. **Capacity guard**, `rider/RiderRepository.takeSlot`:
   `UPDATE riders SET active_orders = active_orders + 1 WHERE id=? AND active_orders < capacity`.

Then the dispatch job is closed and a timeline event written. Redis is updated only **after
commit** (`common/AfterCommit`), so nobody ever sees an assignment that was rolled back. If
that Redis write is lost, the rider's next ping rebuilds it from Postgres
(`location/LocationService.rebuildProjection`).

**Why there is no "check, then write" gap (READ COMMITTED, simply).** Postgres's default
isolation is READ COMMITTED. When two transactions UPDATE the same row, the second waits until
the first commits. Postgres then does not blindly apply the second UPDATE. It re-reads the
newest version of the row and checks the WHERE clause again. If the row no longer matches
(status is no longer PENDING, or rider_id is no longer NULL, or active_orders has reached
capacity), the UPDATE changes 0 rows. The check and the write are the same statement, so no
other request can sneak in between them.

**Which guard stops which race:**

| Race | What stops it | Answer |
|---|---|---|
| 50 taps on the same offer | Guard 1: the losers re-check `status='PENDING'` and match 0 rows | 1 × 200, 49 × 409 `OFFER_ALREADY_ACCEPTED` |
| A second offer for an already-taken order (dispatch never creates one; the test inserts it by hand) | The unique index `offers_one_accepted_per_order` (V1 migration) raises during guard 1, mapped to 409. Guard 2 is the second net. | 409 `ORDER_ALREADY_ASSIGNED` |
| One rider accepting more orders than capacity | Guard 3, serialised on the rider row, plus `CHECK (active_orders <= capacity)` | 409 `RIDER_AT_CAPACITY`; the offer is then rejected and the order re-dispatched at once |
| Accept vs. cancel on the same order | The order module publishes `OrderEvents.Cancelling` before its compare-and-set, and dispatch (`OrderLifecycleListener`) cancels pending offers first, so both sides lock offers → order → rider. If the cancel goes first, the accept's guard 1 or 2 matches 0 rows. If the accept commits first, the cancel still succeeds and gives the slot back. | 409 `ORDER_NOT_AVAILABLE`, or cancel + `active_orders − 1` |

**Dispatch can't create a double offer either.** `DispatchService.processInTx`:
- claims jobs with `FOR UPDATE SKIP LOCKED` and a lease (`DispatchJobRepository.claimDue`);
- locks the order row (`OrderRepository.findForUpdate`) and re-checks the job is still open;
- skips a locked rider instead of waiting (`RiderRepository.tryLockAndLoad`);
- inserts the offer, which the unique index `offers_one_pending_per_order` allows only once per
  order. A loser gets `DuplicateKeyException` and waits for the live offer.

**No deadlocks by design.** The accept, the worker and a cancel all lock rows in the order
offers → order → rider. If Postgres ever does abort one side of a lock cycle, the request gets
409 `CONCURRENT_UPDATE` with nothing saved (`common/LockConflictHandler`).

**What the tests prove.** They use real Postgres and Redis via Testcontainers, and real HTTP.
- `AcceptRaceIT.fiftyParallelAcceptsOfOneOfferProduceExactlyOneWinner`: one 200, 49 × 409,
  `rider_id` set once, `active_orders = 1`.
- `AcceptRaceIT`: 5 offers for one rider with capacity 2, accepted in parallel: exactly 2 win;
  the schema refuses a second PENDING offer; the order guard alone stops a late accept.
- `DispatchIT.parallelWorkersNeverDoubleOfferOrOverbook`: 10 riders with capacity 2 and 30 READY
  orders; 8 extra threads call `worker.poll()` alongside the scheduled worker (9 "instances").
  No rider over capacity, no order with two ACCEPTED or two PENDING offers.
- `OfferLifecycleIT.cancelRacingAcceptNeverLeaksCapacity`: cancel and accept fired together
  10 times; the capacity counter always equals the orders the rider really carries.
- CI's simulator job runs 30 riders / 90 orders on every push and checks the same invariants in SQL.

## 2. What happens when a rider accepts after the timeout?

**Short answer:** they get 409 `OFFER_EXPIRED` and nothing changes. By then the worker has
already moved on, or is about to, and the database clock is the only clock that counts.

Timeline:
1. **t = 0.** The worker inserts the offer with `expires_at = now() + 30 s` using the
   **database** clock (`OfferRepository.insert`). The job sleeps until exactly that time.
2. **t = 30 s.** The offer is dead even if its row still says PENDING, because guard 1
   requires `expires_at > now()`. Two things then move on:
   - the expiry sweep (`DispatchWorker.expireOffers`, every second) flips it to EXPIRED and
     wakes the job;
   - the woken job expires its own lapsed offer first (`OfferRepository.expireDueForOrder`),
     skips every rider already tried (`OfferRepository.ridersTried`) and offers the next one.
3. **t = 31 s, rider A taps accept.** Guard 1 matches 0 rows, so the transaction is rolled back.
   `OfferService.explainOfferFailure` reads the offer and answers 409 `OFFER_EXPIRED` with
   `details.expired_at`. The order and A's capacity are untouched.

**Exactly at the 30 s boundary.** A's accept and the worker's expiry both UPDATE the same offer
row, so the row lock puts them in order. If the accept runs first while `now() < expires_at`,
A wins and the worker then finds `rider_id` set and closes the job. If the expiry runs first,
A's UPDATE re-checks, sees EXPIRED, and gets 0 rows. Both can never succeed. Rider B's offer
cannot even exist while A's is still PENDING, because of the one-pending-offer-per-order index.

A rider can also **reject** (`POST .../offers/{id}/reject`): the job wakes at once and the
next rider is asked without waiting 30 s (`OfferLifecycleIT.rejectMovesTheOrderToTheNextRiderRightAway`).

**Why the database clock?** With several app instances, clocks can drift. Putting `now()` in
SQL means one clock decides.

**Tests.** `DispatchIT.unansweredOfferMovesToTheNextRiderAfterTimeout` (TTL is 4 s in tests):
the next PENDING offer goes to a different rider, the first is EXPIRED, and the late accept
gets 409 `OFFER_EXPIRED`. `AcceptRaceIT` also accepts 1 ms after expiry: 409, nothing assigned.

## 3. How do location writes scale?

**Short answer:** pings don't touch Postgres, except once when a rider comes back online.
Each ping is a few Redis round trips with the writes pipelined into one.

Per ping, in `location/LocationService.ping`:
- **Reads:** the previous location (`HGETALL rider:{id}:loc`), last-seen (`ZSCORE riders:last_seen`)
  and the orders the rider carries (`SMEMBERS rider:{id}:orders`).
- **One pipelined write** (`rider/RiderPresence.record`): `GEOADD riders:geo`,
  `ZADD riders:last_seen`, `HSET rider:{id}:loc`, `EXPIRE`.
- **For each carried order**, an ETA plus a `PUBLISH track:order:{id}`. The SSE gateway puts
  each message on the outbox of every client watching that order; each client's own virtual
  thread writes its outbox in order, so a slow phone only delays itself (ADR 0008).
- **Postgres** only when a rider comes back after silence (`RiderRepository.markOnline`).

**Numbers.** 5,000 riders ÷ 5 s = 1,000 pings/s, about 7–9k Redis commands/s. One Redis node
handles that comfortably. Postgres sees 0 writes per ping.

**Offline detection is one script, not a scan.** `location/OfflineSweeper.sweep`, every 5 s,
runs one Lua script (`RiderPresence.removeSilent`): `ZRANGEBYSCORE riders:last_seen -inf now-60s`
plus `ZREM` from the ZSET and the GEO set, atomically, so a rider who pings mid-sweep is never
wiped. One batched UPDATE then marks them OFFLINE. Only a **location ping** counts as a sign of
life; polling offers does not (ADR 0007). Dispatch also re-checks last-seen for all candidates
in one `ZMSCORE` (`RiderPresence.onlineAmong`), so a rider silent for 61 s is never offered work
between two sweeps. Tested in `OfflineIT`.

**Nearest-rider query.** `GEOSEARCH FROMLONLAT BYRADIUS … ASC COUNT 500 WITHDIST`
(`RiderPresence.nearest`) costs in proportion to the riders near the restaurant, not the fleet.
Radii widen 1 → 2 → 4 → 8 km.

**When it outgrows one Redis:** split the GEO set by zone (`riders:geo:{zone}`) and partition
dispatch workers by zone.

## 4. Bonus: batching and surge (ADR 0009)

`dispatch/SurgeAwareStrategy` reorders the nearest riders by **extra metres driven** to serve
the new order: an idle rider costs rider → restaurant → drop; a rider already heading to a
nearby restaurant with one order costs only the detour of doing both (BATCH). `SurgeMonitor`
compares waiting READY orders with free riders within 3 km. At NORMAL there is no batching:
the nearest available rider wins, as the brief says (the owner's call, ADR 0009). Batching only
runs under BUSY/SURGE, where it is allowed further apart and idle riders get a cost penalty, so a scarce idle rider is kept for
orders nobody else can take. The worker's locks and SQL guards are unchanged, so batching can
never overbook a rider. Evidence: `BatchingAndSurgeIT`, offers stored with `kind`/`surge`,
`GET /api/ops/surge`.

## 5. Trade-offs to be ready to defend

- **Postgres job table + SKIP LOCKED, not Kafka:** enqueueing is transactional with the
  READY change and there is nothing extra to run. Costs: ≤ 250 ms polling latency (ADR 0006).
- **One offer at a time, pending offers reserve capacity:** no wasted accepts, simple
  fairness; 30 s lost per ignored offer (ADR 0005).
- **Redis as the location store:** fast and cheap, no history; while Redis is down dispatch
  stalls but stays safe (ADR 0007).
- **SSE + Redis pub/sub:** works through Caddy; missed events are not replayed, a reconnect
  gets a fresh snapshot; streams end on delivery, timeout and shutdown (ADR 0008).
- **Modules talk through events:** order publishes `OrderEvents`, dispatch and tracking listen;
  ArchUnit fails the build on any package cycle (ADR 0001).
- **Webhook replay → 409:** follows the brief's "rejected"; a flag gives Stripe-style 200 (ADR 0004).
- **Prices from the client, with a floor:** there is no menu service, so priced items set a
  minimum total and a lower one is 422 (ADR 0002).
- **JdbcTemplate + records, no JPA/Lombok:** every guarantee is a visible SQL statement (ADR 0001).

## 6. Evidence

- `./mvnw verify`: 222 tests (146 unit, 76 integration), 90% instruction coverage (JaCoCo).
- Simulator, local stress run (100 riders, 300 orders in 2 minutes, 5% of offers ignored on
  purpose): 300/300 assigned and delivered, 0 double assignments, 0 capacity breaches, READY →
  assigned p50 ≈ 0.5 s; ignored offers moved on after the 30 s window. Batching and surge on.

## 7. What's next

1. **A GEO set of riders with free slots,** so busy riders can never crowd free ones out of a
   GEOSEARCH in a very dense city.
2. **SSE replay:** send `id:` on events and honour `Last-Event-ID` from `order_events`.
3. **Road routing** for ETA and batching costs instead of haversine × 1.3.
4. **A menu service** so the server prices items itself.
5. **Zone sharding** of the GEO set and the dispatch workers, and per-order pub/sub channels.
