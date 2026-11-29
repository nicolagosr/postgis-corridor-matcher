package dev.corridormatcher.routing;

import dev.corridormatcher.shared.GeoPoint;
import java.util.List;

/**
 * Turns an ordered list of waypoints into a drivable polyline.
 *
 * <p>The matching engine never talks to a routing backend: it only sees the
 * polyline that was persisted with the trip. That keeps matching a pure function
 * of database state, and lets this interface be swapped (OSRM in production, a
 * deterministic corridor for local development and tests) without touching SQL.
 */
public interface Router {

    /**
     * @param waypoints origin, optional intermediate stops, destination; at least two
     * @return the full-resolution route, never simplified
     * @throws RoutingException when no route exists or the backend is unavailable
     */
    Route route(List<GeoPoint> waypoints);
}
