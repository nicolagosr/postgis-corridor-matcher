package dev.corridormatcher.matching;

import dev.corridormatcher.shared.SpatialLimits;

/**
 * The matching predicate, defined exactly once.
 *
 * <p>Four queries are assembled from these fragments: candidates for a trip,
 * trips for a demand, a single (trip, demand) pair, and demand along a trip that
 * does not exist yet. The search by demand first narrows the trips with
 * {@link #REACHABLE_TRIPS}; the predicate that decides is still this one. Keeping one copy is not tidiness, it is correctness: "does
 * this trip serve this demand?" must have one answer regardless of which side
 * asks. {@code MatchingEngineIT} proves the symmetry, and {@code QueryPlanIT}
 * explains the very same strings, never a hand-written copy.
 */
final class MatchingSql {

    private MatchingSql() {
    }

    static final String SELECT_CANDIDATE = """
            SELECT t.id                    AS trip_id,
                   d.id                    AS demand_id,
                   d.type                  AS demand_type,
                   calc.pickup_detour_m,
                   calc.dropoff_detour_m,
                   calc.pickup_fraction,
                   calc.dropoff_fraction
            """;

    static final String FROM_PERSISTED_TRIP = """
              FROM trips t
            """;

    /**
     * A trip built from bind parameters, never persisted. Nine placeholders in
     * order: driver, route WKT, window from, window to, detour radius, seats,
     * parcel volume, parcel weight, accepts fragile.
     *
     * <p>It exposes the same columns as {@code trips}, with status fixed to
     * PUBLISHED (a prospective trip is by definition one that would be published),
     * so {@link #PREDICATES} applies verbatim and inverse demand can never drift
     * from what the engine would match once the trip is real.
     */
    static final String FROM_PROSPECTIVE_TRIP = """
              FROM (SELECT NULL::uuid                                      AS id,
                           ?::uuid                                         AS driver_id,
                           ST_GeomFromText(?, 4326)                        AS route_geom,
                           tstzrange(?::timestamptz, ?::timestamptz, '[)') AS departure_window,
                           ?::int                                          AS detour_radius_m,
                           ?::int                                          AS seats_total,
                           ?::int                                          AS parcel_volume_l,
                           ?::numeric                                      AS parcel_weight_kg,
                           ?::boolean                                      AS accepts_fragile,
                           'PUBLISHED'::text                               AS status) t
            """;

    /*
     * Cheap, index-friendly filters live in the JOIN; derived metrics are computed
     * once in the LATERAL and the direction check is applied to them.
     *
     * Every distance predicate casts to geography. In SRID 4326 without the cast,
     * ST_DWithin interprets 5000 as DEGREES — i.e. it matches the whole planet.
     */
    static final String PREDICATES = ("""
              -- The one definition of "still servable" (OPEN, not expired, not
              -- committed). Inverse-demand discovery reads the same view.
              JOIN available_demands d
                ON t.departure_window && d.time_window
               -- Nobody matches their own demand.
               AND t.driver_id <> d.requester_id
               -- (1) Constant pre-filter. A GiST index needs the search-box
               -- expansion distance before the scan; a per-row column cannot give
               -- it. The CHECK detour_radius_within_ceiling guarantees no trip
               -- exceeds this constant, so this never drops a true match.
               AND ST_DWithin(t.route_geom::geography, d.origin_point::geography, %1$d)
               AND ST_DWithin(t.route_geom::geography, d.destination_point::geography, %1$d)
               -- (2) The real, per-trip radius, evaluated only on survivors.
               AND ST_DWithin(t.route_geom::geography, d.origin_point::geography, t.detour_radius_m)
               AND ST_DWithin(t.route_geom::geography, d.destination_point::geography, t.detour_radius_m)
               -- Capacity of the EMPTY vehicle: an upper bound. Per-segment
               -- occupancy against already accepted matches is enforced at
               -- acceptance time, under the trip lock (MatchService).
               -- A trip without parcel capacity has NULLs here; NULL >= x is NULL,
               -- which rejects the row exactly like FALSE.
               AND (
                    (d.type = 'PASSENGER'
                     AND t.seats_total >= d.seats_needed)
                 OR (d.type = 'PARCEL'
                     AND t.parcel_volume_l  >= d.parcel_volume_l
                     AND t.parcel_weight_kg >= d.parcel_weight_kg
                     AND (t.accepts_fragile OR NOT d.parcel_is_fragile))
                   )
              CROSS JOIN LATERAL (
                   SELECT round(ST_Distance(t.route_geom::geography,
                                            d.origin_point::geography))::int      AS pickup_detour_m,
                          round(ST_Distance(t.route_geom::geography,
                                            d.destination_point::geography))::int AS dropoff_detour_m,
                          -- Linear referencing needs GEOMETRY: ST_LineLocatePoint
                          -- has no geography variant. Fractions are in [0, 1].
                          ST_LineLocatePoint(t.route_geom, d.origin_point)        AS pickup_fraction,
                          ST_LineLocatePoint(t.route_geom, d.destination_point)   AS dropoff_fraction
              ) AS calc
             -- Direction of travel: picked up before dropped off. Without this a
             -- southbound trip "serves" a northbound demand on the same road.
             WHERE calc.pickup_fraction < calc.dropoff_fraction
               AND t.status = 'PUBLISHED'
               AND upper(t.departure_window) > now()
            """).formatted(SpatialLimits.MAX_DETOUR_RADIUS_M);

    /** From the driver's side: in pickup order along the route; id breaks ties. */
    static final String BY_TRIP = SELECT_CANDIDATE + FROM_PERSISTED_TRIP + PREDICATES + """
               AND t.id = ?
             ORDER BY calc.pickup_fraction, calc.dropoff_fraction, d.id
            """;

    /**
     * The trips whose reach boxes (V2, ADR 005) contain both ends of one demand
     * while the windows overlap, and whose first pickup box is not after their
     * last drop-off box. One placeholder: the demand.
     *
     * <p>This is a pre-filter and never a verdict. It may let through a trip the
     * predicate then rejects; it must never hold back one the predicate would
     * accept, which {@code TripReachIT} checks against {@link #BY_DEMAND_PREDICATE_ALONE}.
     * The CTEs are MATERIALIZED on purpose: each is small, and inlined into the
     * predicate they turn into a join the planner estimates badly.
     */
    static final String REACHABLE_TRIPS = """
            WITH asked AS MATERIALIZED (
                SELECT id, time_window,
                       box(point(ST_X(origin_point), ST_Y(origin_point)))           AS origin,
                       box(point(ST_X(destination_point), ST_Y(destination_point))) AS destination
                  FROM demands
                 WHERE id = ?
            ), pickup AS MATERIALIZED (
                SELECT r.trip_id, min(r.seq) AS first_seq
                  FROM asked
                  JOIN trip_reach r ON r.reach && asked.origin
                                   AND r.departure_window && asked.time_window
                 GROUP BY r.trip_id
            ), dropoff AS MATERIALIZED (
                SELECT r.trip_id, max(r.seq) AS last_seq
                  FROM asked
                  JOIN trip_reach r ON r.reach && asked.destination
                                   AND r.departure_window && asked.time_window
                 GROUP BY r.trip_id
            ), reachable AS MATERIALIZED (
                SELECT pickup.trip_id
                  FROM pickup
                  JOIN dropoff USING (trip_id)
                 WHERE pickup.first_seq <= dropoff.last_seq
            ), reachable_trips AS MATERIALIZED (
                -- Read by primary key, here and nowhere else. Joined straight into
                -- the predicate, the planner goes back to the route index and its
                -- 20 km box, which the constant pre-filter makes look cheap.
                SELECT t.*
                  FROM reachable
                  JOIN trips t ON t.id = reachable.trip_id
            )
            """;

    static final String FROM_REACHABLE_TRIP = """
              FROM reachable_trips t
            """;

    /** From the requester's side: least total detour first; id breaks ties. */
    static final String BY_DEMAND = REACHABLE_TRIPS + SELECT_CANDIDATE + FROM_REACHABLE_TRIP + PREDICATES + """
               AND d.id = (SELECT id FROM asked)
             ORDER BY calc.pickup_detour_m + calc.dropoff_detour_m, t.id
            """;

    /**
     * {@link #BY_DEMAND} as V1 shipped it: the predicate with no pre-filter,
     * entering {@code trips} through the route index and the constant ceiling.
     * Not used by the engine. It is the reference the pre-filter is checked
     * against, and the baseline the benchmark measures it against.
     */
    static final String BY_DEMAND_PREDICATE_ALONE = SELECT_CANDIDATE + FROM_PERSISTED_TRIP + PREDICATES + """
               AND d.id = ?
             ORDER BY calc.pickup_detour_m + calc.dropoff_detour_m, t.id
            """;

    /** One pair. Used to validate a proposal with the exact same rules. */
    static final String BY_PAIR = SELECT_CANDIDATE + FROM_PERSISTED_TRIP + PREDICATES + """
               AND t.id = ?
               AND d.id = ?
            """;

    /** Inverse demand: who is waiting along a route nobody has published yet. */
    static final String PROSPECTIVE_TRIP = SELECT_CANDIDATE + FROM_PROSPECTIVE_TRIP + PREDICATES + """
             ORDER BY calc.pickup_fraction, calc.dropoff_fraction, d.id
            """;
}
