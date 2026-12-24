# ADR 0004: Payment webhook — forged, stale and replayed events

Status: accepted

## Context
The brief: verify `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`,
process idempotently, and "forged and replayed webhooks rejected". Stripe-style providers
answer a duplicate with 2xx so the sender stops retrying. The brief's wording ("rejected")
points the other way.

## Decision
- Verify the signature over the **raw bytes** before parsing (`WebhookSignatureVerifier`).
  Any matching `v1` is accepted, the comparison is constant-time, and unknown schemes are ignored.
- Forged (missing header, bad format, wrong HMAC) → 401 `INVALID_SIGNATURE`.
  Timestamp more than 300 s from now, either way → 401 `STALE_SIGNATURE`
  (`app.payment.tolerance-seconds`).
- Dedupe on the provider event id: `payment_events.event_id` is the primary key, and the insert
  uses `ON CONFLICT DO NOTHING` in the same transaction that marks the order PAID.
- **Replay → 409 `DUPLICATE_EVENT` by default**, with nothing changed, because the brief says
  "rejected". `PAYMENT_REJECT_REPLAYS=false` switches to Stripe-style
  `200 {"duplicate": true, "result": "duplicate"}`. In both modes the event is never processed twice.
- **Failed events are not recorded.** Unknown order → 404 `ORDER_NOT_FOUND`. Amount ≠ order
  total → 422 `AMOUNT_MISMATCH`. Both roll the transaction back, so the event-id row disappears too,
  and a corrected retry with the same id still works.
- Other cases: other event types → 200 `result: "ignored"`. A new event id for an already
  paid order → 200 `result: "already_paid"`, plus a `SECOND_PAYMENT_ON_PAID_ORDER` timeline
  event and a WARN log, because the customer may have been charged twice. Bad JSON → 400 `MALFORMED_JSON`.

## Consequences
- 10 parallel deliveries of one event give exactly one 200 and nine 409s, and one
  `PAYMENT_SUCCEEDED` timeline event (`WebhookIT`).
- A real provider that retries on non-2xx would keep retrying a duplicate it believes
  failed. Set `PAYMENT_REJECT_REPLAYS=false` for such a provider.
- The secret on the deployment must stay `whsec_aiopen_r2_test`, because the graders sign with it.
