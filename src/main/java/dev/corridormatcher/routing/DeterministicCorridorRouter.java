package dev.corridormatcher.routing;

import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.Polyline;
import java.util.ArrayList;
import java.util.List;

/**
 * A router with no map data: straight corridors between consecutive waypoints,
 * densified so the result looks like a real road polyline to PostGIS.
 *
 * <p>It exists so that the whole stack — including every spatial edge case in the
 * test suite — runs on a laptop in seconds without a multi-gigabyte OSRM extract.
 * It is deterministic by construction: the same waypoints always yield the same
 * vertices, distance and duration, which is what makes the integration tests
 * reproducible. Tests shape routes (straight, L-shaped, reversed) simply by
 * choosing waypoints.
 *
 * <p>Densification matters: PostGIS measures geography distance to the geodesic
 * between vertices, while the deterministic interpolation is linear in lat/lon.
 * With vertices at most {@value #MAX_SEGMENT_M} m apart the two differ by
 * millimetres, so a point placed "on the corridor" by a test is on it for PostGIS.
 */
final class DeterministicCorridorRouter implements Router {

    static final double MAX_SEGMENT_M = 250.0;

    /** Average urban speed used to derive a duration: 40 km/h. */
    static final double AVERAGE_SPEED_M_PER_S = 40_000.0 / 3_600.0;

    @Override
    public Route route(List<GeoPoint> waypoints) {
        if (waypoints == null || waypoints.size() < 2) {
            throw new RoutingException("at least two waypoints are required", false, null);
        }
        List<GeoPoint> vertices = new ArrayList<>();
        double distance = 0;
        vertices.add(waypoints.getFirst());
        for (int i = 1; i < waypoints.size(); i++) {
            GeoPoint from = waypoints.get(i - 1);
            GeoPoint to = waypoints.get(i);
            double legMetres = from.haversineMetresTo(to);
            if (legMetres == 0) {
                continue;
            }
            int steps = (int) Math.ceil(legMetres / MAX_SEGMENT_M);
            for (int s = 1; s <= steps; s++) {
                double f = (double) s / steps;
                vertices.add(new GeoPoint(
                        from.lat() + (to.lat() - from.lat()) * f,
                        from.lon() + (to.lon() - from.lon()) * f));
            }
            distance += legMetres;
        }
        if (vertices.size() < 2) {
            throw new RoutingException("waypoints collapse to a single point", false, null);
        }
        int distanceM = (int) Math.max(1, Math.round(distance));
        int durationS = (int) Math.round(distance / AVERAGE_SPEED_M_PER_S);
        return new Route(new Polyline(vertices), distanceM, durationS);
    }
}
