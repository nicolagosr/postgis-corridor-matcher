package dev.corridormatcher.matching;

import dev.corridormatcher.demands.DemandType;
import java.util.UUID;

/**
 * A (trip, demand) pair that satisfies every matching predicate.
 *
 * @param tripId          {@code null} when evaluated against a prospective trip
 * @param pickupDetourM   geodesic metres from the route to the pickup point
 * @param pickupFraction  linear position of the pickup along the route, in [0, 1]
 * @param dropoffFraction strictly greater than {@code pickupFraction}
 */
public record MatchCandidate(
        UUID tripId,
        UUID demandId,
        DemandType demandType,
        int pickupDetourM,
        int dropoffDetourM,
        double pickupFraction,
        double dropoffFraction) {
}
