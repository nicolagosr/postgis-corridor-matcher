# ADR 002 — Dual `ST_DWithin` with a constant ceiling; functional GiST on `::geography`

**Status:** Accepted. For the search by demand, superseded by [ADR 005](005-reach-boxes-for-the-demand-side.md): the dual filter is still in the predicate and still what `BY_PAIR` and the predicate on its own rely on, and it is no longer how `BY_DEMAND` finds its trips.

## Context

Distances must be metric, so every predicate is
`ST_DWithin(a::geography, b::geography, metres)`. Two facts about how PostgreSQL uses a
GiST index for that predicate drive the design:

1. **The index must be on the expression.** An index on `route_geom` (geometry) does not
   serve `route_geom::geography`. Without a matching functional index, the planner
   falls back to `Seq Scan`.
2. **The expansion distance must be known before the scan.** `ST_DWithin` becomes an
   index condition `geog && _ST_Expand(other, distance)`. When the search is anchored on a
   demand, the per-trip radius `t.detour_radius_m` belongs to the very rows being
   searched, so it can't define the search box, and the route index goes unused.

## Decision

* Functional GiST indexes on `(route_geom::geography)`, `(origin_point::geography)` and
  `(destination_point::geography)`; GiST on the `TSTZRANGE` columns; partial indexes for
  hot states (`PUBLISHED` trips, `OPEN` demands, `ACCEPTED` matches).
* A **dual filter**: first `ST_DWithin(…, 20000)`, a constant the index can use, then
  `ST_DWithin(…, t.detour_radius_m)`, the real per-trip radius.
* The first filter is lossless only because of
  `CHECK (detour_radius_m > 0 AND detour_radius_m <= 20000)`. The constant lives once in
  Java (`SpatialLimits.MAX_DETOUR_RADIUS_M`) and is interpolated into the SQL.
  `QueryPlanIT` fails if it diverges from the CHECK.

## Verification

`QueryPlanIT` loads 5k + 5k rows and fails the build on a `Seq Scan` over `trips` or
`demands`, or when no `Index Scan`/`Bitmap Index Scan` uses the geography indexes. A
negative control removes the constant lines and asserts that `idx_trips_route_geog`
**disappears** from the `BY_DEMAND` plan: that shows the dual filter is load-bearing, not
decoration.

## Measured consequences (50k + 50k, see README)

* Without GiST, `BY_DEMAND` is a `Seq Scan` at about 0.6 s. With it: 0.23 ms
  (national) and 17 ms (metro).
* **Deleting the constant pre-filter** while keeping only the spatial GiST sends
  `BY_DEMAND` back to a `Seq Scan` (138–144 ms). With the temporal GiST present the
  planner enters through the departure window instead (2.3–4.3 ms), which hides the loss.
* **The selective dimension depends on how the data is distributed.** On national data,
  space prunes almost everything. On dense metro corridors, the 20 km box is weakly
  selective and the time window is the better filter, yet the planner still picks the
  spatial index and is 4–5× off the best plan.
* A **composite GiST `(window, geography)`** was within a small factor of the best plan
  on both distributions (metro 1.4 / 3.2 ms, national 0.27 / 0.28 ms for
  `BY_TRIP` / `BY_DEMAND`).

## What happened to the proposed follow-up

This ADR first proposed a composite GiST `(window, geography)` for a V2, to be decided
with production write rates in hand. A dataset of real routes settled it differently
(see [ADR 005](005-reach-boxes-for-the-demand-side.md)): on 600-vertex polylines the
composite index improves the median by about a third and leaves the tail where it was,
because the cost is in the thousands of routes a 20 km box returns, whichever index
returns them. The figures above come from four-vertex synthetic routes and should be read
with that in mind.

## Rejected alternatives

* **Storing `geography` columns.** `ST_LineLocatePoint` (direction of travel) needs
  `geometry`, so we would store both or cast the other way. One stored type with
  query-time casts and expression indexes is simpler.
* **Projecting to a local metric SRID.** Exact and fast, but it ties the schema to one
  region. `geography` stays correct anywhere.
* **A single `ST_DWithin` with the row radius.** Correct, and unindexable from the
  demand side. This is the plan the negative control demonstrates.
