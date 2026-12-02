package dev.corridormatcher.matching;

import static org.assertj.core.api.Assertions.assertThat;

import dev.corridormatcher.IntegrationTest;
import dev.corridormatcher.trips.Trip;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The reach boxes of V2 (ADR 005) are a pre-filter in front of the predicate.
 * A pre-filter has one way to be wrong that no other test would notice: holding
 * back a trip the predicate would have accepted. Results would simply be
 * shorter. So the search by demand is compared, demand by demand, with the same
 * predicate run with no pre-filter at all.
 */
class TripReachIT extends IntegrationTest {

    @Autowired
    TripReachRetention retention;

    private static final String IDS = "SELECT trip_id FROM (%s) q ORDER BY trip_id";

    /**
     * Routes the boxes find hard: two to four vertices with edges of up to 40 km
     * (a long geodesic edge bows away from its chord), any heading, radii from
     * 200 m to the ceiling.
     */
    private static final String AWKWARD_TRIPS = """
            INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                               departure_window, detour_radius_m, seats_total)
            SELECT gen_random_uuid(),
                   ST_MakeLine(ARRAY(
                       SELECT ST_SetSRID(ST_MakePoint(151.0 + sum(dx) OVER (ORDER BY k),
                                                      -33.8 + sum(dy) OVER (ORDER BY k)), 4326)
                         FROM (SELECT k, (random() - 0.5) * 0.8 * (n * 0 + 1) AS dx, (random() - 0.5) * 0.7 AS dy
                                 FROM generate_series(1, 2 + (n %% 3)) k) steps)),
                   10000, 900,
                   tstzrange(now() + interval '1 day', now() + interval '2 days'),
                   200 + floor(random() * 19801)::int, 3
              FROM generate_series(1, ?) n
            """.replace("%%", "%");

    /** Both ends dropped at 97 % to 103 % of the radius from the route, on either side. */
    private static final String DEMANDS_ON_THE_EDGE = """
            INSERT INTO demands (requester_id, type, origin_point, destination_point, time_window, seats_needed)
            SELECT gen_random_uuid(), 'PASSENGER',
                   ST_Project(ST_LineInterpolatePoint(t.route_geom, f.a)::geography,
                              t.detour_radius_m * (0.97 + random() * 0.06), random() * 2 * pi())::geometry,
                   ST_Project(ST_LineInterpolatePoint(t.route_geom, f.b)::geography,
                              t.detour_radius_m * (0.97 + random() * 0.06), random() * 2 * pi())::geometry,
                   tstzrange(now() + interval '1 day', now() + interval '2 days'), 1
              FROM trips t
             CROSS JOIN generate_series(1, ?) n
             CROSS JOIN LATERAL (SELECT random() * 0.5 + n * 0 + length(t.id::text) * 0 AS a,
                                        0.5 + random() * 0.5 AS b) f
            """;

    private static final String DEMANDS_ANYWHERE = """
            INSERT INTO demands (requester_id, type, origin_point, destination_point, time_window, seats_needed)
            SELECT gen_random_uuid(), 'PASSENGER',
                   ST_SetSRID(ST_MakePoint(150.2 + random() * 1.6, -34.5 + random() * 1.4), 4326),
                   ST_SetSRID(ST_MakePoint(150.2 + random() * 1.6, -34.5 + random() * 1.4), 4326),
                   tstzrange(now() + interval '1 day', now() + interval '2 days'), 1
              FROM generate_series(1, ?)
            """;

    @Test
    @DisplayName("the pre-filter never holds back a trip the predicate accepts")
    void preFilterIsLossless() {
        jdbc.queryForObject("SELECT setseed(0.42)::text", String.class);
        jdbc.update(AWKWARD_TRIPS, 150);
        jdbc.update(DEMANDS_ON_THE_EDGE, 6);
        jdbc.update(DEMANDS_ANYWHERE, 600);

        int matches = 0;
        for (UUID demand : jdbc.queryForList("SELECT id FROM demands", UUID.class)) {
            List<UUID> reference = jdbc.queryForList(
                    IDS.formatted(MatchingSql.BY_DEMAND_PREDICATE_ALONE), UUID.class, demand);
            List<UUID> shipped = jdbc.queryForList(IDS.formatted(MatchingSql.BY_DEMAND), UUID.class, demand);
            assertThat(shipped).as("trips for demand %s", demand).isEqualTo(reference);
            matches += reference.size();
        }
        // Otherwise two empty answers would agree and prove nothing.
        assertThat(matches).as("matches the comparison ran over").isGreaterThan(500);
    }

    @Test
    @DisplayName("a route of n edges gets one box per 128 edges, in order")
    void oneBoxPerPiece() {
        Trip trip = aTrip().publish();
        int edges = jdbc.queryForObject("SELECT ST_NPoints(route_geom) - 1 FROM trips WHERE id = ?",
                Integer.class, trip.id());

        List<Integer> seqs = jdbc.queryForList("SELECT seq FROM trip_reach WHERE trip_id = ? ORDER BY seq",
                Integer.class, trip.id());

        assertThat(seqs).hasSize((edges + 127) / 128);
        assertThat(seqs.getFirst()).isZero();
        assertThat(seqs.getLast()).isEqualTo(seqs.size() - 1);
    }

    @Test
    @DisplayName("the database keeps the boxes in step with the trip")
    void boxesFollowTheTrip() {
        Trip trip = aTrip().radius(1_000).publish();
        String height = "SELECT max(height(reach)) FROM trip_reach WHERE trip_id = ?";
        double narrow = jdbc.queryForObject(height, Double.class, trip.id());

        jdbc.update("UPDATE trips SET detour_radius_m = 9000 WHERE id = ?", trip.id());
        assertThat(jdbc.queryForObject(height, Double.class, trip.id()))
                .as("a wider radius is a taller box").isGreaterThan(narrow + 0.1);

        jdbc.update("UPDATE trips SET departure_window = tstzrange(now() + interval '5 days', "
                + "now() + interval '6 days') WHERE id = ?", trip.id());
        assertThat(jdbc.queryForObject("""
                SELECT bool_and(r.departure_window = t.departure_window)
                  FROM trip_reach r JOIN trips t ON t.id = r.trip_id WHERE t.id = ?
                """, Boolean.class, trip.id())).isTrue();

        jdbc.update("UPDATE trips SET status = 'CANCELLED' WHERE id = ?", trip.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trip_reach WHERE trip_id = ?",
                Integer.class, trip.id())).as("only published trips have boxes").isZero();

        jdbc.update("UPDATE trips SET status = 'PUBLISHED' WHERE id = ?", trip.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trip_reach WHERE trip_id = ?",
                Integer.class, trip.id())).isPositive();

        jdbc.update("DELETE FROM trips WHERE id = ?", trip.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trip_reach", Integer.class)).isZero();
    }

    @Test
    @DisplayName("the purge drops the boxes of trips whose window has ended, and only those")
    void expiredBoxesArePurged() {
        Trip upcoming = aTrip().publish();
        Trip departed = aTrip().publish();
        jdbc.update("UPDATE trips SET departure_window = tstzrange(now() - interval '3 hours', "
                + "now() - interval '1 hour') WHERE id = ?", departed.id());
        String boxes = "SELECT count(*) FROM trip_reach WHERE trip_id = ?";
        assertThat(jdbc.queryForObject(boxes, Integer.class, departed.id())).isPositive();

        assertThat(retention.purgeExpired()).isPositive();

        assertThat(jdbc.queryForObject(boxes, Integer.class, departed.id())).isZero();
        assertThat(jdbc.queryForObject(boxes, Integer.class, upcoming.id())).isPositive();
        assertThat(jdbc.queryForObject("SELECT status FROM trips WHERE id = ?", String.class, departed.id()))
                .as("the trip itself is history and stays").isEqualTo("PUBLISHED");
        assertThat(retention.purgeExpired()).isZero();
    }
}
