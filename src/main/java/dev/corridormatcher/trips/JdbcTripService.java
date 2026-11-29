package dev.corridormatcher.trips;

import dev.corridormatcher.routing.Route;
import dev.corridormatcher.routing.Router;
import dev.corridormatcher.shared.Polyline;
import dev.corridormatcher.shared.TimeWindow;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class JdbcTripService implements TripService {

    private static final String SELECT = """
            SELECT id, driver_id, ST_AsText(route_geom) AS route_wkt,
                   route_distance_m, route_duration_s,
                   lower(departure_window) AS departure_from,
                   upper(departure_window) AS departure_to,
                   detour_radius_m, seats_total,
                   parcel_volume_l, parcel_weight_kg, accepts_fragile,
                   status, created_at
              FROM trips
            """;

    private static final RowMapper<Trip> MAPPER = (rs, n) -> {
        Integer volume = rs.getObject("parcel_volume_l", Integer.class);
        ParcelCapacity parcels = volume == null ? null
                : new ParcelCapacity(volume, rs.getBigDecimal("parcel_weight_kg"), rs.getBoolean("accepts_fragile"));
        return new Trip(
                rs.getObject("id", UUID.class),
                rs.getObject("driver_id", UUID.class),
                Polyline.fromWkt(rs.getString("route_wkt")),
                rs.getInt("route_distance_m"),
                rs.getInt("route_duration_s"),
                new TimeWindow(rs.getObject("departure_from", OffsetDateTime.class),
                        rs.getObject("departure_to", OffsetDateTime.class)),
                rs.getInt("detour_radius_m"),
                new VehicleCapacity(rs.getInt("seats_total"), parcels),
                TripStatus.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class));
    };

    private final JdbcTemplate jdbc;
    private final Router router;

    JdbcTripService(JdbcTemplate jdbc, Router router) {
        this.jdbc = jdbc;
        this.router = router;
    }

    @Override
    @Transactional
    public Trip publish(TripDraft draft) {
        // Routing happens before the INSERT and outside any lock: it is the slow,
        // remote part, and nothing in the database depends on it yet.
        Route route = router.route(draft.waypoints());
        ParcelCapacity parcels = draft.capacity().parcels();
        UUID id = jdbc.queryForObject("""
                INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                                   departure_window, detour_radius_m, seats_total,
                                   parcel_volume_l, parcel_weight_kg, accepts_fragile)
                VALUES (?, ST_GeomFromText(?, 4326), ?, ?,
                        tstzrange(?::timestamptz, ?::timestamptz, '[)'), ?, ?,
                        ?, ?, ?)
                RETURNING id
                """, UUID.class,
                draft.driverId(), route.geometry().toWkt(), route.distanceM(), route.durationS(),
                draft.departureWindow().from(), draft.departureWindow().to(),
                draft.detourRadiusM(), draft.capacity().seats(),
                parcels == null ? null : parcels.volumeL(),
                parcels == null ? null : parcels.weightKg(),
                parcels != null && parcels.acceptsFragile());
        return get(id);
    }

    @Override
    @Transactional(readOnly = true)
    public Trip get(UUID tripId) {
        return jdbc.query(SELECT + " WHERE id = ?", MAPPER, tripId).stream()
                .findFirst()
                .orElseThrow(() -> new TripNotFoundException(tripId));
    }
}
