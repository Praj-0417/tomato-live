# ADR 0005: Pending offers reserve capacity; one live offer per order

Status: accepted

## Context
A rider has a capacity (default 2) and may have several offers outstanding at once. If the
selector looked only at `active_orders`, a rider carrying 1 order could hold 4 live offers.
Accepting the second would succeed, and the other three would fail with `RIDER_AT_CAPACITY`
after those orders had each waited up to 30 s for nothing.

## Decision
- **When choosing riders, pending offers count against capacity.** `RiderRepository.Load.hasFreeSlot()`
  is `active_orders + pending_unexpired_offers < capacity`. `NearestRiderStrategy` filters on it
  from a batch snapshot (`loads`). `DispatchService` then re-checks it after locking the rider
  row (`tryLockAndLoad`: `FOR UPDATE SKIP LOCKED`, then a fresh count).
- **The accept guard checks `active_orders` only**: `UPDATE riders SET active_orders = active_orders + 1
  WHERE id = ? AND active_orders < capacity`. The rider's own pending offer would otherwise
  count against itself. The CHECK constraint `riders_capacity_not_exceeded` backs it up.
- **One pending offer per order at a time:** the unique partial index `offers_one_pending_per_order`,
  plus the worker waiting while a live offer exists (`livePendingExpiry` → `WAITING_ON_OFFER`).
- **Tried riders are skipped.** `ridersTried` covers any earlier offer for the order:
  expired, rejected or cancelled. They are offered again, nearest first, only when no untried
  rider with a free slot is left within the largest radius (8 km).
- A rider can decline with `POST /api/riders/{id}/offers/{offerId}/reject`, which wakes the
  job at once. An accept that fails with `RIDER_AT_CAPACITY` rejects the offer the same way.

## Consequences
- Capacity safety doesn't depend on any of this. It rests on the accept guard and the CHECK
  constraint, and `AcceptRaceIT.riderWithCapacityTwoNeverCarriesMoreThanTwo` inserts 5 offers
  directly to prove it.
- A rider with live offers looks "full" to dispatch, so some capacity sits idle for up to
  30 s. We prefer that to wasted offers.
- Offers go out one at a time, so an order whose riders all ignore it waits 30 s per rider.
  Broadcasting to several riders would be faster but means more losing accepts.
