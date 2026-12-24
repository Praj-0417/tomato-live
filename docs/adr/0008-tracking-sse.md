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
- **Ordering and threads:** the Redis listener runs on the one subscription thread and only
  parses each message and puts it on the outbox of every client watching that order; it never
  writes a socket, so it never blocks. Each client has its own outbox (256 events) written by
  its own virtual thread, so events reach a client in publish order and a slow client (full
  TCP buffer) delays only itself. Earlier versions shared 4 "stripe" threads, where one slow
  phone stalled a quarter of all orders (round 2 review m2).
- **What may be dropped:** only `location` updates and heartbeats, which the next one replaces.
  A full outbox first discards its pending locations to make room for a snapshot, a status
  change or the end of stream; if those still don't fit, the client is hopelessly behind and
  its stream is closed, and EventSource reconnects to a fresh snapshot. (The old stripe queues
  dropped the *oldest* task, which could be a DELIVERED event, leaving the stream open for
  30 min: round 2 review m1.) The stream is registered before the snapshot is built, so no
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
