package dev.corridormatcher.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.corridormatcher.IntegrationTest;
import dev.corridormatcher.seed.SyntheticCorridorSeeder;
import dev.corridormatcher.shared.SpatialLimits;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Opt-in benchmark that produces the README table:
 *
 * <pre>./mvnw test -Dtest=CorridorBenchmarkIT -Dbenchmark=true [-Dbenchmark.rows=50000]</pre>
 *
 * Three datasets of N trips + N demands each:
 * <ul>
 *   <li><b>metro-real</b> — real driving routes in Sydney and Melbourne between
 *       places drawn from open population and OpenStreetMap data, with a
 *       commuting time profile. Built by {@code scripts/dataset/build.sh} and
 *       read from {@code -Dbenchmark.dataset} (default {@code dataset/});
 *       skipped when the files are not there.</li>
 *   <li><b>metro</b> — the synthetic corridor seeder: six arterials in two cities,
 *       departure windows spread over seven days. Space is weakly selective here
 *       (every corridor converges on a CBD); time is strongly selective.</li>
 *   <li><b>national</b> — short trips and demands uniform over continental
 *       Australia. Space is strongly selective.</li>
 * </ul>
 * Each index variant is created/dropped inside a transaction that is rolled back,
 * and measured with {@code EXPLAIN (ANALYZE, FORMAT JSON)} on the engine's real SQL
 * for a sample of anchors. Output: stdout and {@code target/benchmark.md}.
 *
 * <p>Reads are half of the trade-off. For each variant the benchmark also
 * publishes {@value #PUBLISHES} trips one statement at a time, the way the
 * application does, and reports the median cost of one insert and the size of
 * the GiST indexes on {@code trips} and {@code trip_reach}.
 *
 * <p>The first variant is the schema as shipped: V2, where the search by demand
 * goes through the reach boxes (ADR 005). Every other variant disables them and
 * runs the predicate alone, as V1 did.
 *
 * <p>One variant changes the query instead of the indexes: it keeps every V1
 * index and strips the two constant {@code ST_DWithin} lines, leaving only the
 * per-row radius. That is the "before" of ADR 002, the same edit the negative
 * control in {@code QueryPlanIT} makes.
 *
 * <p>For the shipped query and for that variant, the full
 * {@code EXPLAIN (ANALYZE, BUFFERS)} text plan of {@code BY_DEMAND} on the first
 * anchor is written to {@code target/plans/}.
 */
@EnabledIfSystemProperty(named = "benchmark", matches = "true")
class CorridorBenchmarkIT extends IntegrationTest {

    private static final int SAMPLES = 25;
    private static final int PUBLISHES = 500;

    /** One more trip on a route somebody already drives: what publishing costs. */
    private static final String PUBLISH_COPY = """
            INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                               departure_window, detour_radius_m, seats_total,
                               parcel_volume_l, parcel_weight_kg, accepts_fragile)
            SELECT gen_random_uuid(), route_geom, route_distance_m, route_duration_s,
                   departure_window, detour_radius_m, seats_total,
                   parcel_volume_l, parcel_weight_kg, accepts_fragile
              FROM trips WHERE id = ?
            """;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String NATIONAL_TRIPS = """
            INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                               departure_window, detour_radius_m, seats_total)
            SELECT gen_random_uuid(),
                   ST_MakeLine(ST_SetSRID(ST_MakePoint(lon, lat), 4326),
                               ST_SetSRID(ST_MakePoint(lon + 0.2 * cos(a), lat + 0.2 * sin(a)), 4326)),
                   25000, 2000, tstzrange(t, t + interval '90 minutes'), 5000, 3
              FROM (SELECT 115 + random() * 35 AS lon, -40 + random() * 25 AS lat, random() * 6.28 AS a,
                           now() + interval '1 hour' + random() * interval '7 days' AS t
                      FROM generate_series(1, ?)) s
            """;

    private static final String NATIONAL_DEMANDS = """
            INSERT INTO demands (requester_id, type, origin_point, destination_point, time_window, seats_needed)
            SELECT gen_random_uuid(), 'PASSENGER',
                   ST_SetSRID(ST_MakePoint(lon, lat), 4326),
                   ST_SetSRID(ST_MakePoint(lon + 0.1, lat + 0.05), 4326),
                   tstzrange(t, t + interval '3 hours'), 1
              FROM (SELECT 115 + random() * 35 AS lon, -40 + random() * 25 AS lat,
                           now() + interval '1 hour' + random() * interval '7 days' AS t
                      FROM generate_series(1, ?)) s
            """;

    /**
     * Takes V2 back out, so that every other variant is measured as V1 was: no
     * reach boxes to maintain when a trip is published, and none to search.
     */
    private static final String WITHOUT_REACH =
            "ALTER TABLE trips DISABLE TRIGGER trips_reach_insert; DROP INDEX idx_trip_reach;";

    private record Variant(String label, String ddl, boolean stripCeiling, String planFile, boolean reach) {

        Variant(String label, String ddl, boolean stripCeiling, String planFile) {
            this(label, WITHOUT_REACH + ddl, stripCeiling, planFile, false);
        }

        Variant(String label, String ddl) {
            this(label, ddl, false, null);
        }

        String sql(String shipped) {
            return stripCeiling ? withoutCeiling(shipped) : shipped;
        }

        /** V2 searches by demand through the boxes; V1 is the predicate with no pre-filter. */
        String byDemand() {
            return reach ? MatchingSql.BY_DEMAND : sql(MatchingSql.BY_DEMAND_PREDICATE_ALONE);
        }
    }

    /**
     * The shipped SQL minus the two constant pre-filter lines. What remains
     * filters by {@code t.detour_radius_m}, a per-row value a GiST index cannot
     * expand its search box by. Same edit as the negative control in QueryPlanIT.
     */
    private static String withoutCeiling(String sql) {
        String ceiling = ", " + SpatialLimits.MAX_DETOUR_RADIUS_M + ")";
        List<String> shipped = sql.lines().toList();
        List<String> kept = shipped.stream()
                .filter(line -> !line.stripTrailing().endsWith(ceiling))
                .toList();
        if (shipped.size() - kept.size() != 2) {
            throw new IllegalStateException("expected to strip the two constant pre-filter lines, stripped "
                    + (shipped.size() - kept.size()));
        }
        String stripped = String.join("\n", kept);
        return stripped;
    }

    private static final List<Variant> VARIANTS = List.of(
            new Variant("V2 as shipped (reach boxes)", "", false, "v2-as-shipped", true),
            new Variant("V1 (spatial GiST + temporal GiST)", "", false, "v1-as-shipped"),
            new Variant("V1 indexes, query without the constant pre-filter (row radius only)", "",
                    true, "without-constant-prefilter"),
            // The same pair with the temporal indexes out of the way: when the time
            // window is selective the planner can rescue the stripped query through
            // idx_trips_departure_window, which hides what the pre-filter does.
            new Variant("spatial GiST only (no temporal)",
                    "DROP INDEX idx_trips_departure_window, idx_demands_time_window",
                    false, "spatial-only"),
            new Variant("spatial GiST only, query without the constant pre-filter",
                    "DROP INDEX idx_trips_departure_window, idx_demands_time_window",
                    true, "spatial-only-without-constant-prefilter"),
            new Variant("no spatial GiST (temporal only)",
                    "DROP INDEX idx_trips_route_geog, idx_demands_origin_geog, idx_demands_dest_geog"),
            new Variant("no GiST at all",
                    "DROP INDEX idx_trips_route_geog, idx_demands_origin_geog, idx_demands_dest_geog, "
                            + "idx_trips_departure_window, idx_demands_time_window"),
            new Variant("V1 + composite GiST (window, geography)", """
                    CREATE INDEX bx_trips ON trips USING GIST (departure_window, (route_geom::geography));
                    CREATE INDEX bx_orig ON demands USING GIST (time_window, (origin_point::geography));
                    CREATE INDEX bx_dest ON demands USING GIST (time_window, (destination_point::geography));
                    ANALYZE trips; ANALYZE demands"""));

    @Autowired
    SyntheticCorridorSeeder seeder;
    @Autowired
    PlatformTransactionManager txManager;

    @Test
    void benchmark() throws Exception {
        int rows = Integer.getInteger("benchmark.rows", 50_000);
        StringBuilder md = new StringBuilder();
        md.append(String.format(Locale.ROOT,
                "%,d trips + %,d demands per dataset; median / p95 `Execution Time` over %d anchors.%n%n",
                rows, rows, SAMPLES));
        md.append("| Dataset | Indexes | `BY_TRIP` median / p95 (ms) | `BY_DEMAND` median / p95 (ms) "
                + "| `BY_DEMAND` access path | Publish a trip, median (ms) "
                + "| GiST on `trips` and `trip_reach` (MB) |\n");
        md.append("|---|---|---:|---:|---|---:|---:|\n");

        Path dataset = Path.of(System.getProperty("benchmark.dataset", "dataset"));
        if (RealisticDataset.isAvailable(dataset)) {
            RealisticDataset.load(jdbc, dataset, rows);
            runDataset("metro-real", md);
            jdbc.execute("TRUNCATE matches, demands, trip_reach, trips");
        } else {
            System.out.println("No dataset in " + dataset.toAbsolutePath()
                    + ": skipping metro-real (run scripts/dataset/build.sh)");
        }

        seeder.seed(rows, rows, 42);
        runDataset("metro", md);

        jdbc.execute("TRUNCATE matches, demands, trip_reach, trips");
        jdbc.update(NATIONAL_TRIPS, rows);
        jdbc.update(NATIONAL_DEMANDS, rows);
        jdbc.execute("ANALYZE trips");
        jdbc.execute("ANALYZE trip_reach");
        jdbc.execute("ANALYZE demands");
        runDataset("national", md);

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/benchmark.md"), md);
        System.out.println("\n" + md);
    }

    private void runDataset(String dataset, StringBuilder md) {
        List<UUID> tripIds = jdbc.queryForList("SELECT id FROM trips ORDER BY id LIMIT " + SAMPLES, UUID.class);
        List<UUID> demandIds = jdbc.queryForList("SELECT id FROM demands ORDER BY id LIMIT " + SAMPLES, UUID.class);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        for (Variant v : VARIANTS) {
            tx.executeWithoutResult(status -> {
                if (!v.ddl().isBlank()) {
                    for (String stmt : v.ddl().split(";")) {
                        if (!stmt.isBlank()) {
                            jdbc.execute(stmt);
                        }
                    }
                }
                Timing byTrip = measure(v.sql(MatchingSql.BY_TRIP), tripIds, "demands");
                Timing byDemand = measure(v.byDemand(), demandIds, v.reach() ? "trip_reach" : "trips");
                if (v.planFile() != null) {
                    writePlan(dataset + "-by-demand-" + v.planFile() + ".txt", v.byDemand(), demandIds.getFirst());
                }
                // Sized before the inserts below, which would only add to it.
                double gistMb = jdbc.queryForObject("""
                        SELECT coalesce(sum(pg_relation_size(i.indexrelid)), 0) / 1048576.0
                          FROM pg_index i
                          JOIN pg_class c ON c.oid = i.indexrelid
                          JOIN pg_am a ON a.oid = c.relam
                         WHERE i.indrelid IN ('trips'::regclass, 'trip_reach'::regclass) AND a.amname = 'gist'
                        """, Double.class);
                double publish = publishCost(tripIds);
                md.append(String.format(Locale.ROOT, "| %s | %s | %.2f / %.2f | %.2f / %.2f | %s | %.3f | %.1f |%n",
                        dataset, v.label(), byTrip.median(), byTrip.p95(),
                        byDemand.median(), byDemand.p95(), byDemand.access(), publish, gistMb));
                status.setRollbackOnly();
            });
        }
    }

    private record Timing(double median, double p95, String access) {
    }

    private Timing measure(String sql, List<UUID> anchors, String searched) {
        explain(sql, anchors.getFirst()); // warm-up
        List<Double> times = new ArrayList<>();
        String access = null;
        for (UUID id : anchors) {
            JsonNode root = explain(sql, id);
            times.add(root.get("Execution Time").asDouble());
            if (access == null) {
                access = accessPath(root.get("Plan"), searched);
            }
        }
        times.sort(Double::compare);
        return new Timing(times.get(times.size() / 2), times.get((int) Math.ceil(times.size() * 0.95) - 1), access);
    }

    /** Median wall time of one single-row insert, every index maintained. */
    private double publishCost(List<UUID> sources) {
        List<Double> times = new ArrayList<>();
        for (int i = -50; i < PUBLISHES; i++) { // the first 50 are warm-up
            UUID source = sources.get(Math.floorMod(i, sources.size()));
            long started = System.nanoTime();
            jdbc.update(PUBLISH_COPY, source);
            if (i >= 0) {
                times.add((System.nanoTime() - started) / 1_000_000.0);
            }
        }
        times.sort(Double::compare);
        return times.get(times.size() / 2);
    }

    private JsonNode explain(String sql, UUID id) {
        String json = jdbc.queryForObject("EXPLAIN (ANALYZE, FORMAT JSON) " + sql, String.class, id);
        try {
            return JSON.readTree(json).get(0);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The human-readable plan, with buffers, for the article and the README. */
    private void writePlan(String fileName, String sql, UUID id) {
        List<String> lines = jdbc.queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class, id);
        try {
            Path dir = Files.createDirectories(Path.of("target", "plans"));
            Files.writeString(dir.resolve(fileName), String.join("\n", lines) + "\n");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** First scan node on the searched relation, e.g. "Index Scan (`idx_trips_route_geog`)". */
    private String accessPath(JsonNode plan, String relation) {
        List<JsonNode> queue = new ArrayList<>(List.of(plan));
        while (!queue.isEmpty()) {
            JsonNode n = queue.removeFirst();
            String type = n.path("Node Type").asText();
            String index = n.path("Index Name").asText("");
            boolean onRelation = relation.equals(n.path("Relation Name").asText())
                    || (!index.isEmpty() && relation.equals(tableOf(index)));
            if (onRelation && type.contains("Scan") && !type.equals("Bitmap Heap Scan")) {
                return index.isEmpty() ? type : type + " (`" + index + "`)";
            }
            n.path("Plans").forEach(queue::add);
        }
        return "n/a";
    }

    private String tableOf(String index) {
        return jdbc.query("SELECT tablename FROM pg_indexes WHERE indexname = ?",
                (rs, n) -> rs.getString(1), index).stream().findFirst().orElse("");
    }
}
