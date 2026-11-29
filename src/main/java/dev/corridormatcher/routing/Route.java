package dev.corridormatcher.routing;

import dev.corridormatcher.shared.Polyline;
import java.util.Objects;

/** A routed path with the metrics the router reported for it. */
public record Route(Polyline geometry, int distanceM, int durationS) {

    public Route {
        Objects.requireNonNull(geometry, "geometry is required");
        if (distanceM <= 0) {
            throw new IllegalArgumentException("route distance must be positive");
        }
        if (durationS < 0) {
            throw new IllegalArgumentException("route duration must be non-negative");
        }
    }
}
