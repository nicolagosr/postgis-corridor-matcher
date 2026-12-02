package dev.corridormatcher.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Drops the reach boxes of trips whose departure window has ended.
 *
 * <p>Nothing depends on this for correctness. The predicate already requires
 * {@code upper(departure_window) > now()}, and the boxes are searched with the
 * demand's window, so an expired box is never a match. It is only dead weight
 * in {@code trip_reach} and its index, which would otherwise grow with history
 * instead of following the live offer. The trip row itself is left alone.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class TripReachRetention {

    private static final Logger log = LoggerFactory.getLogger(TripReachRetention.class);

    /** Served by {@code idx_trip_reach_expiry}. */
    private static final String PURGE = "DELETE FROM trip_reach WHERE upper(departure_window) <= now()";

    private final JdbcTemplate jdbc;

    TripReachRetention(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelayString = "${corridor.reach.purge-interval:15m}",
            initialDelayString = "${corridor.reach.purge-interval:15m}")
    int purgeExpired() {
        int boxes = jdbc.update(PURGE);
        if (boxes > 0) {
            log.info("Purged {} reach boxes of trips whose departure window has ended", boxes);
        }
        return boxes;
    }
}
