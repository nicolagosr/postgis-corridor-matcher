package dev.corridormatcher.matching;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.GZIPInputStream;
import org.postgresql.PGConnection;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Loads the dataset built by {@code scripts/dataset/build.sh}: real driving
 * routes in Sydney and Melbourne, between places drawn from open population and
 * OpenStreetMap data. See {@code docs/dataset.md}.
 *
 * <p>The files hold times as minutes from Monday 00:00. They are anchored here to
 * the Monday after today, Sydney time, so every trip is still to depart.
 */
final class RealisticDataset {

    private static final String STAGING = """
            CREATE TEMP TABLE ds_routes (id int PRIMARY KEY, city text, distance_m int, duration_s int,
                                         polyline text);
            CREATE TEMP TABLE ds_trips (n serial, route_id int, minute_of_week int, window_min int,
                                        detour_radius_m int, seats int, parcel_volume_l int,
                                        parcel_weight_kg numeric, accepts_fragile int);
            CREATE TEMP TABLE ds_demands (n serial, city text, type text, origin_lon float8, origin_lat float8,
                                          destination_lon float8, destination_lat float8, minute_of_week int,
                                          window_min int, seats int, parcel_volume_l int,
                                          parcel_weight_kg numeric, fragile int)
            """;

    private static final String MONDAY = """
            (SELECT (date_trunc('week', now() AT TIME ZONE 'Australia/Sydney') + interval '7 days')
                        AT TIME ZONE 'Australia/Sydney' AS monday) w
            """;

    private static final String INSERT_TRIPS = """
            INSERT INTO trips (driver_id, route_geom, route_distance_m, route_duration_s,
                               departure_window, detour_radius_m, seats_total,
                               parcel_volume_l, parcel_weight_kg, accepts_fragile)
            SELECT gen_random_uuid(), ST_LineFromEncodedPolyline(r.polyline, 5), r.distance_m, r.duration_s,
                   tstzrange(w.monday + t.minute_of_week * interval '1 minute',
                             w.monday + (t.minute_of_week + t.window_min) * interval '1 minute', '[)'),
                   t.detour_radius_m, t.seats, t.parcel_volume_l, t.parcel_weight_kg, t.accepts_fragile = 1
              FROM ds_trips t
              JOIN ds_routes r ON r.id = t.route_id
             CROSS JOIN
            """ + MONDAY + " WHERE t.n <= ?";

    private static final String INSERT_DEMANDS = """
            INSERT INTO demands (requester_id, type, origin_point, destination_point, time_window,
                                 seats_needed, parcel_volume_l, parcel_weight_kg, parcel_is_fragile)
            SELECT gen_random_uuid(), d.type,
                   ST_SetSRID(ST_MakePoint(d.origin_lon, d.origin_lat), 4326),
                   ST_SetSRID(ST_MakePoint(d.destination_lon, d.destination_lat), 4326),
                   tstzrange(w.monday + d.minute_of_week * interval '1 minute',
                             w.monday + (d.minute_of_week + d.window_min) * interval '1 minute', '[)'),
                   d.seats, d.parcel_volume_l, d.parcel_weight_kg, d.fragile = 1
              FROM ds_demands d
             CROSS JOIN
            """ + MONDAY + " WHERE d.n <= ?";

    private RealisticDataset() {
    }

    static boolean isAvailable(Path dir) {
        return Files.isRegularFile(dir.resolve("routes.csv.gz"))
                && Files.isRegularFile(dir.resolve("trips.csv.gz"))
                && Files.isRegularFile(dir.resolve("demands.csv.gz"));
    }

    /** Loads the first {@code rows} trips and demands; the files are already shuffled. */
    static void load(JdbcTemplate jdbc, Path dir, int rows) {
        jdbc.execute((ConnectionCallback<Void>) con -> {
            try (Statement st = con.createStatement()) {
                st.execute(STAGING);
                copy(con, dir.resolve("routes.csv.gz"), "ds_routes");
                copy(con, dir.resolve("trips.csv.gz"), "ds_trips (route_id, minute_of_week, window_min, "
                        + "detour_radius_m, seats, parcel_volume_l, parcel_weight_kg, accepts_fragile)");
                copy(con, dir.resolve("demands.csv.gz"), "ds_demands (city, type, origin_lon, origin_lat, "
                        + "destination_lon, destination_lat, minute_of_week, window_min, seats, "
                        + "parcel_volume_l, parcel_weight_kg, fragile)");
                for (String insert : new String[] {INSERT_TRIPS, INSERT_DEMANDS}) {
                    try (PreparedStatement ps = con.prepareStatement(insert)) {
                        ps.setInt(1, rows);
                        ps.executeUpdate();
                    }
                }
                st.execute("DROP TABLE ds_routes, ds_trips, ds_demands");
                st.execute("ANALYZE trips");
                st.execute("ANALYZE trip_reach");
                st.execute("ANALYZE demands");
            }
            return null;
        });
    }

    private static void copy(Connection con, Path file, String target) throws SQLException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            con.unwrap(PGConnection.class).getCopyAPI()
                    .copyIn("COPY " + target + " FROM STDIN (FORMAT csv, HEADER)", in);
        } catch (IOException e) {
            throw new SQLException("cannot read " + file, e);
        }
    }
}
