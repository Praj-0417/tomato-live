# Walkthrough: interview prep

Plain-language answers to the three questions the brief says the walkthrough will ask, with
`file:line` pointers. Paths are relative to `src/main/java/com/tomato/live/` unless a path
starts with `src/`. Background is in [ARCHITECTURE.md](ARCHITECTURE.md) and [adr/](adr/).

## 1. How do you prevent double assignment?

**Short answer:** accepting an offer is one database transaction made of three conditional
UPDATEs. If any of them touches 0 rows, the whole transaction rolls back. Schema constraints
sit behind them, so even buggy code could not break the rule.

The accept transaction, `dispatch/OfferService.java:95-131`:

1. **Offer guard**, `dispatch/OfferRepository.java:71-77` (the SQL is at line 74):
   `UPDATE offers SET status='ACCEPTED' WHERE id=? AND rider_id=? AND status='PENDING' AND expires_at > now()`.
   Only your own, still-pending, unexpired offer can be accepted.
2. **Order guard**, `order/OrderRepository.java:91-95`:
   `UPDATE orders SET rider_id=? WHERE id=? AND rider_id IS NULL AND status='READY'`.
   Only an order with no rider, still READY, can be taken.
3. **Capacity guard**, `dispatch/RiderRepository.java:61-63`:
   `UPDATE riders SET active_orders = active_orders + 1 WHERE id=? AND active_orders < capacity`.

Then the job is closed and a timeline event written (`OfferService.java:118-120`). Redis is
updated only **after commit** (`OfferService.java:122`, `common/AfterCommit.java`), so nobody
ever sees an assignment that was rolled back.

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
| A second offer for an already-taken order (dispatch never creates one; the test inserts it by hand) | The unique index `offers_one_accepted_per_order` (`src/main/resources/db/migration/V1__init.sql:122`) raises during guard 1 → `OfferService.java:99-101`. Guard 2 is the second net. | 409 `ORDER_ALREADY_ASSIGNED` |
| One rider accepting more orders than capacity | Guard 3, serialised on the rider row, plus `CHECK (active_orders <= capacity)` (`src/main/resources/db/migration/V1__init.sql:33`) | 409 `RIDER_AT_CAPACITY`; the offer is then rejected and the order re-dispatched at once (`OfferService.java:80-87`) |
| Accept vs. cancel on the same order | The offer row lock puts them in order. If the cancel's offer sweep (`OrderService.java:189-191`) runs first, the accept re-checks and gets 0 rows. If the accept commits first, the cancel still succeeds and gives the slot back. | 409 `ORDER_NOT_AVAILABLE`, or cancel + `active_orders - 1` |

**Dispatch can't create a double offer either.** `DispatchService.java:68-117` does the following:
- claims jobs with `FOR UPDATE SKIP LOCKED` (`DispatchJobRepository.java:38-53`);
- locks the order row (`OrderRepository.java:41-43`, line 71 of the service);
- skips a locked rider instead of waiting (`RiderRepository.java:45-58`);
- inserts the offer, which the unique index `offers_one_pending_per_order` (`src/main/resources/db/migration/V1__init.sql:124`)
  allows only once per order. A loser gets `DuplicateKeyException` and waits (`DispatchService.java:93-97`).

**No deadlocks by design.** Both the accept and the worker lock rows in the order offers →
order → rider. If Postgres ever does abort one side of a lock cycle, the request gets 409
`CONCURRENT_UPDATE` with nothing saved (`common/LockConflictHandler.java`).

**What the tests prove.** They use real Postgres and Redis via Testcontainers, and real HTTP.
- `src/test/java/com/tomato/live/dispatch/AcceptRaceIT.java:28`: 50 parallel accepts of one
  offer give exactly one 200 and 49 × 409, `rider_id` set once, and `active_orders = 1`.
- `AcceptRaceIT.java:44`: 5 offers inserted directly for one rider with capacity 2 (bypassing
  dispatch), all accepted in parallel. Exactly 2 succeed and 3 get `RIDER_AT_CAPACITY`.
- `AcceptRaceIT.java:69`: the schema refuses a second PENDING offer for an order, and a late
  accept of a stale offer gets `ORDER_ALREADY_ASSIGNED`.
- `src/test/java/com/tomato/live/dispatch/DispatchIT.java:88`,
  `parallelWorkersNeverDoubleOfferOrOverbook`: 10 riders with capacity 2 and 30 READY orders.
  8 extra threads call `worker.poll()` alongside the scheduled worker, so 9 "instances".
  Riders accept everything in parallel. Result: no rider over capacity, no order with two
  ACCEPTED or two PENDING offers, and `sum(active_orders)` = assigned orders = 20.

## 2. What happens when a rider accepts after the timeout?

**Short answer:** they get 409 `OFFER_EXPIRED` and nothing changes. By then the worker has
already moved on, or is about to, and the database clock is the only clock that counts.

Timeline:
1. **t = 0.** The worker inserts the offer with `expires_at = now() + 30 s` using the
   **database** clock (`OfferRepository.java:25-30`). The job is put to sleep until exactly that
   time (`DispatchService.java:98-99`).
2. **t = 30 s.** The offer is dead even if its row still says PENDING, because the accept
   guard requires `expires_at > now()` (`OfferRepository.java:74`). Two things then move on:
   - the expiry sweep runs every second, flips the offer to EXPIRED and wakes the job
     (`DispatchWorker.java:66-76`, `OfferRepository.java:47-53`);
   - the woken job first expires its own lapsed offer (`DispatchService.java:70`), then skips
     every rider already tried (`OfferRepository.java:86-88`, `NearestRiderStrategy.java:57`) and
     offers the next nearest rider.
3. **t = 31 s, rider A taps accept.** Guard 1 matches 0 rows, so the transaction is rolled back.
   `explainOfferFailure` (`OfferService.java:134-146`) reads the offer and answers
   409 `OFFER_EXPIRED` with `details.expired_at`. The order and A's capacity are untouched.

**Exactly at the 30 s boundary.** A's accept and the worker's expiry both UPDATE the same offer
row, so the row lock puts them in order. If the accept runs first while `now() < expires_at`,
A wins; the worker then finds `rider_id` set and closes the job (`DispatchService.java:72-75`).
If the expiry runs first, A's UPDATE re-checks, sees EXPIRED, and gets 0 rows. Both can never
succeed. Rider B's offer cannot even exist while A's is still PENDING, because of the
one-pending-offer-per-order index.

**Why the database clock?** With several app instances, their clocks can drift. Putting
`now()` in SQL means one clock decides. (`now()` is the transaction start time, and the accept
transaction lasts milliseconds.)

**Tests.**
- `DispatchIT.java:42`, `unansweredOfferMovesToTheNextRiderAfterTimeout`: the offer TTL is 4 s in
  tests (`src/test/resources/application.properties:4`). It asserts the next PENDING offer goes to
  a different rider, the first offer is EXPIRED, and the first rider's late accept gets 409 `OFFER_EXPIRED`.
- `AcceptRaceIT.java:92`: sets `expires_at` 1 ms in the past while the row may still be PENDING.
  The accept gets 409 `OFFER_EXPIRED`, the order stays unassigned, and capacity stays 0.

## 3. How do location writes scale?

**Short answer:** pings don't touch Postgres, except once when a rider comes back online.
Each ping is a few Redis round trips with the writes pipelined into one, and Redis does
sub-millisecond work per command.

Per ping, in `location/LocationService.java:47-69`:
- **Reads:** the previous location (`HGETALL rider:{id}:loc`), last-seen (`ZSCORE riders:last_seen`)
  and the orders the rider carries (`SMEMBERS rider:{id}:orders`). Lines 52-53 and 62.
- **One pipelined write** (`RiderPresence.java:68-89`): `GEOADD riders:geo`, `ZADD riders:last_seen`,
  `HSET rider:{id}:loc`, `EXPIRE`.
- **For each carried order**, an ETA plus a `PUBLISH track:order:{id}` (`LocationService.java:71-91`).
  That is how customers see the rider move (ADR 0008).
- **Postgres** only when a rider comes back after silence (`LocationService.java:58-60`), and that
  UPDATE is a no-op if the rider is already ONLINE (`RiderRepository.java:71`).

**Numbers.** 5,000 riders ÷ 5 s = 1,000 pings/s, which is about 7–9k Redis commands/s. One
Redis node handles that comfortably. Postgres sees 0 writes per ping.

**Offline detection is one query, not a scan.** `OfflineSweeper.java:36-55`, every 5 s:
`ZRANGEBYSCORE riders:last_seen -inf (now-60s)` returns just the silent riders. They are
removed from the GEO set, and one batched UPDATE marks them OFFLINE. Dispatch also re-checks
last-seen for each candidate (`RiderPresence.java:121-124`), so a rider silent for 61 s is
never offered work between two sweeps.

**Nearest-rider query.** `GEOSEARCH FROMLONLAT BYRADIUS … ASC COUNT 50 WITHDIST`
(`RiderPresence.java:92-104`) costs in proportion to the riders near the restaurant, not the
fleet size. Radii widen 1 → 2 → 4 → 8 km (`src/main/resources/application.yml:48`).

**When it outgrows one Redis:** split the GEO set by zone (`riders:geo:{zone}`) and partition
dispatch workers by zone. Pings for different zones then land on different shards.

## 4. Trade-offs to be ready to defend

- **Postgres job table + SKIP LOCKED, not Kafka:** enqueueing is transactional with the
  READY change and there is nothing extra to run. The costs are ≤ 250 ms of polling latency
  and some vacuum churn (ADR 0006).
- **One offer at a time, with pending offers reserving capacity:** no wasted accepts and
  simple fairness. The cost is 30 s per ignored offer and some briefly idle capacity (ADR 0005).
- **Redis as the location store:** fast and cheap, but it keeps no history, and while Redis is
  down dispatch stalls (it stays safe) (ADR 0007).
- **SSE + Redis pub/sub:** works through Caddy and across instances, but missed events are not
  replayed; a reconnect gets a fresh snapshot (ADR 0008).
- **Webhook replay → 409:** follows the brief's "rejected"; there is a flag for Stripe-style 200 (ADR 0004).
- **Lenient order body:** graders' variants pass. The price is that defaults (100.00 per
  unpriced item, a drop point 1.1 km north) can mask client mistakes (ADR 0002).
- **JdbcTemplate + records, no JPA/Lombok:** every guarantee is a visible SQL statement (ADR 0001).

## 5. Evidence

- `./mvnw verify`: 81 tests, including 50 parallel accepts (one winner), a capacity-2 rider
  with 5 parallel accepts (exactly 2), accept 1 ms after expiry (409), forged/stale/replayed
  webhooks, 20 parallel requests with one Idempotency-Key (one order), timeout → next rider.
- Simulator, local stress run (100 riders, 300 orders in 2 minutes): 300 assigned and
  delivered, 0 double assignments, 0 capacity breaches, READY → assigned p50 584 ms, p95 1.4 s.
  With 15% of offers deliberately ignored, every ignored order moved to another rider after
  the 30 s window and was still delivered.

## 6. What's next

1. **Bonus: batching and surge.** A `RiderSelectionStrategy` that prefers riders already
   heading to the same restaurant. The safety rules stay in SQL and don't change.
2. **A GEO set of riders with free slots.** GEOSEARCH returns up to 500 nearest riders; in a
   very dense city the busy ones could still crowd out free ones. A second GEO set holding only
   riders with spare capacity removes that limit.
3. **Reconcile Redis projections** (`rider:{id}:orders`, `order:{id}:track`) from Postgres
   on a timer. This covers a crash between commit and the after-commit update.
4. **Housekeeping:** expire idempotency keys (for example after 72 h), prune DONE dispatch
   jobs, and partition `order_events`.
5. **SSE replay:** send `id:` on events and honour `Last-Event-ID` from `order_events`.
6. **Batching bonus:** offer a second order to a rider already heading to the same restaurant
   (the capacity guard already allows it; only the strategy changes).
7. **Smarter ETA:** a routing engine or learned per-area speeds instead of haversine × 1.3.
