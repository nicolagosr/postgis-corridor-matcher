package dev.corridormatcher.seed;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Generates realistic-shaped synthetic load for benchmarks: trips and demands
 * clustered along six arterial corridors in Sydney and Melbourne, in both
 * directions, with GPS-like jitter so a share of demand falls outside any detour
 * radius. Fully set-based (one INSERT ... SELECT generate_series per table), so
 * 50k + 50k rows load in seconds, and reproducible through {@code setseed}.
 *
 * <p>The corridor shapes are coarse approximations drawn by hand for synthetic
 * data; they are not derived from any proprietary dataset.
 */
@Component
public class SyntheticCorridorSeeder {

    private static final Logger log = LoggerFactory.getLogger(SyntheticCorridorSeeder.class);

    /** (lon lat) vertices, CBD-bound. Direction is randomised per row. */
    private static final String CORRIDORS = """
            corridors(cid, geom) AS (VALUES
              -- Sydney: Parramatta -> CBD (Parramatta Rd / M4)
              (1, ST_GeomFromText('LINESTRING(151.0036 -33.8150,151.0800 -33.8530,151.1500 -33.8780,151.2070 -33.8700)', 4326)),
              -- Sydney: Hornsby -> CBD (Pacific Hwy)
              (2, ST_GeomFromText('LINESTRING(151.0990 -33.7030,151.1500 -33.7800,151.1830 -33.8300,151.2070 -33.8650)', 4326)),
              -- Sydney: Liverpool -> CBD (Hume Hwy)
              (3, ST_GeomFromText('LINESTRING(150.9230 -33.9200,151.0300 -33.9000,151.1300 -33.8900,151.2050 -33.8800)', 4326)),
              -- Melbourne: Dandenong -> CBD (Princes Hwy / Monash)
              (4, ST_GeomFromText('LINESTRING(145.2150 -37.9870,145.1200 -37.9100,145.0300 -37.8500,144.9630 -37.8140)', 4326)),
              -- Melbourne: Werribee -> CBD (Princes Fwy West)
              (5, ST_GeomFromText('LINESTRING(144.6600 -37.9000,144.8000 -37.8500,144.9000 -37.8000,144.9630 -37.8140)', 4326)),
              -- Melbourne: Box Hill -> CBD (Whitehorse Rd)
              (6, ST_GeomFromText('LINESTRING(145.1220 -37.8190,145.0500 -37.8150,144.9900 -37.8130,144.9630 -37.8140)', 4326))
            )
            """;

    private static final String INSERT_TRIPS = "WITH " + CORRIDORS + """
            INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                               departure_window, detour_radius_m, seats_total,
                               parcel_volume_l, parcel_weight_kg, accepts_fragile)
            SELECT gen_random_uuid(),
                   r.geom,
                   GREATEST(1, round(ST_Length(r.geom::geography)))::int,
                   round(ST_Length(r.geom::geography) / 11.1)::int,
                   tstzrange(r.departs, r.departs + r.span, '[)'),
                   r.radius,
                   CASE WHEN r.vol IS NULL AND r.seats = 0 THEN 1 ELSE r.seats END,
                   r.vol,
                   CASE WHEN r.vol IS NULL THEN NULL ELSE r.kg END,
                   r.vol IS NOT NULL AND r.fragile
              FROM (
                SELECT CASE WHEN s.reversed
                            THEN ST_Reverse(ST_Translate(ST_LineSubstring(c.geom, s.a, s.b), s.dx, s.dy))
                            ELSE ST_Translate(ST_LineSubstring(c.geom, s.a, s.b), s.dx, s.dy)
                       END AS geom,
                       s.departs, s.span, s.radius, s.seats, s.vol, s.kg, s.fragile
                  FROM (
                    -- Volatile functions in a target list are evaluated per row and
                    -- prevent the subquery from being flattened.
                    SELECT n,
                           1 + floor(random() * 6)::int                        AS cid,
                           x.a,
                           LEAST(1.0, x.a + 0.3 + random() * 0.5)              AS b,
                           random() < 0.5                                      AS reversed,
                           (random() - 0.5) * 0.006                            AS dx,
                           (random() - 0.5) * 0.006                            AS dy,
                           date_trunc('hour', now()) + interval '1 hour'
                             + random() * interval '7 days'                    AS departs,
                           interval '30 minutes' + random() * interval '2 hours' AS span,
                           1000 + floor(random() * 7000)::int                  AS radius,
                           floor(random() * 5)::int                            AS seats,
                           CASE WHEN random() < 0.4
                                THEN 50 + floor(random() * 350)::int END       AS vol,
                           round((10 + random() * 140)::numeric, 2)            AS kg,
                           random() < 0.3                                      AS fragile
                      FROM generate_series(1, ?) AS n
                     CROSS JOIN LATERAL (SELECT n * 0 + random() * 0.6 AS a) x
                  ) s
                  JOIN corridors c ON c.cid = s.cid
              ) r
            """;

    private static final String INSERT_DEMANDS = "WITH " + CORRIDORS + """
            INSERT INTO demands (requester_id, type, origin_point, destination_point, time_window,
                                 seats_needed, parcel_volume_l, parcel_weight_kg, parcel_is_fragile)
            SELECT gen_random_uuid(),
                   CASE WHEN s.passenger THEN 'PASSENGER' ELSE 'PARCEL' END,
                   ST_Translate(ST_LineInterpolatePoint(c.geom,
                                CASE WHEN s.reversed THEN s.f2 ELSE s.f1 END), s.ox, s.oy),
                   ST_Translate(ST_LineInterpolatePoint(c.geom,
                                CASE WHEN s.reversed THEN s.f1 ELSE s.f2 END), s.tx, s.ty),
                   tstzrange(s.starts, s.starts + s.span, '[)'),
                   CASE WHEN s.passenger THEN s.seats END,
                   CASE WHEN s.passenger THEN NULL ELSE s.vol END,
                   CASE WHEN s.passenger THEN NULL ELSE s.kg END,
                   CASE WHEN s.passenger THEN NULL ELSE s.fragile END
              FROM (
                SELECT n,
                       1 + floor(random() * 6)::int                            AS cid,
                       x.f1,
                       LEAST(1.0, x.f1 + 0.1 + random() * 0.5)                 AS f2,
                       random() < 0.5                                          AS reversed,
                       (random() - 0.5) * 0.04                                 AS ox,
                       (random() - 0.5) * 0.04                                 AS oy,
                       (random() - 0.5) * 0.04                                 AS tx,
                       (random() - 0.5) * 0.04                                 AS ty,
                       random() < 0.7                                          AS passenger,
                       1 + floor(random() * 3)::int                            AS seats,
                       5 + floor(random() * 75)::int                           AS vol,
                       round((1 + random() * 29)::numeric, 2)                  AS kg,
                       random() < 0.2                                          AS fragile,
                       date_trunc('hour', now()) + interval '1 hour'
                         + random() * interval '7 days'                        AS starts,
                       interval '1 hour' + random() * interval '3 hours'       AS span
                  FROM generate_series(1, ?) AS n
                 CROSS JOIN LATERAL (SELECT n * 0 + random() * 0.85 AS f1) x
              ) s
              JOIN corridors c ON c.cid = s.cid
            """;

    private final JdbcTemplate jdbc;

    SyntheticCorridorSeeder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public SeedReport seed(int trips, int demands, long randomSeed) {
        long started = System.nanoTime();
        // setseed is per session; @Transactional pins every statement below to
        // one connection, so the sequence of random() values is reproducible.
        double seed = (Math.floorMod(randomSeed, 2_000_001L) - 1_000_000L) / 1_000_000.0;
        jdbc.queryForObject("SELECT setseed(?)::text", String.class, seed);
        int insertedTrips = trips == 0 ? 0 : jdbc.update(INSERT_TRIPS, trips);
        int insertedDemands = demands == 0 ? 0 : jdbc.update(INSERT_DEMANDS, demands);
        // Fresh statistics, or the planner keeps believing the tables are empty.
        jdbc.execute("ANALYZE trips");
        jdbc.execute("ANALYZE trip_reach");
        jdbc.execute("ANALYZE demands");
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        log.info(String.format(Locale.ROOT, "Seeded %d trips and %d demands in %d ms",
                insertedTrips, insertedDemands, elapsed));
        return new SeedReport(insertedTrips, insertedDemands, elapsed);
    }
}
