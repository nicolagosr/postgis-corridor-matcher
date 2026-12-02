# ADR 005 — Reach boxes: the per-trip radius stored in the index

**Status:** Accepted. Supersedes the follow-up proposed in
[ADR 002](002-dual-stdwithin-gist-indexing.md) for the search by demand.

## Context

ADR 002 made the route index usable from the demand side with a constant 20 km
pre-filter, and proposed a composite GiST `(window, geography)` as the next step. Both
were measured on synthetic routes of four vertices.

The `metro-real` dataset ([docs/dataset.md](../dataset.md)) replaced them with 50,000
real driving routes in Sydney and Melbourne, 595 vertices each on average. Two things
changed:

1. **A 20 km box is not selective in a city.** For one demand the route index returned
   about 20,000 trips, and the filter discarded all but a few dozen. Every one of those
   rows is a polyline of roughly 10 kB that has to be read before it can be rejected.
2. **The composite index does not help with that.** It changes which index returns the
   candidates, not how many there are or what each one costs. On `metro-real` it moved
   the median by a fraction and left the 95th percentile where it was (table below).

The real radius of a trip is between 1 and 8 km in this data. The search pays for 20
because the radius lives in the row being searched and an index cannot expand its search
box by a per-row value. That is the limit ADR 002 worked around. This ADR removes it.

## Decision

Store the radius inside what is indexed.

* `trip_reach` holds, for every `PUBLISHED` trip, the bounding box of each piece of at
  most 128 edges of its route, **grown by that trip's own detour radius**, as a core
  PostgreSQL `box`, next to a copy of the departure window. One GiST index covers
  `(reach, departure_window)`.
* A point within the radius of a piece is inside its box. So "which trips can reach this
  point at this time" is an index condition, `reach && point AND window && window`, with
  the real radius of each trip.
* `BY_DEMAND` asks it for the pickup and for the drop-off, keeps the trips that have both
  with a pickup piece not after every drop-off piece, reads those trips by primary key,
  and runs **the unchanged predicate** on them. The boxes never decide a match.
* The table is maintained by a trigger on `trips`, like every other invariant in this
  schema: a service that forgot to write the boxes would make trips unfindable with no
  error anywhere. Trips that stop being `PUBLISHED` lose their boxes, so the table
  follows the live offer and not the history.

`BY_TRIP`, `BY_PAIR` and the inverse-demand query are unchanged. They start from one
trip, whose radius is known before the scan.

### What makes it safe

A pre-filter has one failure that no functional test notices: leaving out a valid trip.
The boxes are therefore rounded outwards for each way the engine measures:

* **Distance** is geodesic and the box is in degrees. 110,000 m per degree is below the
  true figure at every latitude, so metres never become too few degrees.
* **Direction** uses `ST_LineLocatePoint`, which is planar: the point it picks on the
  route is not always the geodesically nearest one. The box grows by the same amount in
  latitude and longitude, taken one degree further from the equator, so the piece holding
  that point is found as well. Without this the "pickup piece not after drop-off piece"
  test could discard a trip the predicate accepts.
* **Long edges** bow away from the straight line between their vertices. A term in the
  square of the longest edge covers it: millimetres on a road polyline, metres on a
  20 km edge.

`TripReachIT` compares `BY_DEMAND` with the predicate on its own, demand by demand, over
routes with edges of up to 40 km and demands placed at 97 % to 103 % of the radius. It
fails when the boxes are shrunk by a tenth. `QueryPlanIT` fails the build if the plan
stops using `idx_trip_reach` or goes back to the route index.

### What it took to make the planner use it

Joined directly into the predicate, the candidate trips were ignored: the constant
pre-filter of ADR 002 makes the route index look like a one-row scan, so the planner
kept entering through it and applied the boxes afterwards, for no gain. The candidate
trips are now read in a `MATERIALIZED` CTE, which fixes the order. This only showed on
real routes; on the uniform data `QueryPlanIT` loads, the planner chose the boxes anyway.

## Measured consequences

`CorridorBenchmarkIT`, 50,000 trips and 50,000 demands, median / p95 over 25 anchors:

| Dataset | Variant | `BY_DEMAND` (ms) | Publish a trip (ms) | GiST (MB) |
|---|---|---:|---:|---:|
| metro-real | V2, reach boxes | 92.7 / 779.3 | 1.95 | 38.0 |
| metro-real | V1, route index and constant pre-filter | 398.2 / 1746.5 | 0.63 | 7.0 |
| metro-real | V1 + composite GiST | 926.3 / 5657.3 | 1.63 | 13.6 |
| metro (synthetic) | V2, reach boxes | 21.1 / 73.9 | 0.40 | 12.5 |
| metro (synthetic) | V1 | 18.3 / 26.8 | 0.30 | 6.8 |
| national (synthetic) | V2, reach boxes | 0.23 / 0.64 | 0.33 | 10.7 |
| national (synthetic) | V1 | 0.42 / 3.98 | 0.24 | 5.8 |

<sub>One run on a developer laptop, PostGIS under emulation (amd64 image on arm64).
Timings on this machine moved by a factor of two between runs: the V1 median on
`metro-real` was 154, 218 and 398 ms in three of them. Read the ratios and the access
paths, and take the absolute figures from the `benchmark` workflow.</sub>

* **On real routes the search by demand is about four times faster at the median and
  twice at the 95th percentile.** A separate comparison over 100 demands, outside the
  benchmark, gave 35 ms against 352 ms. The plan reads a dozen to a hundred trips by
  primary key where V1 read about 20,000 through the route index.
* **Publishing a trip costs about three times as much**, 1.3 ms more per trip on a
  600-vertex route: the trigger cuts the route and writes four or five boxes.
* **Space:** 256,688 boxes for 50,000 trips. 25 MB of table, 31 MB of GiST and 13 MB of
  primary key, next to 504 MB of `trips`.
* **On the synthetic corridors it does not help**, and the tail is worse (74 ms against
  27 ms at p95). Those routes have four vertices, so each is a single piece and its box
  is the whole corridor: there is nothing for the boxes to narrow. This is the dataset
  where the composite index looked best, and the reason it was proposed.
* **The composite index was the slowest indexed variant on real routes in this run.**
  In an earlier run it was a third faster than V1 at the median and level at p95. Either
  way it is not the fix.

## Limits

* **Expired trips keep their boxes for up to `corridor.reach.purge-interval`** (15
  minutes by default), when `TripReachRetention` deletes them. Until then the index
  discards them by window, so they cost space and never a wrong answer. The trip row
  stays; only its boxes go.
* **Routes that cross the antimeridian** are not supported, here or by the planar
  direction check that was already in place.
* **128 edges per piece** was the best of 32, 64, 128 and 256 on `metro-real`. It is a
  constant of the SQL function and worth measuring again on routes of a different kind.
* **`BY_TRIP` is untouched.** From the trip's side the cost is the distance from each
  nearby demand to one long polyline, which these boxes do not address.

## Rejected alternatives

* **Composite GiST `(window, geography)`** on `trips`: the ADR 002 follow-up. Measured
  above; it does not reduce the number of polylines read.
* **Storing the pieces' geometry** and measuring distance on them. Faster than V1 and
  slower than boxes alone, at fourteen times the size: the geometry was most of the table
  and the predicate measures the exact distance on the route anyway.
* **A smaller ceiling.** Lowering 20 km helps in proportion and caps what drivers may
  offer. The boxes make the cost follow each trip's radius with no cap.
