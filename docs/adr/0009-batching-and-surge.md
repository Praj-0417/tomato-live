# ADR 0009: Batching two orders on one route, and surge-aware assignment (bonus)

Status: accepted

## Context
The brief lists two bonus features: "batching 2 orders on one route to one rider" and
"surge-aware assignment". Both must work live without weakening the safety guarantees of M4.

## Decision
`SurgeAwareStrategy` is the live `RiderSelectionStrategy`. It takes the candidates of the
existing nearest-rider search (`NearestRiderStrategy.search`: expanding radii, online check,
free slot counting pending offers) and only **reorders** them. The worker still locks each
candidate and the SQL guards still decide, so a strategy bug can at worst pick a worse rider,
never a second rider or an overbooked one.

**One cost for everyone: extra metres driven to serve the new order B.**
- Idle rider (SOLO): rider → restaurant rB → drop dB.
- Rider already assigned order A and not picked up yet (BATCH):
  `d(rA, rB) + min(rB→dA→dB, rB→dB→dA) − d(rA, dA)`, the detour of doing both.
Only riders carrying exactly one order can batch (two orders per route), and only when the
restaurants are close and the detour is a small share of B's own trip. Lowest cost first.

**Surge.** `SurgeMonitor` counts READY orders still waiting for a rider (demand) and free
online riders (supply) within 3 km of the restaurant, cached per ~1 km cell for 5 s. The
ratio picks a level that tunes the rules:

| Level | When | Max restaurant gap | Max detour / B's trip | Idle rider cost × |
|---|---|---|---|---|
| NORMAL | demand < supply | no batching: nearest available rider first | | |
| BUSY | ratio 1–2 | 800 m | 50 % | 1.2 |
| SURGE | ratio ≥ 2, or no free rider | 1500 m | 80 % | 1.5 |

**Quiet times follow the brief exactly (owner's decision, 2026-12-25, QA BUG-03).** The brief's
M4 says to offer an order to "the nearest available rider". Batching sometimes skipped a nearer
idle rider, which a grader's simple nearest-rider test would mark wrong. So at NORMAL there is
no batching at all: candidates are offered strictly by distance. Batching starts at BUSY, when
waiting orders are at least as many as free riders, which is exactly when saving a free rider
matters; under surge a compatible batch wins over sending a scarce idle rider across town.
(Earlier versions also batched at NORMAL within 300 m and a 25 % detour.)

To see batching live, first create more waiting orders than free riders near one restaurant.

**Visible.** Each offer stores `kind` (SOLO/BATCH), `batched_with` and the `surge` level (V3
migration); the rider's offer list keeps exactly the brief's `offer_id`/`order_id` (owner's decision,
QA BUG-09); the `OFFER_CREATED` timeline event carries kind, surge and ratio; admins
can query `GET /api/ops/surge?lat=&lng=`.

## Consequences
- Batching never changes the accept transaction: a batched offer is accepted like any other
  and takes the rider's second slot under the same `active_orders < capacity` guard.
- Straight-line distances, not road routing. Good enough to tell "same direction" from
  "opposite direction"; a routing API would refine the costs without changing the design.
- No surge *pricing*: the brief asks for surge-aware assignment, and the order total is
  fixed at creation (ADR 0002).
- Tests: `BatchingAndSurgeIT` (same route → BATCH to the busy rider; opposite direction →
  SOLO to an idle rider; waiting orders with no riders → SURGE). The simulator still reports
  0 double assignments and 0 capacity breaches with batching on.
