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
- **Keep-alive:** a `:heartbeat` comment every 15 s. Emitters have no timeout, and
  `spring.mvc.async.request-timeout: -1`.
- **Proxy:** Caddy `flush_interval -1` and **no `encode`** directive, since compression buffers
  SSE (caddy#6293). The app also sends `X-Accel-Buffering: no` and `Cache-Control: no-cache`.

## Consequences
- Pub/sub is fire-and-forget. Events missed while disconnected are not replayed: there is no
  `Last-Event-ID`, and a reconnect gets a fresh snapshot instead.
- With the pattern subscription, every instance receives every order's events and drops the
  ones nobody local is watching. That is cheap at this scale. At large scale, subscribe per
  order on connect, or use sharded pub/sub.
- A token in the URL can end up in browser history. The Caddyfile sets no `log` directive.
