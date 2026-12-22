# ADR 0008: Live tracking over SSE, fanned out by Redis pub/sub

Status: accepted

## Context
Customers need rider position, status and a live ETA. The brief accepts WebSocket or SSE. Traffic
is one-way (server → client), passes through Caddy, and the app may run as N instances.

## Decision
- **SSE, not WebSocket:** `GET /api/orders/{id}/track` returns an `SseEmitter`. It is plain
  HTTP, so auth, proxying and status codes work as usual, and `EventSource` reconnects by
  itself. We have no client → server traffic that would need a socket.
- **Events:** `snapshot` on connect, built from Postgres plus the rider's last location.
  After that: `status`, `rider_assigned`, `payment`, and `location` (lat, lng, eta_seconds,
  remaining_meters, speed_mps, speed_source, ts). Who may connect follows the
  `GET /api/orders/{id}` rules: the owner customer, owner restaurant, assigned rider, a rider
  holding the offer, or an admin.
- **Fan-out:** producers PUBLISH to `track:order:{id}` after commit (`AfterCommit`). Each
  instance PSUBSCRIBEs once to `track:order:*` (`TrackingGateway`) and forwards to the
  emitters it holds. No sticky sessions are needed.
- **Auth:** a Bearer header, or `?access_token=` **only on the track route**, because
  `EventSource` cannot set headers (`SecurityConfig.TRACK_PATH`). Every other route ignores the
  query token (`LenientInputIT.queryTokenOnlyWorksOnTheTrackRoute`).
- **Keep-alive:** a `:heartbeat` comment every 15 s.
- **Lifecycle:** a stream completes after the DELIVERED or CANCELLED status event, after
  `TRACKING_STREAM_TIMEOUT` (30 min; `EventSource` reconnects by itself and gets a fresh
  snapshot), and on `ContextClosedEvent`, before the web server's graceful shutdown waits for
  active requests. Without that, one open stream made every shutdown hang until it was killed.
- **Ordering and threads:** the Redis listener runs on the subscription thread and only hands
  each message to one of a fixed set of single-thread "stripes", chosen by order id. Events for
  one order stay in order, the thread count is fixed, and each stripe's queue is bounded (the
  oldest events are dropped and counted if a stripe falls 10,000 behind). The stream is
  registered before the snapshot is built and the snapshot goes through the same stripe, so no
  event falls between the two.
- **Proxy:** Caddy `flush_interval -1` and **no `encode`** directive, since compression buffers
  SSE (caddy#6293). The app also sends `X-Accel-Buffering: no` and `Cache-Control: no-cache`.

## Consequences
- Pub/sub is fire-and-forget. Events missed while disconnected are not replayed: there is no
  `Last-Event-ID`, and a reconnect gets a fresh snapshot instead.
- With the pattern subscription, every instance receives every order's events and drops the
  ones nobody local is watching. That is cheap at this scale. At large scale, subscribe per
  order on connect, or use sharded pub/sub.
- A token in the URL can end up in browser history. The Caddyfile sets no `log` directive.
