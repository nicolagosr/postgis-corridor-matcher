# postgis-corridor-matcher

A corridor-based spatial matching engine for shared trips **and** parcels, built on
PostgreSQL 16 + PostGIS 3.4, Java 21 and Spring Boot 3.4.

Given a driver's route (a full road polyline plus a departure *window*), it finds every
passenger or parcel whose pickup **and** drop-off lie within the driver's detour radius,
**in the direction of travel**, inside an overlapping time window, and that fits in the
vehicle **on every segment of the route it occupies**. The same question can be asked from
either side (trip → demands, demand → trips), or for a route nobody has published yet
("who would I serve if I drove Parramatta → CBD on Friday morning?").

The matching logic is a few dozen lines of SQL. Most of the engineering goes into keeping
that SQL **correct** (one predicate, enforced symmetry, database-level invariants),
**fast** (index-assisted plans that the build verifies), and **safe under concurrency**
(totally ordered pessimistic locks and per-segment occupancy).

```
docker compose up --build        # PostGIS + API on :8080, schema migrated by Flyway
./mvnw test                      # 73 tests, real PostGIS via Testcontainers, incl. query-plan checks
```

---

## Contents

- [Quick start](#quick-start)
- [Architecture](#architecture)
- [How a match is decided](#how-a-match-is-decided)
- [Geography vs geometry](#geography-vs-geometry)
- [Match lifecycle, locking and occupancy](#match-lifecycle-locking-and-occupancy)
- [Testing strategy](#testing-strategy)
- [Benchmark](#benchmark)
- [Configuration](#configuration)
- [Scope](#scope)
- [Architecture Decision Records](#architecture-decision-records)

---

## Quick start

Requirements: Docker. (Java 21 only if you want to run the tests or the app outside Docker.)

```bash
docker compose up --build
# Ports are overridable if 5432/8080 are taken:
POSTGRES_PORT=5434 APP_PORT=8088 docker compose up --build
```

Publish a trip, a parcel demand, find matches, propose and accept:

```bash
API=http://localhost:8080/api/v1

TRIP=$(curl -s -X POST $API/trips -H 'Content-Type: application/json' -d '{
  "driverId": "11111111-1111-1111-1111-111111111111",
  "waypoints": [{"lat": -33.8150, "lon": 151.0036}, {"lat": -33.8700, "lon": 151.2070}],
  "departureWindow": {"from": "2030-12-01T07:00:00+11:00", "to": "2030-12-01T08:30:00+11:00"},
  "detourRadiusM": 3000,
  "capacity": {"seats": 3, "parcels": {"volumeL": 200, "weightKg": 40, "acceptsFragile": true}}
}' | jq -r .id)

DEMAND=$(curl -s -X POST $API/demands -H 'Content-Type: application/json' -d '{
  "requesterId": "22222222-2222-2222-2222-222222222222",
  "origin": {"lat": -33.840, "lon": 151.06}, "destination": {"lat": -33.873, "lon": 151.19},
  "window": {"from": "2030-12-01T07:30:00+11:00", "to": "2030-12-01T09:00:00+11:00"},
  "load": {"type": "PARCEL", "volumeL": 30, "weightKg": 4.5, "fragile": true}
}' | jq -r .id)

curl -s $API/trips/$TRIP/matches | jq          # demand along this trip, in pickup order
curl -s $API/demands/$DEMAND/matches | jq      # trips for this demand, least detour first

MATCH=$(curl -s -X POST $API/matches -H 'Content-Type: application/json' \
  -d "{\"tripId\":\"$TRIP\",\"demandId\":\"$DEMAND\"}" | jq -r .id)
curl -s -X POST $API/matches/$MATCH/transitions -H 'Content-Type: application/json' -d '{"to":"ACCEPTED"}' | jq
```

Load 50,000 trips + 50,000 demands along synthetic Sydney and Melbourne corridors (≈5 s):

```bash
curl -s -X POST "$API/admin/seed?trips=50000&demands=50000"
# or at boot, into an empty database:
CORRIDOR_SEED_ON_STARTUP=true docker compose up --build
```

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/v1/trips` | Route the waypoints and publish a trip |
| `GET` | `/api/v1/trips/{id}` | Trip with its full polyline |
| `GET` | `/api/v1/trips/{id}/matches` | Candidate demands, in pickup order |
| `POST` | `/api/v1/demands` | Publish a `PASSENGER` or `PARCEL` demand |
| `GET` | `/api/v1/demands/{id}/matches` | Candidate trips, least total detour first |
| `POST` | `/api/v1/demands/{id}/withdraw` | Withdraw an uncommitted demand |
| `POST` | `/api/v1/prospective-trips/demand?sample=20` | **Inverse demand** for an unpublished route |
| `POST` | `/api/v1/matches` | Propose a (trip, demand) pair |
| `POST` | `/api/v1/matches/{id}/transitions` | `{"to": "ACCEPTED" \| "REJECTED" \| "CANCELLED" \| "COMPLETED" \| "NO_SHOW"}` |
| `POST` | `/api/v1/admin/seed` | Synthetic benchmark load (disable outside dev) |

Errors are [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details; 409s carry a
stable `code` (`CAPACITY_EXCEEDED`, `ILLEGAL_TRANSITION`, `DEMAND_UNAVAILABLE`, …).

### Real routing (optional)

By default trips are routed by `DeterministicCorridorRouter`, which needs no map data and
makes every test reproducible. To route over real roads with OSRM:

```bash
OSRM_PBF_URL=https://download.geofabrik.de/australia-oceania/australia-latest.osm.pbf \
  ./scripts/osrm-prepare.sh
CORRIDOR_ROUTING_PROVIDER=osrm docker compose --profile osrm up --build
```

---

## Architecture

A modular monolith. Each package exposes interfaces and immutable records at its root;
the `Jdbc*` implementations are package-private, so the only way into a module is its
contract. Flyway is the sole owner of the schema.

```mermaid
flowchart LR
    subgraph web["web (HTTP adapters)"]
        TC[TripController]
        DC[DemandController]
        PC[ProspectiveTripController]
        MC[MatchController]
        SC[SeedController]
    end

    subgraph trips
        TS([TripService]) -.impl.- JTS[JdbcTripService]
    end
    subgraph demands
        DS([DemandService]) -.impl.- JDS[JdbcDemandService]
    end
    subgraph matching
        ME([MatchingEngine]) -.impl.- JME[JdbcMatchingEngine]
        MS([MatchService]) -.impl.- JMS[JdbcMatchService]
        SQL[[MatchingSql<br/>single predicate]]
    end
    subgraph routing
        R([Router]) -.impl.- DR[DeterministicCorridorRouter]
        R -.impl.- OR[OsrmRouter]
    end
    subgraph seed
        SS[SyntheticCorridorSeeder]
    end

    TC --> TS & ME
    DC --> DS & ME
    PC --> R & ME
    MC --> MS
    SC --> SS
    JTS --> R
    JMS --> ME & TS & DS
    JME --> SQL

    JTS & JDS & JME & JMS & SS --> PG[(PostgreSQL 16<br/>+ PostGIS 3.4)]
    OR -. HTTP .-> OSRM[(OSRM)]
    FW[Flyway V1, V2] --> PG
```

```
src/main/java/dev/corridormatcher
├── shared/     GeoPoint, Polyline, TimeWindow, SpatialLimits, base exceptions
├── routing/    Router ← OsrmRouter | DeterministicCorridorRouter
├── trips/      TripService, Trip, TripDraft, VehicleCapacity (seats + parcel capacity)
├── demands/    DemandService, Demand, sealed Load = PassengerLoad | ParcelLoad
├── matching/   MatchingEngine, MatchService, MatchStatus, MatchingSql ← the core
├── seed/       SyntheticCorridorSeeder (set-based, reproducible via setseed)
└── web/        REST controllers + problem-detail mapping
src/main/resources/db/migration/V1__init_postgis_schema.sql, V2__trip_reach.sql
```

---

## How a match is decided

A demand `d` is a candidate for a trip `t` iff **all** of the following hold. They are
defined once, in [`MatchingSql`](src/main/java/dev/corridormatcher/matching/MatchingSql.java),
and four queries are assembled from that one definition: `BY_TRIP`, `BY_DEMAND`, `BY_PAIR`
(re-validating a proposal) and `PROSPECTIVE_TRIP` (inverse demand). `BY_DEMAND` first narrows
the trips with the [reach boxes](#reach-boxes-the-per-trip-radius-inside-the-index); the
definition that decides is the same.

1. `t` is `PUBLISHED` and its departure window has not ended.
2. `d` is in the `available_demands` view: `OPEN`, not expired, and without a committed
   (`ACCEPTED` / `COMPLETED` / `NO_SHOW`) match.
3. `t.departure_window && d.time_window`: the windows overlap.
4. `t.driver_id <> d.requester_id`.
5. Origin **and** destination within `t.detour_radius_m` metres of the route, measured on
   `geography`, with the **dual `ST_DWithin`** described below.
6. `ST_LineLocatePoint(route, origin) < ST_LineLocatePoint(route, destination)`: pickup
   comes before drop-off **along the polyline** (direction of travel).
7. The empty vehicle can carry the load: `seats_total >= seats_needed` for passengers;
   volume, weight and fragility for parcels.

### The dual `ST_DWithin`

```sql
-- (1) constant pre-filter: the only form a GiST index can use
AND ST_DWithin(t.route_geom::geography, d.origin_point::geography, 20000)
-- (2) the real, per-trip radius, evaluated on the survivors
AND ST_DWithin(t.route_geom::geography, d.origin_point::geography, t.detour_radius_m)
```

To search an R-tree the planner has to know how far to expand the search box *before*
the scan starts. When the search is anchored on a demand, the radius `t.detour_radius_m`
lives in the very rows being searched, so on its own it can't drive the index. The
constant `20000` can. It never drops a true match, because the
`detour_radius_within_ceiling` CHECK guarantees no trip exceeds it. `QueryPlanIT` checks
that the Java constant and the CHECK stay the same number, and includes a negative
control showing the route index **disappears from the plan** when the constant is removed.
See [ADR 002](docs/adr/002-dual-stdwithin-gist-indexing.md).

### Reach boxes: the per-trip radius, inside the index

The constant keeps the route index usable, and on real data that is not enough. A 20 km
box around a point in a city touches most of the routes in it: on 50,000 real routes the
index hands back about 20,000 polylines for one demand, and the filter throws nearly all
of them away.

V2 puts the radius on the other side of the comparison. Each published route is cut into
pieces of at most 128 edges, and `trip_reach` stores the bounding box of each piece
**already grown by that trip's own radius**, next to the departure window:

```sql
-- pieces that can pick this demand up, by index alone
  FROM trip_reach r
 WHERE r.reach && box(point(origin_lon, origin_lat))   -- the trip's real radius, not 20 km
   AND r.departure_window && demand.time_window
```

The search by demand asks that twice, for the pickup and for the drop-off, keeps the trips
that have both in an order a vehicle can drive, and only then reads their polylines. The
boxes never decide a match: the seven conditions above run unchanged on what they let
through. A pre-filter can only be wrong by leaving a valid trip out, so `TripReachIT`
compares it with the predicate alone, demand by demand, on routes and distances chosen to
sit on the edge of the boxes. The database maintains the table with a trigger, and only
for `PUBLISHED` trips. See [ADR 005](docs/adr/005-reach-boxes-for-the-demand-side.md).

---

## Geography vs geometry

Each spatial operation is evaluated in the type that makes it correct:

```mermaid
flowchart TB
    subgraph stored["Stored as GEOMETRY(…, 4326)"]
        RG["trips.route_geom<br/>LineString"]
        OP["demands.origin_point<br/>Point"]
        DP["demands.destination_point<br/>Point"]
    end

    subgraph geog["Cast to ::geography (metres on the spheroid)"]
        DW["ST_DWithin(…, 20000)<br/>index-assisted pre-filter"]
        DW2["ST_DWithin(…, t.detour_radius_m)<br/>exact per-trip radius"]
        DI["ST_Distance → pickup/dropoff detour (m)"]
        IX[("GiST on (col::geography)<br/>functional index — must match<br/>the cast expression exactly")]
    end

    subgraph geom["Kept as geometry (linear referencing)"]
        LL["ST_LineLocatePoint(route, point)<br/>→ fraction ∈ [0, 1]"]
        DIR{"pickup_fraction<br/>&lt; dropoff_fraction"}
    end

    RG & OP & DP --> DW --> DW2 --> DI
    IX -. serves .-> DW
    RG & OP & DP --> LL --> DIR
    DIR -->|true| OK([candidate])
    DIR -->|false| NO([wrong direction: discarded])
```

* **Distances are `geography`.** In SRID 4326 a bare `ST_DWithin(geom, geom, 5000)`
  means 5000 **degrees**, which is the whole planet. Every metric predicate casts, and
  the GiST indexes are built on the cast expression, or the planner can't use them.
* **Linear referencing is `geometry`.** `ST_LineLocatePoint` has no geography variant.
  The fraction it returns is what tells pickup from drop-off, and it's persisted with the
  match so per-segment occupancy is pure arithmetic over `matches`.

See [ADR 004](docs/adr/004-polyline-routing-and-direction-invariants.md).

---

## Match lifecycle, locking and occupancy

```mermaid
stateDiagram-v2
    [*] --> PROPOSED: POST /matches<br/>(re-validated by BY_PAIR)
    PROPOSED --> ACCEPTED: occupancy + availability<br/>checked under lock
    PROPOSED --> REJECTED
    PROPOSED --> CANCELLED
    ACCEPTED --> COMPLETED
    ACCEPTED --> NO_SHOW
    ACCEPTED --> CANCELLED: frees its segment
    REJECTED --> [*]
    CANCELLED --> [*]
    COMPLETED --> [*]
    NO_SHOW --> [*]
```

**Totally ordered pessimistic locks.** Every transition locks **trip → match → demand**,
always in that order, with `SELECT … FOR NO KEY UPDATE`. A deadlock needs two transactions
taking locks in opposite orders, and one global order rules that out. `NO KEY UPDATE`
rather than `UPDATE` means proposals, whose foreign-key checks take `KEY SHARE`, never
queue behind an in-flight acceptance.

* Two acceptances on the **same trip** serialise on the trip lock, so the second sees the
  first's commit before it computes occupancy.
* Two drivers accepting the **same demand** hold different trip locks and meet on the
  demand lock. The loser re-reads `available_demands` and gets `DEMAND_UNAVAILABLE`. The
  partial unique index `uq_matches_demand_committed` is the database-level backstop.

**Per-segment occupancy.** The engine checks the *empty* vehicle (an upper bound).
Acceptance checks the real load: each accepted match occupies the half-open interval
`[pickup_fraction, dropoff_fraction)`, so one seat can serve A→B and then B→C. Occupancy
is a step function, and its maximum over a segment is reached at a rising edge, so the
`OCCUPANCY` query only evaluates the load at the incoming pickup plus every accepted pickup
inside the segment. Seats, parcel volume and parcel weight peak independently.

---

## Testing strategy

```bash
./mvnw test   # unit + integration, against a real postgis/postgis:16-3.4 container
```

No H2, no mocks of the database: the engine *is* PostGIS functions, GiST indexes and
planner behaviour.

| Suite | What it pins down |
|---|---|
| `MatchingEngineIT` | Wrong direction discarded (straight and L-shaped polylines); geodesic radius at 4 km in / 6 km out; per-trip radius; disjoint, touching (half-open) and overlapping windows; expired demand; seats, parcel volume / weight / fragility; mixed passenger + parcel trips; own demand excluded; committed and withdrawn demand disappear; **exact symmetry** of `BY_TRIP` vs `BY_DEMAND` vs `BY_PAIR` over a randomised 5×60 grid; **inverse demand equals what the published trip matches**. |
| `OccupancyAndConcurrencyIT` | Disjoint legs share a seat; overlapping legs over capacity rejected; peak found at an *interior* breakpoint; multi-seat bookings; parcel volume/weight per segment; cancellation frees capacity; state machine under lock; **12 concurrent accepts on a 3-seat trip → exactly 3**; **one demand on 6 trips → exactly 1**; **a shuffled 48-task accept/cancel storm across trips → zero deadlocks, no double-commit, no oversell**; withdraw racing accept. |
| `QueryPlanIT` | Loads 5k + 5k rows, runs `EXPLAIN (FORMAT JSON)` on the **engine's own SQL strings**, walks the plan tree and **fails the build on a `Seq Scan`** over `trips`/`demands`/`trip_reach`, or if no `Index Scan`/`Bitmap Index Scan` hits the expected GiST index: the reach boxes for `BY_DEMAND`, the geography indexes for the rest. Also: negative control without the constant pre-filter; `CHECK` ↔ `SpatialLimits.MAX_DETOUR_RADIUS_M` sync; indexes defined on the `::geography` expression. |
| `TripReachIT` | **The reach pre-filter never loses a match**: `BY_DEMAND` equals the predicate with no pre-filter for every demand, over routes with edges up to 40 km and demands placed at 97–103 % of the radius. One box per 128 edges; boxes follow radius, window and status changes; deleted with the trip; purged once the window has ended. |
| `ApiIT` | Full lifecycle over HTTP, polymorphic JSON, 201/400/404/409 problem details, inverse-demand endpoint persists nothing. |
| `SyntheticCorridorSeederIT` | Seeded rows satisfy every CHECK and produce matches; same seed ⇒ same geometry. |
| Unit tests | `MatchStatus` transition table, both routers (OSRM via `MockRestServiceServer`), Java-side invariants mirroring the CHECKs. |

---

## Benchmark

```bash
./mvnw test -Dtest=CorridorBenchmarkIT -Dbenchmark=true   # writes target/benchmark.md and target/plans/
```

The same command runs on GitHub Actions: the `benchmark` workflow starts by hand
(`workflow_dispatch`) or on a pull request that touches the benchmark, and uploads the
table, the `EXPLAIN (ANALYZE, BUFFERS)` plans and the runner's environment.

Three datasets of **50,000 trips + 50,000 demands** each, measured with
`EXPLAIN (ANALYZE, FORMAT JSON)` on the engine's real SQL over 25 anchors. The first
variant is the schema as shipped. Every other one disables the reach boxes and runs the
predicate alone, as V1 did, with its indexes created or dropped inside a transaction that
is rolled back. The "without the constant pre-filter" variants change the query and not
the indexes: they delete the two constant `ST_DWithin` lines, the same edit as the
negative control in `QueryPlanIT`. Publishing a trip is timed as 500 single-row inserts.

* **metro-real**: real driving routes in Sydney and Melbourne, 595 vertices on average,
  between places drawn from open population and OpenStreetMap data, with a commuting
  time profile. Built by `scripts/dataset/build.sh`; see [docs/dataset.md](docs/dataset.md).
* **metro**: the synthetic seeder. Six hand-drawn corridors of four vertices in the same
  two cities, windows spread evenly over 7 days.
* **national**: short straight trips and demands spread uniformly over continental
  Australia. Space is strongly selective.

| Dataset | Indexes | `BY_TRIP` median / p95 (ms) | `BY_DEMAND` median / p95 (ms) | `BY_DEMAND` access path | Publish a trip, median (ms) | GiST on `trips` and `trip_reach` (MB) |
|---|---|---:|---:|---|---:|---:|
| metro-real | V2 as shipped (reach boxes) | 52.03 / 200.22 | 27.12 / 236.79 | Bitmap Index Scan (`idx_trip_reach`) | 2.697 | 38.6 |
| metro-real | V1 (spatial GiST + temporal GiST) | 48.12 / 187.33 | 269.17 / 1237.57 | Index Scan (`idx_trips_route_geog`) | 1.125 | 7.0 |
| metro-real | V1 indexes, query without the constant pre-filter (row radius only) | 16.72 / 84.65 | 146.33 / 774.32 | Bitmap Index Scan (`idx_trips_departure_window`) | 1.067 | 7.0 |
| metro-real | spatial GiST only (no temporal) | 49.77 / 204.56 | 236.53 / 1218.66 | Index Scan (`idx_trips_route_geog`) | 0.984 | 3.9 |
| metro-real | spatial GiST only, query without the constant pre-filter | 16.78 / 86.24 | 360.81 / 792.15 | Seq Scan | 0.994 | 3.9 |
| metro-real | no spatial GiST (temporal only) | 190.09 / 494.62 | 252.91 / 1325.40 | Index Scan (`idx_trips_departure_window`) | 0.807 | 3.2 |
| metro-real | no GiST at all | 282.11 / 642.43 | 429.69 / 1156.58 | Seq Scan | 0.813 | 0.0 |
| metro-real | V1 + composite GiST (window, geography) | 44.72 / 221.08 | 220.95 / 1180.36 | Index Scan (`bx_trips`) | 1.294 | 13.5 |
| metro | V2 as shipped (reach boxes) | 11.94 / 15.77 | 19.07 / 45.63 | Bitmap Index Scan (`idx_trip_reach`) | 0.684 | 12.5 |
| metro | V1 (spatial GiST + temporal GiST) | 17.21 / 25.78 | 17.96 / 20.56 | Index Scan (`idx_trips_route_geog`) | 0.453 | 6.7 |
| metro | V1 indexes, query without the constant pre-filter (row radius only) | 7.01 / 13.80 | 3.00 / 5.15 | Index Scan (`idx_trips_departure_window`) | 0.470 | 6.8 |
| metro | spatial GiST only (no temporal) | 8.99 / 15.20 | 17.40 / 21.19 | Index Scan (`idx_trips_route_geog`) | 0.401 | 3.9 |
| metro | spatial GiST only, query without the constant pre-filter | 10.91 / 19.29 | 166.56 / 186.20 | Seq Scan | 0.371 | 3.9 |
| metro | no spatial GiST (temporal only) | 3.14 / 4.94 | 3.73 / 6.91 | Index Scan (`idx_trips_departure_window`) | 0.369 | 2.9 |
| metro | no GiST at all | 170.47 / 181.10 | 721.83 / 743.61 | Seq Scan | 0.341 | 0.0 |
| metro | V1 + composite GiST (window, geography) | 1.96 / 3.29 | 3.16 / 6.27 | Index Scan (`bx_trips`) | 0.441 | 13.3 |
| national | V2 as shipped (reach boxes) | 0.19 / 0.24 | 0.33 / 0.47 | Bitmap Index Scan (`idx_trip_reach`) | 0.606 | 10.7 |
| national | V1 (spatial GiST + temporal GiST) | 0.18 / 0.27 | 0.18 / 0.22 | Index Scan (`idx_trips_route_geog`) | 0.413 | 5.9 |
| national | V1 indexes, query without the constant pre-filter (row radius only) | 0.25 / 0.31 | 1.71 / 1.94 | Index Scan (`idx_trips_departure_window`) | 0.417 | 5.9 |
| national | spatial GiST only (no temporal) | 0.18 / 0.22 | 0.18 / 0.21 | Index Scan (`idx_trips_route_geog`) | 0.366 | 3.3 |
| national | spatial GiST only, query without the constant pre-filter | 0.24 / 0.31 | 160.50 / 196.62 | Seq Scan | 0.364 | 3.3 |
| national | no spatial GiST (temporal only) | 1.65 / 1.79 | 1.63 / 1.84 | Index Scan (`idx_trips_departure_window`) | 0.367 | 2.7 |
| national | no GiST at all | 869.54 / 893.39 | 694.85 / 718.35 | Seq Scan | 0.309 | 0.0 |
| national | V1 + composite GiST (window, geography) | 0.33 / 0.40 | 0.32 / 0.35 | Index Scan (`bx_trips`) | 0.414 | 11.6 |

<sub>GitHub-hosted runner (`ubuntu-latest`, AMD EPYC 9V74, 2 vCPUs, 7.7 GB),
`postgis/postgis:16-3.4-alpine` under Testcontainers, default PostgreSQL configuration,
commit `0bf8b39`. Absolute numbers move between runs and runner models; the ratios and
the access paths are what matter.</sub>

**Reading the table**

1. **On real routes, the reach boxes make the search by demand ten times faster at the
   median and five times at the 95th percentile** (27 ms against 269 ms; 237 ms against
   1,238 ms). For the first anchor, V1 read 21,060 polylines through the route index and
   discarded every one; V2 read 8 trips by primary key.
2. **A 20 km box is not a filter in a city, whichever index applies it.** On `metro-real`
   the V1 variants with a spatial index, a temporal index or the composite of both all
   land between 220 and 270 ms. They return the same thousands of 10 kB rows.
3. **The synthetic corridors pointed at the wrong fix.** On `metro` the composite GiST is
   the best plan by a wide margin, and it was the follow-up ADR 002 first proposed. Those
   routes have four vertices and trips spread evenly in time; the real ones have neither
   property, and there the composite index gains a fifth at the median and nothing at p95.
4. **The boxes cost a write and do nothing for short routes.** Publishing a trip goes
   from 1.1 ms to 2.7 ms on a real route. On `metro` and `national` every route is a
   single piece, so V2 is level with V1 at the median and a little behind at p95.
5. **GiST indexes still make the difference between O(n) and interactive.** With none,
   the search by demand is a `Seq Scan` over 50,000 polylines: 0.4 to 0.7 s.
6. **V2 does not touch `BY_TRIP`**, about 50 ms on real routes. The two variants without
   the constant pre-filter are three times faster there (17 ms). From the trip's side the
   radius is known before the scan, so the constant only widens the search to 20 km. It
   is the open item for the search from the trip.

[ADR 005](docs/adr/005-reach-boxes-for-the-demand-side.md) has the decision and its limits.

---

## Configuration

| Property / env var | Default | Meaning |
|---|---|---|
| `corridor.routing.provider` / `CORRIDOR_ROUTING_PROVIDER` | `deterministic` | `deterministic` or `osrm` |
| `corridor.routing.osrm.base-url` / `CORRIDOR_ROUTING_OSRM_BASE_URL` | `http://localhost:5000` | OSRM endpoint |
| `corridor.routing.osrm.timeout` | `5s` | Connect + read timeout |
| `corridor.reach.purge-interval` / `CORRIDOR_REACH_PURGE_INTERVAL` | `15m` | How often reach boxes of departed trips are deleted |
| `corridor.seed.endpoint-enabled` / `CORRIDOR_SEED_ENDPOINT_ENABLED` | `true` | Expose `POST /api/v1/admin/seed` |
| `corridor.seed.on-startup` / `CORRIDOR_SEED_ON_STARTUP` | `false` | Seed once into an empty DB at boot |
| `corridor.seed.trips` / `.demands` | `50000` | Rows for the startup seed |
| `DB_URL`, `DB_USER`, `DB_PASSWORD`, `DB_POOL_SIZE` | local `corridor` DB | Datasource |

The default `corridor`/`corridor` credentials in `docker-compose.yml`, `application.yml` and the
test container are **local development credentials only**. Any shared or deployed environment
must supply its own through `DB_URL`, `DB_USER` and `DB_PASSWORD`.

---

## Scope

This repository is the spatial matching core only. **Deliberately out of scope:** pricing,
payments, identity/authentication (actor ids are plain request fields), notifications,
and any region-specific regulation. Those concerns belong to the product around the
engine, and leaving them out keeps the core legible and reusable.

Known simplifications, each a reasonable next step:

* Proposals do not reserve capacity; only `ACCEPTED` matches occupy segments.
* Detour is the geodesic distance from the polyline, not the extra driving time a
  re-route would cost. A routed detour check would run on the (small) candidate set.
* `seed` is a benchmark tool; disable its endpoint in any shared environment.

---

## Architecture Decision Records

| ADR | Decision |
|---|---|
| [001](docs/adr/001-jdbctemplate-over-jpa.md) | `JdbcTemplate` + native SQL over JPA/Hibernate |
| [002](docs/adr/002-dual-stdwithin-gist-indexing.md) | Dual `ST_DWithin` with a constant ceiling, functional GiST on `::geography` |
| [003](docs/adr/003-polymorphic-passenger-parcel-domain.md) | One engine, one table, a sealed `Load` for passengers and parcels |
| [004](docs/adr/004-polyline-routing-and-direction-invariants.md) | Full-resolution polylines behind a `Router`; direction as a database invariant |
| [005](docs/adr/005-reach-boxes-for-the-demand-side.md) | Reach boxes: the per-trip radius stored in the index, for the search by demand |

## License

[Apache License 2.0](LICENSE)
