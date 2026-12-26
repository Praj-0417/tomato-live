# ADR 0006: Dispatch queue in Postgres (job table + SKIP LOCKED)

Status: accepted

## Context
Dispatch must be async, driven by a queue and never run in the HTTP request, and it must stay safe with
parallel workers. Load is about 0.6 orders/s on average. The VM has 4 GB and already runs Postgres and Redis.

## Decision
- Table `dispatch_jobs` (`PENDING | RUNNING | DONE | CANCELLED`, `run_at`, `locked_until`,
  `attempts`, `last_error`). The READY transition inserts the job **in the same transaction**
  as the status change, so a job exists if and only if the order became READY. This is an outbox
  for free. The partial unique index `dispatch_jobs_one_open_per_order` allows one open job per order.
- `DispatchWorker.poll` runs every 250 ms. One `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED)`
  claims up to 20 due jobs: PENDING with `run_at <= now()`, or RUNNING with an expired lease.
  It sets `RUNNING` and a 15 s lease (`locked_until`).
- Each job is processed in its own transaction and is rescheduled, not deleted. After an offer
  goes out, the job sleeps until the offer's `expires_at`. With no rider, or on an error
  (recorded in `last_error` as `error: ...`), it backs off exponentially with equal jitter:
  1–2 s, 2–4, 4–8, then 7.5–15 s at most (`DispatchProperties.backoffSeconds`). Jitter keeps
  many orders that failed together (Redis down) from retrying in the same instant. A rider
  coming online wakes both kinds of backed-off job at once, so the backoff never delays a real
  match after Redis returns. Accept closes the job as DONE;
  cancel closes it as CANCELLED.
- **Safe with N instances.** SKIP LOCKED stops two pollers claiming the same job. If a lease
  expires while a slow worker is still busy, the order row lock (`FOR UPDATE`) serialises the two,
  and `offers_one_pending_per_order` rejects a second live offer. The loser gets
  `DuplicateKeyException` and waits.
- **Offer expiry:** `DispatchWorker.expireOffers` runs every second. It flips lapsed PENDING offers to
  EXPIRED and wakes their jobs. That sweep is cleanup and lowers latency; it is not the guard.
  The guard is `expires_at > now()` inside the accept UPDATE, evaluated on the database clock.

## Consequences
- No Kafka or Redis Streams to run, and enqueueing is transactional with the state change.
- Polling adds up to 250 ms of latency plus a small constant query load. UPDATE churn leaves
  dead tuples for autovacuum.
- Jobs retry until the order is assigned or cancelled; there is no dead-letter state. A
  `NO_RIDER_AVAILABLE` timeline event is written on attempt 1 and every 10th attempt.
