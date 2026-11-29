package dev.corridormatcher.demands;

import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.TimeWindow;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class JdbcDemandService implements DemandService {

    private static final String SELECT = """
            SELECT id, requester_id, type,
                   ST_AsText(origin_point) AS origin_wkt,
                   ST_AsText(destination_point) AS destination_wkt,
                   lower(time_window) AS window_from,
                   upper(time_window) AS window_to,
                   seats_needed, parcel_volume_l, parcel_weight_kg, parcel_is_fragile,
                   status, created_at
              FROM demands
            """;

    private static final RowMapper<Demand> MAPPER = (rs, n) -> {
        Load load = switch (DemandType.valueOf(rs.getString("type"))) {
            case PASSENGER -> new PassengerLoad(rs.getInt("seats_needed"));
            case PARCEL -> new ParcelLoad(rs.getInt("parcel_volume_l"),
                    rs.getBigDecimal("parcel_weight_kg"), rs.getBoolean("parcel_is_fragile"));
        };
        return new Demand(
                rs.getObject("id", UUID.class),
                rs.getObject("requester_id", UUID.class),
                GeoPoint.fromWkt(rs.getString("origin_wkt")),
                GeoPoint.fromWkt(rs.getString("destination_wkt")),
                new TimeWindow(rs.getObject("window_from", OffsetDateTime.class),
                        rs.getObject("window_to", OffsetDateTime.class)),
                load,
                DemandStatus.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class));
    };

    private final JdbcTemplate jdbc;

    JdbcDemandService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public Demand publish(DemandDraft draft) {
        Integer seats = null;
        Integer volume = null;
        java.math.BigDecimal weight = null;
        Boolean fragile = null;
        switch (draft.load()) {
            case PassengerLoad p -> seats = p.seats();
            case ParcelLoad p -> {
                volume = p.volumeL();
                weight = p.weightKg();
                fragile = p.fragile();
            }
        }
        UUID id = jdbc.queryForObject("""
                INSERT INTO demands (requester_id, type, origin_point, destination_point, time_window,
                                     seats_needed, parcel_volume_l, parcel_weight_kg, parcel_is_fragile)
                VALUES (?, ?,
                        ST_SetSRID(ST_MakePoint(?, ?), 4326),
                        ST_SetSRID(ST_MakePoint(?, ?), 4326),
                        tstzrange(?::timestamptz, ?::timestamptz, '[)'),
                        ?, ?, ?, ?)
                RETURNING id
                """, UUID.class,
                draft.requesterId(), draft.load().type().name(),
                draft.origin().lon(), draft.origin().lat(),
                draft.destination().lon(), draft.destination().lat(),
                draft.window().from(), draft.window().to(),
                seats, volume, weight, fragile);
        return get(id);
    }

    @Override
    @Transactional(readOnly = true)
    public Demand get(UUID demandId) {
        return jdbc.query(SELECT + " WHERE id = ?", MAPPER, demandId).stream()
                .findFirst()
                .orElseThrow(() -> new DemandNotFoundException(demandId));
    }

    @Override
    @Transactional
    public Demand withdraw(UUID demandId) {
        // Same row lock that acceptance takes last (trip -> match -> demand), so a
        // withdrawal and an acceptance of the same demand serialise cleanly.
        String status = jdbc.query("SELECT status FROM demands WHERE id = ? FOR UPDATE",
                        (rs, n) -> rs.getString(1), demandId).stream()
                .findFirst()
                .orElseThrow(() -> new DemandNotFoundException(demandId));
        if (!DemandStatus.OPEN.name().equals(status)) {
            throw new DemandNotWithdrawableException(demandId, "status is " + status);
        }
        Boolean committed = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM matches
                                WHERE demand_id = ? AND status IN ('ACCEPTED', 'COMPLETED', 'NO_SHOW'))
                """, Boolean.class, demandId);
        if (Boolean.TRUE.equals(committed)) {
            throw new DemandNotWithdrawableException(demandId, "it is already committed to a trip");
        }
        jdbc.update("UPDATE demands SET status = 'WITHDRAWN' WHERE id = ?", demandId);
        return get(demandId);
    }
}
