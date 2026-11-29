package dev.corridormatcher.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import dev.corridormatcher.shared.GeoPoint;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeterministicCorridorRouterTest {

    private final DeterministicCorridorRouter router = new DeterministicCorridorRouter();
    private final GeoPoint sydneyCbd = new GeoPoint(-33.8688, 151.2093);
    private final GeoPoint parramatta = new GeoPoint(-33.8150, 151.0036);

    @Test
    void deterministic() {
        assertThat(router.route(List.of(parramatta, sydneyCbd)))
                .isEqualTo(router.route(List.of(parramatta, sydneyCbd)));
    }

    @Test
    void densifiedAndEndpointsPreserved() {
        Route route = router.route(List.of(parramatta, sydneyCbd));

        assertThat(route.geometry().start()).isEqualTo(parramatta);
        assertThat(route.geometry().end()).isEqualTo(sydneyCbd);
        List<GeoPoint> pts = route.geometry().points();
        for (int i = 1; i < pts.size(); i++) {
            assertThat(pts.get(i - 1).haversineMetresTo(pts.get(i)))
                    .isLessThanOrEqualTo(DeterministicCorridorRouter.MAX_SEGMENT_M + 1e-6);
        }
    }

    @Test
    void metricsFollowTheGreatCircleDistance() {
        Route route = router.route(List.of(parramatta, sydneyCbd));

        assertThat((double) route.distanceM()).isCloseTo(parramatta.haversineMetresTo(sydneyCbd), within(1.0));
        assertThat((double) route.durationS())
                .isCloseTo(route.distanceM() / DeterministicCorridorRouter.AVERAGE_SPEED_M_PER_S, within(1.0));
    }

    @Test
    void intermediateWaypointsAreVisitedInOrder() {
        GeoPoint via = new GeoPoint(-33.90, 151.10);
        Route route = router.route(List.of(parramatta, via, sydneyCbd));

        assertThat(route.geometry().points()).contains(via);
        assertThat(route.distanceM()).isGreaterThan(router.route(List.of(parramatta, sydneyCbd)).distanceM());
    }

    @Test
    void rejectsDegenerateInput() {
        assertThatThrownBy(() -> router.route(List.of(parramatta))).isInstanceOf(RoutingException.class);
        assertThatThrownBy(() -> router.route(List.of(parramatta, parramatta))).isInstanceOf(RoutingException.class);
    }
}
