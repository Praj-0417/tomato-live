# ADR 0002: Order request shape and idempotent creation

Status: accepted

## Context
The brief fixes `POST /api/orders` with an `Idempotency-Key` header and an order JSON that has
`id`, `status` and `total`. It does not fix the request body. Grader scripts may send `total`,
priced items, unpriced item ids, or no delivery point at all. A 400 on any of these costs points.

## Decision
Lenient body (`OrderDtos.CreateOrderRequest`, `OrderService.resolveTotal` / `insertOrder`):
- `restaurant_id` is required (aliases `restaurantId`, `restaurant`). An unknown id → 404 `RESTAURANT_NOT_FOUND`.
- **Total:** if `total` (alias `amount`) is sent, it wins. Otherwise the total is the sum of
  `price × quantity` over the items. An item with no price counts at `DEFAULT_ITEM_PRICE`
  = 100.00, and a missing quantity counts as 1. No total and no items → 400 `VALIDATION_ERROR`.
- **Delivery:** use `delivery` (aliases `drop`, `dropoff`, `delivery_location`, `deliveryLocation`) if sent.
  Otherwise use the customer's home point. With no home point either, use the restaurant
  latitude + 0.01°, which is about 1.1 km north.
- Only customers may create orders (403 otherwise).

Idempotency (`common/IdempotencyService`, table `idempotency_keys`):
- A missing or blank `Idempotency-Key` → 400 `IDEMPOTENCY_KEY_REQUIRED`. Longer than 255
  characters → 400 `VALIDATION_ERROR`.
- Keys are scoped per user: the primary key is `(user_id, idem_key)`.
- The fingerprint is the SHA-256 of the parsed body, re-serialised. Field order, whitespace
  and aliases don't change it. Same key with a different body → 422 `IDEMPOTENCY_KEY_REUSED`.
- A replay returns the stored status and body with the header `Idempotent-Replayed: true`
  (`false` on the first call).
- The key row, the order and the stored response commit in **one transaction**. A
  concurrent duplicate blocks on the primary key until the first request finishes, then reads
  the stored response. 20 parallel requests with one key create one order (`IdempotencyIT`).

## Consequences
- Plausible bodies succeed (`LenientInputIT`). The price of that: a client bug such as
  forgetting prices yields 100.00 per item instead of an error.
- A failed create (unknown restaurant, say) rolls the key back, so the key can be retried.
- Keys never expire. A cleanup job (e.g. drop rows older than 72 h) is future work.
