package dev.corridormatcher.shared;

import java.util.List;
import java.util.stream.Collectors;

/**
 * An ordered road polyline. Order is semantic: it is the direction of travel, and
 * {@code ST_LineLocatePoint} over this order is what tells pickup from drop-off.
 */
public record Polyline(List<GeoPoint> points) {

    public Polyline {
        if (points == null || points.size() < 2) {
            throw new IllegalArgumentException("a polyline needs at least two points");
        }
        points = List.copyOf(points);
    }

    public GeoPoint start() {
        return points.getFirst();
    }

    public GeoPoint end() {
        return points.getLast();
    }

    /** Parses the {@code ST_AsText} output of a LineString. */
    public static Polyline fromWkt(String wkt) {
        String body = wkt.substring(wkt.indexOf('(') + 1, wkt.lastIndexOf(')'));
        return new Polyline(java.util.Arrays.stream(body.split(","))
                .map(GeoPoint::fromWktCoordinate)
                .toList());
    }

    public String toWkt() {
        return points.stream()
                .map(GeoPoint::coordinate)
                .collect(Collectors.joining(",", "LINESTRING(", ")"));
    }
}
