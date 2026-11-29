package dev.corridormatcher.trips;

import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.SpatialLimits;
import dev.corridormatcher.shared.TimeWindow;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A trip as the driver describes it: waypoints, not a polyline. The route is
 * produced by the {@link dev.corridormatcher.routing.Router} at publish time.
 *
 * @param detourRadiusM metres the driver will leave the route; defaults to
 *                      {@value #DEFAULT_DETOUR_RADIUS_M}, capped at
 *                      {@link SpatialLimits#MAX_DETOUR_RADIUS_M}
 */
public record TripDraft(
        UUID driverId,
        List<GeoPoint> waypoints,
        TimeWindow departureWindow,
        Integer detourRadiusM,
        VehicleCapacity capacity) {

    public static final int DEFAULT_DETOUR_RADIUS_M = 5_000;
    static final int MAX_WAYPOINTS = 25;

    public TripDraft {
        Objects.requireNonNull(driverId, "driverId is required");
        Objects.requireNonNull(departureWindow, "departureWindow is required");
        Objects.requireNonNull(capacity, "capacity is required");
        if (waypoints == null || waypoints.size() < 2 || waypoints.size() > MAX_WAYPOINTS) {
            throw new IllegalArgumentException("waypoints must contain between 2 and " + MAX_WAYPOINTS + " points");
        }
        waypoints = List.copyOf(waypoints);
        if (detourRadiusM == null) {
            detourRadiusM = DEFAULT_DETOUR_RADIUS_M;
        }
        if (detourRadiusM <= 0 || detourRadiusM > SpatialLimits.MAX_DETOUR_RADIUS_M) {
            throw new IllegalArgumentException(
                    "detourRadiusM must be in (0, " + SpatialLimits.MAX_DETOUR_RADIUS_M + "]");
        }
    }
}
