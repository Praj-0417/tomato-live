# Submission summary

Three lines, 557 characters including line breaks (limit 600).

```text
Tomato Live: Java 21 + Spring Boot delivery backend with idempotent orders, a strict state machine, HMAC payment webhooks, Redis GEO rider pings, async SKIP LOCKED dispatch (30 s offers), SSE tracking with live ETA and tool-grounded AI support.
No double assignment: accept is one transaction of 3 conditional UPDATEs plus unique indexes, proven by 50-way race tests, a simulator in CI and a live load run (100 riders, 300 orders, 0 doubles).
Bonus: 2-order batching, surge-aware assignment, rate limiting. 226 tests, 90% coverage, Compose + Caddy on Azure.
```

- Repository: https://github.com/Praj-0417/tomato-live (make it public before submitting)
- Live: https://tomato-live-pranav.malaysiawest.cloudapp.azure.com (API docs at https://tomato-live-pranav.malaysiawest.cloudapp.azure.com/docs)
