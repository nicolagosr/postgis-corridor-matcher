package dev.corridormatcher.seed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@code CORRIDOR_SEED_ON_STARTUP=true}: seed once, only into an empty database. */
@Component
@ConditionalOnProperty(name = "corridor.seed.on-startup", havingValue = "true")
class SeedOnStartupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SeedOnStartupRunner.class);

    private final SyntheticCorridorSeeder seeder;
    private final SeedProperties properties;
    private final JdbcTemplate jdbc;

    SeedOnStartupRunner(SyntheticCorridorSeeder seeder, SeedProperties properties, JdbcTemplate jdbc) {
        this.seeder = seeder;
        this.properties = properties;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        Boolean empty = jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM trips)", Boolean.class);
        if (!Boolean.TRUE.equals(empty)) {
            log.info("Skipping startup seed: trips table is not empty");
            return;
        }
        seeder.seed(properties.trips(), properties.demands(), properties.randomSeed());
    }
}
