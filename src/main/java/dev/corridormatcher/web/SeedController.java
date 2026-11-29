package dev.corridormatcher.web;

import dev.corridormatcher.seed.SeedReport;
import dev.corridormatcher.seed.SyntheticCorridorSeeder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Benchmark helper. Off unless {@code corridor.seed.endpoint-enabled=true}. */
@RestController
@RequestMapping("/api/v1/admin/seed")
@ConditionalOnProperty(name = "corridor.seed.endpoint-enabled", havingValue = "true")
class SeedController {

    private static final int MAX_ROWS = 1_000_000;

    private final SyntheticCorridorSeeder seeder;

    SeedController(SyntheticCorridorSeeder seeder) {
        this.seeder = seeder;
    }

    @PostMapping
    SeedReport seed(@RequestParam(defaultValue = "50000") int trips,
                    @RequestParam(defaultValue = "50000") int demands,
                    @RequestParam(defaultValue = "42") long randomSeed) {
        if (trips < 0 || demands < 0 || trips > MAX_ROWS || demands > MAX_ROWS) {
            throw new IllegalArgumentException("trips and demands must be in [0, " + MAX_ROWS + "]");
        }
        return seeder.seed(trips, demands, randomSeed);
    }
}
