# Research notes

What we read before building, and what we actually took from each source. Where a source
describes a company's system, we only borrowed the general idea; nothing here claims to
describe how that company runs today.

## Dispatch

- **DoorDash: "Using ML and Optimization to Solve DoorDash's Dispatch Problem"**
  https://careersatdoordash.com/?p=5342
  Their dispatch weighs closeness to the store against when the order will be ready, and
  can batch orders from nearby stores. We kept the simplest version: nearest free rider to
  the restaurant, triggered only when the order is READY. Batching and "wait for a better
  rider" are listed as next steps (`RiderSelectionStrategy` is the plug-in point).

- **ByteByteGo: "DoorDash Dispatch: Building a Lightning-Fast Delivery System"**
  https://blog.bytebytego.com/p/doordash-dispatch-building-a-lightning
  Describes keeping coordination (state, rules) separate from computation (scoring workers).
  We took the split in miniature: the worker owns state changes in SQL, and the
  `RiderSelectionStrategy` only ranks candidates and never writes anything.

- **Swiggy: "Re-Architecting Swiggy's logistics systems"**
  https://bytes.swiggy.com/re-architecting-swiggys-logistics-systems-ddf301a29fa0
  A monolith that hit vertical-scaling limits, re-modelled as tasks, jobs, legs and trips
  for multi-leg delivery. Our lesson: start as a modular monolith with clear packages
  (ADR 0001), and keep "one order = one pickup + one drop" until batching forces a richer model.

## Locations

- **"How Uber, Swiggy & Zomato find the nearest delivery agent in real time" (dev.to)**
  https://dev.to/umesh_kushwaha_6655ba4c0d/how-uber-swiggy-zomato-find-the-nearest-delivery-agent-in-real-time-2jgi
  A generic design (the post says it isn't documentation of those companies): GEOADD for
  positions, radius search, then offers to candidates one after another. We took the GEO set
  and sequential offers. We did not take the Redis lock as the guarantee; assignment safety is
  in Postgres (ADR 0005, ADR 0006).

- **Redis GEOSEARCH** https://redis.io/docs/latest/commands/geosearch/
  `FROMLONLAT … BYRADIUS … ASC COUNT n WITHDIST` returns the nearest members with distances
  (Redis 6.2+). Its cost depends on how many members are in the search area, not on the whole
  fleet. Used in `RiderPresence.nearest` with radii of 1, 2, 4 and 8 km (ADR 0007).

## Payments webhook

- **Stripe webhook signatures** https://docs.stripe.com/webhooks/signatures
  Copied the scheme the brief asks for: `t=<ts>,v1=<hex>` over `"<t>.<raw body>"`,
  HMAC-SHA256, accept any matching `v1`, ignore unknown schemes, constant-time compare, raw
  bytes only, and a 5-minute tolerance (Stripe's library default). Also took "dedupe by
  event id" (ADR 0004).

- **OWASP Webhook Security Cheat Sheet**
  https://cheatsheetseries.owasp.org/cheatsheets/Webhook_Security_Cheat_Sheet.html
  Confirmed the checklist: verify before parsing, 401 on a bad signature, an authenticated
  timestamp, keep processed event ids, and make side effects idempotent.

## Idempotent order creation

- **Stripe: "Designing robust and predictable APIs with idempotency"** https://stripe.com/blog/idempotency
  The client sends `Idempotency-Key`. A retry with a known key returns the first result
  and causes no side effects. We return the stored status and body with an
  `Idempotent-Replayed: true` header.

- **Brandur: "Implementing Stripe-like Idempotency Keys in Postgres"** https://brandur.org/idempotency-keys
  Took the table shape (key unique per user, request fingerprint, stored response).
  Order creation makes no external calls, so we skip recovery points: one transaction holds
  the key row, the order and the response (ADR 0002). We return 422 on a body mismatch (as the
  IETF Idempotency-Key draft does) where brandur uses 409. We have no key reaper yet.

## Queue

- **PostgreSQL SELECT … FOR UPDATE SKIP LOCKED**
  https://www.postgresql.org/docs/16/sql-select.html#SQL-FOR-UPDATE-SHARE
  The docs say skipping locked rows "can be used to avoid lock contention with multiple
  consumers accessing a queue-like table". That is the basis of `dispatch_jobs` (ADR 0006).
  We also use it for rider rows and for the offer-expiry sweep.

## Realtime through the proxy

- **Caddy `reverse_proxy` flush_interval**
  https://caddyserver.com/docs/caddyfile/directives/reverse_proxy
  `flush_interval -1` turns off buffering and flushes every write. Caddy already flushes
  `text/event-stream` immediately; we set it anyway so the behaviour is explicit (ADR 0008).

- **Caddy issue #6293: reverse-proxied SSE and compression**
  https://github.com/caddyserver/caddy/issues/6293
  With `encode` on, SSE headers and events were held back by the compressor. That is
  why `deploy/Caddyfile` has no `encode` directive.

## AI support

- **Azure OpenAI function calling**
  https://learn.microsoft.com/en-us/azure/ai-services/openai/how-to/function-calling
  The model returns `tool_calls`, the app runs them and replies with `role: "tool"` messages.
  The guidance the support module (being added) follows: validate the name and arguments,
  use read-only, least-privilege tools, and never take facts from the model. Tools read real
  order data, and a deterministic fallback answers when Azure OpenAI is not configured.
