package dev.corridormatcher;

import dev.corridormatcher.demands.Demand;
import dev.corridormatcher.demands.DemandDraft;
import dev.corridormatcher.demands.DemandService;
import dev.corridormatcher.demands.Load;
import dev.corridormatcher.demands.ParcelLoad;
import dev.corridormatcher.demands.PassengerLoad;
import dev.corridormatcher.matching.MatchService;
import dev.corridormatcher.matching.MatchingEngine;
import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.TimeWindow;
import dev.corridormatcher.trips.ParcelCapacity;
import dev.corridormatcher.trips.Trip;
import dev.corridormatcher.trips.TripDraft;
import dev.corridormatcher.trips.TripService;
import dev.corridormatcher.trips.VehicleCapacity;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Base for every integration test. One Spring context and one container for the
 * whole suite; isolation comes from truncating tables, not from rolled-back
 * transactions, because the concurrency tests need real commits from several
 * connections.
 *
 * <p>Test geography: an east-bound corridor along latitude {@value #LAT}, from
 * lon 151.00 to 151.20 (about 18.5 km). Stations {@link #A}..{@link #E} sit every
 * 0.05° of longitude, so their linear fractions along a straight A→E trip are
 * exactly 0, 0.25, 0.5, 0.75 and 1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
public abstract class IntegrationTest {

    protected static final double LAT = -33.80;
    protected static final GeoPoint A = new GeoPoint(LAT, 151.00);
    protected static final GeoPoint B = new GeoPoint(LAT, 151.05);
    protected static final GeoPoint C = new GeoPoint(LAT, 151.10);
    protected static final GeoPoint D = new GeoPoint(LAT, 151.15);
    protected static final GeoPoint E = new GeoPoint(LAT, 151.20);

    /** Metres per degree of latitude (mean). */
    private static final double M_PER_DEG_LAT = 111_195.0;

    protected static final OffsetDateTime T0 =
            OffsetDateTime.now(ZoneOffset.UTC).plusDays(2).truncatedTo(ChronoUnit.HOURS);

    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected TripService trips;
    @Autowired
    protected DemandService demands;
    @Autowired
    protected MatchingEngine engine;
    @Autowired
    protected MatchService matches;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE matches, demands, trip_reach, trips");
    }

    protected static GeoPoint north(GeoPoint p, double metres) {
        return new GeoPoint(p.lat() + metres / M_PER_DEG_LAT, p.lon());
    }

    protected static TimeWindow windowOf(OffsetDateTime from, long hours) {
        return new TimeWindow(from, from.plusHours(hours));
    }

    protected TripBuilder aTrip() {
        return new TripBuilder();
    }

    protected DemandBuilder aDemand() {
        return new DemandBuilder();
    }

    protected final class TripBuilder {
        private UUID driver = UUID.randomUUID();
        private List<GeoPoint> waypoints = List.of(A, E);
        private TimeWindow window = windowOf(T0, 2);
        private Integer radius = 5_000;
        private int seats = 3;
        private ParcelCapacity parcels;

        public TripBuilder driver(UUID driver) { this.driver = driver; return this; }
        public TripBuilder via(GeoPoint... points) { this.waypoints = List.of(points); return this; }
        public TripBuilder window(TimeWindow window) { this.window = window; return this; }
        public TripBuilder radius(int metres) { this.radius = metres; return this; }
        public TripBuilder seats(int seats) { this.seats = seats; return this; }
        public TripBuilder parcels(int volumeL, double weightKg, boolean fragile) {
            this.parcels = new ParcelCapacity(volumeL, BigDecimal.valueOf(weightKg), fragile);
            return this;
        }

        public TripDraft draft() {
            return new TripDraft(driver, waypoints, window, radius, new VehicleCapacity(seats, parcels));
        }

        public Trip publish() {
            return trips.publish(draft());
        }
    }

    protected final class DemandBuilder {
        private UUID requester = UUID.randomUUID();
        private GeoPoint origin = B;
        private GeoPoint destination = D;
        private TimeWindow window = windowOf(T0, 2);
        private Load load = new PassengerLoad(1);

        public DemandBuilder requester(UUID requester) { this.requester = requester; return this; }
        public DemandBuilder from(GeoPoint origin) { this.origin = origin; return this; }
        public DemandBuilder to(GeoPoint destination) { this.destination = destination; return this; }
        public DemandBuilder window(TimeWindow window) { this.window = window; return this; }
        public DemandBuilder passengers(int seats) { this.load = new PassengerLoad(seats); return this; }
        public DemandBuilder parcel(int volumeL, double weightKg, boolean fragile) {
            this.load = new ParcelLoad(volumeL, BigDecimal.valueOf(weightKg), fragile);
            return this;
        }

        public Demand publish() {
            return demands.publish(new DemandDraft(requester, origin, destination, window, load));
        }
    }
}
