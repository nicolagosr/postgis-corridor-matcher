-- =============================================================================
-- postgis-corridor-matcher — initial schema
--
-- Flyway is the single owner of this schema. No other runtime creates, alters
-- or drops objects here. Every integrity rule the matching engine relies on is
-- enforced by the database, not only by Java, so a bug in the service layer
-- cannot persist a state the engine would misinterpret.
-- =============================================================================

CREATE EXTENSION IF NOT EXISTS postgis;

-- -----------------------------------------------------------------------------
-- TRIPS — a driver's offer: a full road polyline plus a departure window.
-- -----------------------------------------------------------------------------
CREATE TABLE trips (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    driver_id           UUID NOT NULL,

    -- The full polyline returned by the router. GEOMETRY, not GEOGRAPHY:
    -- ST_LineLocatePoint (direction of travel) only accepts geometry. Metric
    -- distance predicates cast to geography at query time, and the GiST index
    -- below is built on that exact cast expression.
    route_geom          GEOMETRY(LineString, 4326) NOT NULL,
    route_distance_m    INTEGER NOT NULL,
    route_duration_s    INTEGER NOT NULL,

    -- A window, not a timestamp: "I leave between 07:00 and 08:30".
    departure_window    TSTZRANGE NOT NULL,

    -- How far the driver is willing to leave the route to pick up or drop off.
    detour_radius_m     INTEGER NOT NULL DEFAULT 5000,

    -- Polymorphic capacity: one vehicle can carry passengers AND parcels.
    -- NULL parcel capacity means the driver does not carry parcels at all.
    seats_total         SMALLINT NOT NULL DEFAULT 0,
    parcel_volume_l     INTEGER,
    parcel_weight_kg    NUMERIC(7, 2),
    accepts_fragile     BOOLEAN NOT NULL DEFAULT FALSE,

    status              TEXT NOT NULL DEFAULT 'PUBLISHED',
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT trip_status_known
        CHECK (status IN ('PUBLISHED', 'CANCELLED', 'COMPLETED')),
    CONSTRAINT route_is_valid
        CHECK (ST_IsValid(route_geom) AND ST_NPoints(route_geom) >= 2),
    CONSTRAINT route_metrics_positive
        CHECK (route_distance_m > 0 AND route_duration_s >= 0),
    CONSTRAINT departure_window_bounded
        CHECK (NOT isempty(departure_window)
               AND NOT lower_inf(departure_window)
               AND NOT upper_inf(departure_window)),

    -- The constant ceiling is what makes the spatial index usable when the
    -- search is anchored on a demand (see ADR 002). The engine pre-filters with
    -- ST_DWithin(..., 20000) and refines with the per-row radius. That shortcut
    -- is only correct while no row can exceed 20000. QueryPlanIT fails the build
    -- if this number and MatchingEngine.MAX_DETOUR_RADIUS_M ever diverge.
    CONSTRAINT detour_radius_within_ceiling
        CHECK (detour_radius_m > 0 AND detour_radius_m <= 20000),

    CONSTRAINT seats_non_negative
        CHECK (seats_total >= 0),
    -- Volume and weight travel together: half a parcel capacity is meaningless
    -- and would make the capacity predicate silently drop rows via NULL logic.
    CONSTRAINT parcel_capacity_all_or_nothing
        CHECK ((parcel_volume_l IS NULL) = (parcel_weight_kg IS NULL)),
    CONSTRAINT parcel_capacity_positive
        CHECK (parcel_volume_l IS NULL OR (parcel_volume_l > 0 AND parcel_weight_kg > 0)),
    CONSTRAINT trip_carries_something
        CHECK (seats_total > 0 OR parcel_volume_l IS NOT NULL)
);

-- Functional GiST index on the geography cast. The matching predicates are
-- ST_DWithin(route_geom::geography, ...): an index on the raw geometry column
-- would not match that expression and the planner would fall back to Seq Scan.
CREATE INDEX idx_trips_route_geog      ON trips USING GIST ((route_geom::geography));
CREATE INDEX idx_trips_departure_window ON trips USING GIST (departure_window);
-- Partial index: the hot set is published trips; cancelled/completed history
-- grows forever and must not bloat the lookup.
CREATE INDEX idx_trips_published       ON trips (lower(departure_window))
    WHERE status = 'PUBLISHED';

-- -----------------------------------------------------------------------------
-- DEMANDS — a passenger seat or a parcel that needs to travel A -> B.
-- An OPEN demand without a match is inventory, not an error: it powers the
-- inverse-demand query ("how many people want this route on Friday?").
-- -----------------------------------------------------------------------------
CREATE TABLE demands (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    requester_id        UUID NOT NULL,

    type                TEXT NOT NULL,

    origin_point        GEOMETRY(Point, 4326) NOT NULL,
    destination_point   GEOMETRY(Point, 4326) NOT NULL,

    time_window         TSTZRANGE NOT NULL,

    -- PASSENGER load
    seats_needed        SMALLINT,
    -- PARCEL load
    parcel_volume_l     INTEGER,
    parcel_weight_kg    NUMERIC(7, 2),
    parcel_is_fragile   BOOLEAN,

    status              TEXT NOT NULL DEFAULT 'OPEN',
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT demand_type_known
        CHECK (type IN ('PASSENGER', 'PARCEL')),
    CONSTRAINT demand_status_known
        CHECK (status IN ('OPEN', 'WITHDRAWN', 'EXPIRED')),
    CONSTRAINT time_window_bounded
        CHECK (NOT isempty(time_window)
               AND NOT lower_inf(time_window)
               AND NOT upper_inf(time_window)),
    CONSTRAINT origin_differs_from_destination
        CHECK (NOT ST_Equals(origin_point, destination_point)),

    -- One table, two load shapes. Exactly one shape is populated, chosen by
    -- type. This is what lets a single engine serve both without a second
    -- definition of "fits" (see ADR 003).
    CONSTRAINT load_matches_type CHECK (
        (type = 'PASSENGER'
            AND seats_needed >= 1
            AND parcel_volume_l IS NULL
            AND parcel_weight_kg IS NULL
            AND parcel_is_fragile IS NULL)
     OR (type = 'PARCEL'
            AND seats_needed IS NULL
            AND parcel_volume_l > 0
            AND parcel_weight_kg > 0
            AND parcel_is_fragile IS NOT NULL)
    )
);

CREATE INDEX idx_demands_origin_geog ON demands USING GIST ((origin_point::geography));
CREATE INDEX idx_demands_dest_geog   ON demands USING GIST ((destination_point::geography));
CREATE INDEX idx_demands_time_window ON demands USING GIST (time_window);
CREATE INDEX idx_demands_open        ON demands (upper(time_window))
    WHERE status = 'OPEN';

-- -----------------------------------------------------------------------------
-- MATCHES — a (trip, demand) pair moving through a small state machine:
--
--   PROPOSED -> ACCEPTED -> COMPLETED | NO_SHOW
--   PROPOSED -> REJECTED | CANCELLED
--   ACCEPTED -> CANCELLED
-- -----------------------------------------------------------------------------
CREATE TABLE matches (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    trip_id             UUID NOT NULL REFERENCES trips (id),
    demand_id           UUID NOT NULL REFERENCES demands (id),

    status              TEXT NOT NULL DEFAULT 'PROPOSED',

    -- Linear position of pickup and drop-off along the trip polyline, in
    -- [0.0, 1.0]. Persisted so per-segment occupancy is a pure SQL function of
    -- this table, without recomputing geometry on every acceptance.
    pickup_fraction     DOUBLE PRECISION NOT NULL,
    dropoff_fraction    DOUBLE PRECISION NOT NULL,
    pickup_detour_m     INTEGER NOT NULL,
    dropoff_detour_m    INTEGER NOT NULL,

    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT match_status_known
        CHECK (status IN ('PROPOSED', 'ACCEPTED', 'REJECTED',
                          'CANCELLED', 'COMPLETED', 'NO_SHOW')),
    CONSTRAINT fractions_in_unit_interval
        CHECK (pickup_fraction >= 0 AND pickup_fraction <= 1
               AND dropoff_fraction >= 0 AND dropoff_fraction <= 1),
    -- The single most important invariant of the domain: you are picked up
    -- before you are dropped off. Without it, a southbound trip "serves" a
    -- northbound demand (see ADR 004).
    CONSTRAINT direction_of_travel
        CHECK (pickup_fraction < dropoff_fraction),
    CONSTRAINT detours_non_negative
        CHECK (pickup_detour_m >= 0 AND dropoff_detour_m >= 0)
);

-- At most one live proposal/acceptance per pair.
CREATE UNIQUE INDEX uq_matches_live_pair ON matches (trip_id, demand_id)
    WHERE status IN ('PROPOSED', 'ACCEPTED');

-- A demand is served at most once, across all trips. This is the backstop for
-- two drivers accepting the same demand concurrently: their trip locks differ,
-- so only the database can arbitrate.
CREATE UNIQUE INDEX uq_matches_demand_committed ON matches (demand_id)
    WHERE status IN ('ACCEPTED', 'COMPLETED', 'NO_SHOW');

-- Occupancy reads accepted matches of one trip on every acceptance.
CREATE INDEX idx_matches_trip_accepted ON matches (trip_id)
    WHERE status = 'ACCEPTED';

-- -----------------------------------------------------------------------------
-- AVAILABLE_DEMANDS — the one definition of "this demand can still be served".
-- Used by every matching query and by inverse-demand discovery, so there is
-- never a second, subtly different notion of availability.
-- -----------------------------------------------------------------------------
CREATE VIEW available_demands AS
SELECT d.*
  FROM demands d
 WHERE d.status = 'OPEN'
   AND upper(d.time_window) > now()
   AND NOT EXISTS (
        SELECT 1
          FROM matches m
         WHERE m.demand_id = d.id
           AND m.status IN ('ACCEPTED', 'COMPLETED', 'NO_SHOW'));
