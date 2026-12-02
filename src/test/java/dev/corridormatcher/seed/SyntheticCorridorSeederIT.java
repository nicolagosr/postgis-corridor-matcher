package dev.corridormatcher.seed;

import static org.assertj.core.api.Assertions.assertThat;

import dev.corridormatcher.IntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class SyntheticCorridorSeederIT extends IntegrationTest {

    private static final String GEOMETRY_FINGERPRINT = """
            SELECT md5(string_agg(ST_AsText(route_geom), ',' ORDER BY ST_AsText(route_geom))) FROM trips
            """;

    @Autowired
    SyntheticCorridorSeeder seeder;

    @Test
    void seedsValidRowsThatProduceMatches() {
        SeedReport report = seeder.seed(2_000, 4_000, 42);

        assertThat(report.tripsInserted()).isEqualTo(2_000);
        assertThat(report.demandsInserted()).isEqualTo(4_000);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM demands WHERE type = 'PARCEL'", Integer.class))
                .isBetween(800, 1_600);

        // The corridors are dense enough that a realistic share of trips find demand,
        // and the jitter is wide enough that not every demand is servable.
        List<UUID> sample = jdbc.queryForList("SELECT id FROM trips ORDER BY id LIMIT 50", UUID.class);
        long withCandidates = sample.stream().filter(id -> !engine.findCandidatesForTrip(id).isEmpty()).count();
        assertThat(withCandidates).isGreaterThan(10);
    }

    @Test
    void sameSeedSameGeometry() {
        seeder.seed(300, 0, 7);
        String first = jdbc.queryForObject(GEOMETRY_FINGERPRINT, String.class);
        jdbc.execute("TRUNCATE matches, demands, trip_reach, trips");
        seeder.seed(300, 0, 7);
        String second = jdbc.queryForObject(GEOMETRY_FINGERPRINT, String.class);
        jdbc.execute("TRUNCATE matches, demands, trip_reach, trips");
        seeder.seed(300, 0, 8);
        String other = jdbc.queryForObject(GEOMETRY_FINGERPRINT, String.class);

        assertThat(second).isEqualTo(first);
        assertThat(other).isNotEqualTo(first);
    }
}
