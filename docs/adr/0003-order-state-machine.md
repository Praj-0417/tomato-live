# ADR 0003: Order state machine and cancellation rules

Status: accepted

## Context
The brief allows only PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED, "with cancellation
rules" it leaves undefined, and accepting an order only after payment succeeds.

## Decision
The table lives in `order/OrderTransitions.java`. Any move not listed is illegal for everyone:

| From → To | Roles |
|---|---|
| PLACED → ACCEPTED | RESTAURANT (owner), ADMIN; requires `payment_status = PAID` |
| ACCEPTED → READY | RESTAURANT (owner), ADMIN; enqueues the dispatch job in the same transaction |
| READY → PICKED_UP | RIDER (the assigned one), ADMIN; requires an assigned rider |
| PICKED_UP → DELIVERED | RIDER (the assigned one), ADMIN; releases one unit of rider capacity |
| PLACED → CANCELLED | CUSTOMER (owner), RESTAURANT (owner), ADMIN |
| ACCEPTED → CANCELLED | RESTAURANT (owner), ADMIN |
| READY → CANCELLED | RESTAURANT (owner), ADMIN |

Cancellation: a customer may cancel only while PLACED, a restaurant until READY (inclusive),
and an admin any non-terminal order not yet picked up. **No one can cancel after PICKED_UP**:
the food is with the rider. Cancelling a READY order cancels any pending offer, closes the
dispatch job and, if a rider had accepted, releases their capacity (`active_orders - 1`).

Errors (`OrderService.changeStatus`), checked in this order: move not in the table → 409
`ILLEGAL_TRANSITION` (details: `from`, `to`, `allowed_next`). Wrong role, or not the owner or
assigned rider → 403 `FORBIDDEN`. ACCEPTED before the payment webhook → 409 `PAYMENT_PENDING`.
PICKED_UP with no rider → 409 `RIDER_NOT_ASSIGNED`. Lost a race → 409 `CONCURRENT_UPDATE`.
Unknown status → 400 `VALIDATION_ERROR`.

Every move is a compare-and-set in SQL: `UPDATE orders ... WHERE id = ? AND status = :from`,
plus `AND payment_status = 'PAID'` for ACCEPTED and `AND rider_id = ?` for rider moves. The
checks in memory exist only to give precise error codes; the database decides.

## Consequences
- Paying never accepts the order on its own: the restaurant still has to accept. Two racing
  transitions cannot both win (one gets `CONCURRENT_UPDATE`).
- Every change appends to `order_events`. This feeds tracking, AI support and the delay classifier.

## Reading of "accept the order only after payment succeeds"

The brief could mean either "the system moves PLACED → ACCEPTED by itself when payment
succeeds" or "the restaurant cannot accept until payment succeeds". We implement the second:
accepting is the restaurant's decision (it may be closed or out of stock), so payment is a
precondition enforced in the same compare-and-set (`AND payment_status = 'PAID'`), and an early
accept gets 409 `PAYMENT_PENDING`. Payment arriving for a cancelled order, or a cancel after
payment, flags the order `REFUND_REQUIRED` instead of keeping the money silently.
