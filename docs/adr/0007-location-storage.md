# ADR 0007: Rider locations live in Redis (GEO + last-seen ZSET + hash)

Status: accepted

## Context
Riders ping every 5 s. With 5,000 riders online that is 1,000 writes/s, and nearly all of them
only overwrite the previous position. Dispatch needs "nearest online riders around this point".
The brief also wants riders silent for 60 s marked offline.

## Decision
Redis keys (`location/RiderPresence`):
- `riders:geo`: GEO set of online riders. `GEOSEARCH FROMLONLAT BYRADIUS ASC COUNT 50 WITHDIST`
  serves dispatch, with radii widening 1 → 2 → 4 → 8 km.
- `riders:last_seen`: ZSET scored by the last ping time in epoch ms.
- `rider:{id}:loc`: hash of lat, lng, ts and the smoothed speed, with a 1-day TTL. Feeds ETA and support.

Per ping (`LocationService.ping`): read the previous location, the last-seen time and the
carried orders. Then one **pipelined** GEOADD + ZADD + HSET + EXPIRE. For each order the rider
carries, PUBLISH a location event with an ETA (ADR 0008). **No Postgres write per ping.**

Presence:
- `OfflineSweeper`, every 5 s: `ZRANGEBYSCORE riders:last_seen -inf (now-60s)` in batches of
  500. It removes those riders from the GEO set and the ZSET, then runs one batched
  `UPDATE riders SET status = 'OFFLINE'`. It is idempotent, so every instance can run it.
- Dispatch also re-checks last-seen for each candidate (`isOnline`), so a rider silent for 61 s
  is never offered work in the gap between two sweeps.
- The Postgres `riders.status = 'ONLINE'` flag is written **only on transitions**: when a ping
  arrives after silence, guarded by `WHERE status <> 'ONLINE'`. It is for ops and support;
  dispatch reads Redis.

Speed: the client's `speed_mps`, else distance/time since the last ping; EMA α = 0.3, capped at 40 m/s.

## Consequences
- Write cost per ping is a few Redis round trips and no WAL, no vacuum, no index churn in
  Postgres. We rejected PostGIS for the same reason: one UPDATE per ping.
- Redis becomes a hard dependency for dispatch and tracking. Compose runs it with AOF
  (`appendonly yes`) and `noeviction`. A Redis outage stops dispatch but can never cause an
  unsafe assignment, because assignment is decided in Postgres.
- `COUNT 50` means that if the 50 nearest riders are all busy, free riders farther out are
  not seen for that order. Fine at the brief's scale; see "What's next" in WALKTHROUGH.

## Addendum: what counts as "silent"

A rider app that polls `GET /api/riders/{id}/offers` or accepts an offer is clearly alive, so
those calls refresh last-seen at the rider's last known position (`LocationService.heartbeat`).
Only riders that have sent at least one position can become visible this way. "Silent for 60 s"
therefore means no request at all from the rider's app for 60 s.
