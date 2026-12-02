package dev.corridormatcher.matching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.corridormatcher.IntegrationTest;
import dev.corridormatcher.demands.Demand;
import dev.corridormatcher.routing.Router;
import dev.corridormatcher.shared.SpatialLimits;
import dev.corridormatcher.trips.Trip;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * The engine must <em>use</em> its spatial indexes, not merely have them.
 *
 * <p>With the handful of rows the other tests insert, PostgreSQL rightly prefers a
 * sequential scan, so an index could be dropped — or a cast removed from a
 * predicate — and every functional test would stay green while production
 * degrades to O(n). This test loads enough volume for the planner to care, runs
 * {@code EXPLAIN (FORMAT JSON)} on the exact SQL strings the engine executes, walks
 * the plan tree, and fails the build on a {@code Seq Scan} over the spatial tables.
 *
 * <p>Asserting on plans is deliberately brittle. If a PostgreSQL upgrade changes
 * the plan, someone must look at it: it may be an improvement, but it is also how
 * a spatial engine silently degrades.
 */
class QueryPlanIT extends IntegrationTest {

    /** Comfortably above the measured Seq Scan / Index Scan crossover (~150 rows). */
    private static final int VOLUME = 5_000;

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    Router router;

    private Trip trip;
    private Demand demand;

    @BeforeEach
    void loadVolume() {
        // Short trips and demands scattered uniformly over continental Australia:
        // almost all of them far from the corridor, which is exactly what the
        // index has to discard without visiting rows.
        jdbc.update("""
                INSERT INTO demands (requester_id, type, origin_point, destination_point,
                                     time_window, seats_needed)
                SELECT gen_random_uuid(), 'PASSENGER',
                       ST_SetSRID(ST_MakePoint(lon, lat), 4326),
                       ST_SetSRID(ST_MakePoint(lon + 0.02, lat + 0.02), 4326),
                       tstzrange(now() + interval '1 day', now() + interval '3 days'), 1
                  FROM (SELECT 115 + random() * 35 AS lon, -40 + random() * 25 AS lat
                          FROM generate_series(1, ?)) p
                """, VOLUME);
        jdbc.update("""
                INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                                   departure_window, seats_total)
                SELECT gen_random_uuid(),
                       ST_MakeLine(ST_SetSRID(ST_MakePoint(lon, lat), 4326),
                                   ST_SetSRID(ST_MakePoint(lon + 0.05, lat + 0.03), 4326)),
                       6000, 600,
                       tstzrange(now() + interval '1 day', now() + interval '3 days'), 3
                  FROM (SELECT 115 + random() * 35 AS lon, -40 + random() * 25 AS lat
                          FROM generate_series(1, ?)) p
                """, VOLUME);

        trip = aTrip().publish();
        demand = aDemand().from(B).to(D).publish();

        // Without fresh statistics the planner still believes the tables are empty.
        jdbc.execute("ANALYZE trips");
        jdbc.execute("ANALYZE trip_reach");
        jdbc.execute("ANALYZE demands");
        jdbc.execute("ANALYZE matches");
    }

    @Test
    @DisplayName("BY_TRIP enters demands through a geography GiST index")
    void byTripUsesDemandIndexes() {
        Plan plan = explain(MatchingSql.BY_TRIP, trip.id());

        plan.assertNoSeqScanOn("demands", "trips");
        plan.assertUsesIndexOn("idx_demands_origin_geog", "idx_demands_dest_geog");
    }

    @Test
    @DisplayName("BY_DEMAND finds its trips through the reach boxes, then reads them by primary key")
    void byDemandEntersThroughReachBoxes() {
        Plan plan = explain(MatchingSql.BY_DEMAND, demand.id());

        plan.assertNoSeqScanOn("demands", "trips", "trip_reach");
        plan.assertUsesIndexOn("idx_trip_reach");
        // The route index and its 20 km box are what V2 exists to avoid.
        assertThat(plan.indexNames()).doesNotContain("idx_trips_route_geog");
    }

    @Test
    @DisplayName("the predicate alone still enters trips through the route geography GiST index")
    void byDemandUsesRouteIndex() {
        Plan plan = explain(MatchingSql.BY_DEMAND_PREDICATE_ALONE, demand.id());

        plan.assertNoSeqScanOn("demands", "trips");
        plan.assertUsesIndexOn("idx_trips_route_geog");
    }

    @Test
    @DisplayName("PROSPECTIVE_TRIP (inverse demand) enters demands through a geography GiST index")
    void prospectiveUsesDemandIndexes() {
        TripBuilder prospective = aTrip();
        ProspectiveTrip p = ProspectiveTrip.of(prospective.draft(), router.route(prospective.draft().waypoints()));
        Plan plan = explain(MatchingSql.PROSPECTIVE_TRIP, JdbcMatchingEngine.prospectiveArgs(p));

        plan.assertNoSeqScanOn("demands");
        plan.assertUsesIndexOn("idx_demands_origin_geog", "idx_demands_dest_geog");
    }

    @Test
    @DisplayName("negative control: without the constant pre-filter the route index is unusable")
    void withoutTheCeilingTheIndexIsLost() {
        // Strip exactly the two constant ST_DWithin lines. What remains filters by
        // t.detour_radius_m, a per-row value a GiST cannot expand its search box by.
        String ceiling = ", " + SpatialLimits.MAX_DETOUR_RADIUS_M + ")";
        List<String> shipped = MatchingSql.BY_DEMAND_PREDICATE_ALONE.lines().toList();
        List<String> kept = shipped.stream()
                .filter(line -> !line.stripTrailing().endsWith(ceiling))
                .toList();
        // Counted, not compared as strings: rejoining the lines drops the trailing
        // newline, so "differs from BY_DEMAND" holds even when nothing was stripped.
        assertThat(shipped.size() - kept.size())
                .as("constant ST_DWithin lines stripped from BY_DEMAND_PREDICATE_ALONE")
                .isEqualTo(2);
        String withoutCeiling = String.join("\n", kept);

        Plan plan = explain(withoutCeiling, demand.id());

        assertThat(plan.indexNames())
                .as("this proves the dual ST_DWithin is what makes the route index usable")
                .doesNotContain("idx_trips_route_geog");
    }

    @Test
    @DisplayName("with volume, the engine still returns only the true pair")
    void volumeDoesNotPolluteResults() {
        assertThat(engine.findCandidatesForTrip(trip.id()))
                .extracting(MatchCandidate::demandId)
                .containsExactly(demand.id());
        assertThat(engine.findTripsForDemand(demand.id()))
                .extracting(MatchCandidate::tripId)
                .containsExactly(trip.id());
    }

    @Test
    @DisplayName("the CHECK ceiling and the Java constant are the same number")
    void ceilingIsSynchronised() {
        String check = jdbc.queryForObject("""
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                 WHERE conname = 'detour_radius_within_ceiling'
                """, String.class);

        // If they diverge, the engine pre-filters by one number while the database
        // allows another: trips between the two would vanish from every result.
        assertThat(check).contains("<= " + SpatialLimits.MAX_DETOUR_RADIUS_M);
        assertThat(MatchingSql.PREDICATES).contains(", " + SpatialLimits.MAX_DETOUR_RADIUS_M + ")");
    }

    @Test
    @DisplayName("the database enforces the ceiling: exactly at it passes, one metre above fails")
    void databaseEnforcesCeiling() {
        assertThatCode(() -> jdbc.update("UPDATE trips SET detour_radius_m = ? WHERE id = ?",
                SpatialLimits.MAX_DETOUR_RADIUS_M, trip.id())).doesNotThrowAnyException();
        assertThatThrownBy(() -> jdbc.update("UPDATE trips SET detour_radius_m = ? WHERE id = ?",
                SpatialLimits.MAX_DETOUR_RADIUS_M + 1, trip.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("the spatial indexes are GiST on the geography cast expression")
    void indexesAreOnTheCastExpression() {
        List<String> defs = jdbc.queryForList("""
                SELECT indexdef FROM pg_indexes
                 WHERE indexname IN ('idx_trips_route_geog', 'idx_demands_origin_geog', 'idx_demands_dest_geog')
                """, String.class);

        assertThat(defs).hasSize(3).allSatisfy(def -> {
            assertThat(def).contains("USING gist");
            assertThat(def).contains("::geography");
        });
    }

    // ---------------------------------------------------------------------------

    private Plan explain(String sql, Object... args) {
        String json = jdbc.queryForObject("EXPLAIN (FORMAT JSON) " + sql, String.class, args);
        try {
            return new Plan(JSON.readTree(json).get(0).get("Plan"));
        } catch (Exception e) {
            throw new IllegalStateException("unparseable plan: " + json, e);
        }
    }

    /** A flattened view of every node in a JSON plan tree. */
    private record Plan(JsonNode root, List<JsonNode> nodes) {

        Plan(JsonNode root) {
            this(root, flatten(root));
        }

        private static List<JsonNode> flatten(JsonNode root) {
            List<JsonNode> out = new ArrayList<>();
            List<JsonNode> stack = new ArrayList<>(List.of(root));
            while (!stack.isEmpty()) {
                JsonNode node = stack.removeLast();
                out.add(node);
                node.path("Plans").forEach(stack::add);
            }
            return out;
        }

        List<String> indexNames() {
            return nodes.stream()
                    .filter(n -> n.has("Index Name"))
                    .map(n -> n.get("Index Name").asText())
                    .toList();
        }

        void assertNoSeqScanOn(String... relations) {
            for (String relation : relations) {
                assertThat(nodes)
                        .as("Seq Scan on %s in plan:%n%s", relation, root.toPrettyString())
                        .noneMatch(n -> "Seq Scan".equals(n.path("Node Type").asText())
                                && relation.equals(n.path("Relation Name").asText()));
            }
        }

        void assertUsesIndexOn(String... acceptableIndexes) {
            List<String> accepted = List.of(acceptableIndexes);
            assertThat(nodes)
                    .as("expected an Index Scan / Bitmap Index Scan on one of %s in plan:%n%s",
                            accepted, root.toPrettyString())
                    .anyMatch(n -> List.of("Index Scan", "Bitmap Index Scan", "Index Only Scan")
                                    .contains(n.path("Node Type").asText())
                            && accepted.contains(n.path("Index Name").asText()));
        }
    }
}
