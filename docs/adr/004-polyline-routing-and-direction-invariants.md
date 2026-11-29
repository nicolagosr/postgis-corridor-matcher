# ADR 004 — Full-resolution polylines behind a `Router`; direction as an invariant

**Status:** Accepted

## Context

Corridor matching is only as good as the route geometry. A straight line between origin
and destination cuts corners by kilometres. A simplified overview polyline moves vertices
by hundreds of metres, which is enough to flip a 5 km detour test, and on winding roads
it can **reorder** where two points project onto the line. Separately, the most common
and most damaging matching bug is direction: without an explicit check, a southbound
trip "serves" a northbound demand on the same road.

## Decision

**Routing**

* A `Router` interface returns a `Route` (full polyline, distance, duration). The engine
  never calls a router. It only reads the polyline persisted with the trip, so matching
  is a pure function of database state.
* `OsrmRouter` calls `/route/v1/driving/{lon,lat;…}?overview=full&geometries=geojson`:
  full resolution, lossless GeoJSON. 4xx/`NoRoute` maps to HTTP 422, an unreachable
  backend to 503.
* `DeterministicCorridorRouter` is the default: straight corridors between waypoints,
  densified to ≤ 250 m vertices, so PostGIS geodesic distance and the linear
  interpolation agree to the millimetre. It needs no map data, and every spatial edge
  case in the suite is reproducible (L-shaped and reversed routes are just waypoint
  choices).

**Direction of travel**

* `ST_LineLocatePoint(route, p)` gives each point's position along the polyline as a
  fraction in `[0, 1]`. A candidate requires `pickup_fraction < dropoff_fraction`.
* The fractions are persisted on `matches`, guarded by `CHECK (pickup_fraction <
  dropoff_fraction)` (`direction_of_travel`) and `fractions_in_unit_interval`. Even a
  service-layer bug can't store a backwards match.
* The persisted fractions define the half-open segment `[pickup, dropoff)` used by
  per-segment occupancy (ADR 003), so direction and capacity share one coordinate system.

## Consequences

* Direction is evaluated **along the route**, not by compass bearing. On an L-shaped
  route, a demand from the first leg to the second matches and the reverse does not
  (`MatchingEngineIT.directionFollowsTheBentPolyline`).
* Known limitation: a route that passes the same place twice (a loop or a
  there-and-back) projects a point onto its **closest** vertex, which can be the "wrong
  pass". Fixing that needs route segmentation or `ST_LineLocatePoint` on sub-lines, and
  can be added without touching the schema.
* Polylines are stored at full resolution. That costs storage, and buys correctness at
  the detour scales this domain uses.
