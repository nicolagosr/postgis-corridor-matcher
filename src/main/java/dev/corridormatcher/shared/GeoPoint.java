package dev.corridormatcher.shared;

import java.util.Locale;

/**
 * A WGS-84 coordinate. Latitude first in the API because that is how humans read
 * coordinates; longitude first in WKT because that is how PostGIS reads them.
 * {@link #toWkt()} is the only place that ordering flip happens.
 */
public record GeoPoint(double lat, double lon) {

    public GeoPoint {
        if (!(lat >= -90 && lat <= 90)) {
            throw new IllegalArgumentException("lat out of range: " + lat);
        }
        if (!(lon >= -180 && lon <= 180)) {
            throw new IllegalArgumentException("lon out of range: " + lon);
        }
    }

    public String toWkt() {
        return "POINT(" + coordinate() + ")";
    }

    /** Parses the {@code ST_AsText} output of a Point. */
    public static GeoPoint fromWkt(String wkt) {
        return fromWktCoordinate(wkt.substring(wkt.indexOf('(') + 1, wkt.lastIndexOf(')')));
    }

    static GeoPoint fromWktCoordinate(String lonLat) {
        String[] xy = lonLat.trim().split("\\s+");
        return new GeoPoint(Double.parseDouble(xy[1]), Double.parseDouble(xy[0]));
    }

    String coordinate() {
        return String.format(Locale.ROOT, "%.7f %.7f", lon, lat);
    }

    private static final double EARTH_RADIUS_M = 6_371_008.8;

    /** Great-circle distance in metres. Used by the deterministic router only. */
    public double haversineMetresTo(GeoPoint other) {
        double dLat = Math.toRadians(other.lat - lat);
        double dLon = Math.toRadians(other.lon - lon);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(other.lat))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
