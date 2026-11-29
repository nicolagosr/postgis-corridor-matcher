# ADR 001 — `JdbcTemplate` and native SQL over JPA/Hibernate

**Status:** Accepted

## Context

The engine is spatial SQL: `ST_DWithin` on `::geography`, `ST_LineLocatePoint` on
`geometry`, `TSTZRANGE` overlap, a `CROSS JOIN LATERAL`, a view, partial unique indexes,
and `SELECT … FOR NO KEY UPDATE OF t`. Its performance contract is a query plan
(`QueryPlanIT`), which can only be asserted on SQL we write ourselves.

## Decision

Persistence is `JdbcTemplate` with hand-written SQL in text blocks. No JPA, no Hibernate
Spatial, no repository-method derivation. Every SQL string the engine runs is a
`static final` constant, so tests can `EXPLAIN` **the exact same string** the
application executes.

## Consequences

* **The plan is reviewable.** A reviewer reads the predicate that runs in production,
  not a Criteria tree or a JPQL→SQL translation. `QueryPlanIT` asserts on those
  constants.
* **Lock semantics are explicit.** The lock order (trip → match → demand) and the lock
  strength (`NO KEY UPDATE`, so foreign-key `KEY SHARE` checks don't block) are written
  out, not inferred from `@Lock(PESSIMISTIC_WRITE)`, which maps to `FOR UPDATE` and would
  serialise proposals behind acceptances.
* **No dirty checking or identity map.** Transitions re-read rows *under the lock*, and
  stale entity state can't sneak past a check.
* **Cost:** row mapping is manual (`RowMapper` lambdas), and there is no schema
  generation. The latter is a feature: Flyway is the single owner of the schema.
* Domain types are immutable records; mapping goes one way, rows → records.
