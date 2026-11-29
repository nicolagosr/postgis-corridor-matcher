package dev.corridormatcher.matching;

import dev.corridormatcher.shared.SpatialLimits;

/**
 * The matching predicate, defined exactly once.
 *
 * <p>Four queries are assembled from these fragments: candidates for a trip,
 * trips for a demand, a single (trip, demand) pair, and demand along a trip that
 * does not exist yet. Keeping one copy is not tidiness, it is correctness: "does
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

    /** From the requester's side: least total detour first; id breaks ties. */
    static final String BY_DEMAND = SELECT_CANDIDATE + FROM_PERSISTED_TRIP + PREDICATES + """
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
