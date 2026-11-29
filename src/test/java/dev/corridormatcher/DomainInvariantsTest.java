package dev.corridormatcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.corridormatcher.demands.ParcelLoad;
import dev.corridormatcher.demands.PassengerLoad;
import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.Polyline;
import dev.corridormatcher.shared.SpatialLimits;
import dev.corridormatcher.shared.TimeWindow;
import dev.corridormatcher.trips.TripDraft;
import dev.corridormatcher.trips.VehicleCapacity;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Java-side invariants. Each one mirrors a CHECK in V1 so bad input fails fast with a clear message. */
class DomainInvariantsTest {

    private static final TimeWindow WINDOW =
            new TimeWindow(OffsetDateTime.parse("2030-01-01T07:00:00Z"), OffsetDateTime.parse("2030-01-01T09:00:00Z"));
    private static final List<GeoPoint> ROUTE = List.of(new GeoPoint(-33.8, 151.0), new GeoPoint(-33.8, 151.2));

    @Test
    void detourRadiusIsCappedAtTheIndexCeiling() {
        UUID driver = UUID.randomUUID();
        VehicleCapacity car = VehicleCapacity.seats(3);

        assertThat(new TripDraft(driver, ROUTE, WINDOW, SpatialLimits.MAX_DETOUR_RADIUS_M, car).detourRadiusM())
                .isEqualTo(SpatialLimits.MAX_DETOUR_RADIUS_M);
        assertThat(new TripDraft(driver, ROUTE, WINDOW, null, car).detourRadiusM())
                .isEqualTo(TripDraft.DEFAULT_DETOUR_RADIUS_M);
        assertThatThrownBy(() -> new TripDraft(driver, ROUTE, WINDOW, SpatialLimits.MAX_DETOUR_RADIUS_M + 1, car))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTripMustCarrySomething() {
        assertThatThrownBy(() -> new VehicleCapacity(0, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void loadsAreValidated() {
        assertThatThrownBy(() -> new PassengerLoad(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParcelLoad(0, BigDecimal.ONE, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParcelLoad(1, BigDecimal.ZERO, false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void timeWindowsAreOrdered() {
        assertThatThrownBy(() -> new TimeWindow(WINDOW.to(), WINDOW.from())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void wktRoundTripsAndFlipsAxisOrder() {
        Polyline line = new Polyline(ROUTE);

        assertThat(line.toWkt()).isEqualTo("LINESTRING(151.0000000 -33.8000000,151.2000000 -33.8000000)");
        assertThat(Polyline.fromWkt(line.toWkt())).isEqualTo(line);
        assertThat(GeoPoint.fromWkt("POINT(151.2 -33.8)")).isEqualTo(new GeoPoint(-33.8, 151.2));
    }
}
