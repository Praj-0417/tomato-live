# AGENTS.md — Tomato Live backend
## Source of truth
docs/BRIEF.md. Never rename required endpoints, JSON fields, headers, env values
(EVAL_ENABLED, whsec_aiopen_r2_test) or tool names.
## Stack
Java 21, Spring Boot, Maven, PostgreSQL + Flyway (JdbcTemplate for critical SQL),
Redis (GEO, last-seen ZSET, pub/sub), Postgres job table + @Scheduled worker with
SKIP LOCKED as the queue, SSE via SseEmitter, springdoc at /docs, JUnit 5 +
Testcontainers, Docker Compose + Caddy on an Azure VM.
## Non-negotiables
- Dispatch never runs inside an HTTP request.
- Assignment safety lives in Postgres: conditional UPDATEs in one transaction plus
  unique partial indexes. Redis locks are an optimisation, never the guarantee.
- One error shape: {"error":{"code","message","details","request_id"}}.
- Every input validated. Every route in OpenAPI at /docs.
- No secrets in code or commits. New env vars go into .env.example.
## Working rules
- Small slices: code → tests → run → conventional commit.
- No new dependency without saying why.
- Never claim something works without running it.
- Ambiguity → ADR in docs/adr/.
- Boring, readable code with Javadoc on critical classes.
