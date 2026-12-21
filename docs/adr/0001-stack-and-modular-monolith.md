# ADR 0001: Stack, and one deployable with package modules

Status: accepted

## Context
One person has 5 days to build this. The brief allows "one deployable with clear modules". The grader needs a
live link that stays up until 31 Jan on one small Azure VM. The hard requirements are about
concurrency: no double assignment, capacity never exceeded, idempotent creates and webhooks.
Every one of these comes down to exact SQL and exact transaction boundaries.

## Decision
- Java 21, Spring Boot 4 (Spring MVC with virtual threads), Maven, PostgreSQL 16 + Flyway,
  Redis 7, springdoc at `/docs`, Testcontainers. Docker Compose + Caddy on one VM.
- A modular monolith with one package per module: `auth`, `common`, `rider`, `order`, `payment`,
  `dispatch`, `location`, `tracking`, `eval`, `spike` and `support`. Dependencies point one way
  (support → dispatch/payment/location → tracking → order/rider → auth/common). The order module
  publishes `OrderEvents` and dispatch and tracking listen, so order never calls them;
  `ArchitectureTest` (ArchUnit) fails the build on any package cycle. The dispatch
  worker runs in the same JVM on scheduler threads, never inside an HTTP request.
- **JdbcTemplate for all SQL, no JPA.** The safety guarantees are conditional UPDATEs
  (`... WHERE status = 'PENDING' AND expires_at > now()`), `FOR UPDATE SKIP LOCKED`,
  `INSERT ... ON CONFLICT DO NOTHING` and partial unique indexes. With JPA these would need
  native queries anyway, and dirty checking or flush ordering could reorder or merge writes.
  We need the row-lock order (offers → order → rider) to be exactly what the code shows.
- **No Lombok. Java records instead**, for DTOs (`OrderDtos`), rows (`OrderRow`,
  `RiderRepository.Load`), and config (`DispatchProperties`, `AuthProperties`). Records are
  immutable, generate no hidden code, and need no annotation processor. Anyone reading the code
  in the walkthrough sees all of it.
- Transactions are opened explicitly with `TransactionTemplate`, not `@Transactional`, so
  the boundary is visible and there is no self-invocation trap.

## Consequences
- More SQL to write and review, but each guarantee can be pointed to in one statement.
- Mapping rows by hand (`OrderRepository.map`) is boilerplate we accept.
- Modules are packages, not enforced boundaries. There are cycles today (`order` ↔ `dispatch`,
  `order` ↔ `tracking`, `location` ↔ `dispatch`). Splitting into services would mean
  cutting those first.
- Running N copies of the app is safe (ADR 0006, ADR 0008); production runs one.
