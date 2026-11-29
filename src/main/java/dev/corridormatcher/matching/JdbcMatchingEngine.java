package dev.corridormatcher.matching;

import dev.corridormatcher.demands.DemandType;
import dev.corridormatcher.trips.ParcelCapacity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * PostGIS implementation with native SQL. No ORM on purpose: the engine is
 * ST_DWithin, ST_LineLocatePoint and functional GiST indexes, and the plan the
 * optimiser picks is part of the contract (see QueryPlanIT).
 */
@Repository
class JdbcMatchingEngine implements MatchingEngine {

    static final RowMapper<MatchCandidate> MAPPER = (rs, n) -> new MatchCandidate(
            rs.getObject("trip_id", UUID.class),
            rs.getObject("demand_id", UUID.class),
            DemandType.valueOf(rs.getString("demand_type")),
            rs.getInt("pickup_detour_m"),
            rs.getInt("dropoff_detour_m"),
            rs.getDouble("pickup_fraction"),
            rs.getDouble("dropoff_fraction"));

    private final JdbcTemplate jdbc;

    JdbcMatchingEngine(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public List<MatchCandidate> findCandidatesForTrip(UUID tripId) {
        return jdbc.query(MatchingSql.BY_TRIP, MAPPER, tripId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MatchCandidate> findTripsForDemand(UUID demandId) {
        return jdbc.query(MatchingSql.BY_DEMAND, MAPPER, demandId);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<MatchCandidate> evaluate(UUID tripId, UUID demandId) {
        return jdbc.query(MatchingSql.BY_PAIR, MAPPER, tripId, demandId).stream().findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public CorridorDemand findDemandAlongRoute(ProspectiveTrip trip, int sampleSize) {
        List<MatchCandidate> all = jdbc.query(MatchingSql.PROSPECTIVE_TRIP, MAPPER, prospectiveArgs(trip));
        int passengers = (int) all.stream().filter(c -> c.demandType() == DemandType.PASSENGER).count();
        return new CorridorDemand(passengers, all.size() - passengers,
                all.subList(0, Math.min(Math.max(sampleSize, 0), all.size())));
    }

    /** Bind order of {@link MatchingSql#FROM_PROSPECTIVE_TRIP}. */
    static Object[] prospectiveArgs(ProspectiveTrip trip) {
        ParcelCapacity parcels = trip.capacity().parcels();
        return new Object[] {
                trip.driverId(),
                trip.route().toWkt(),
                trip.departureWindow().from(),
                trip.departureWindow().to(),
                trip.detourRadiusM(),
                trip.capacity().seats(),
                parcels == null ? null : parcels.volumeL(),
                parcels == null ? null : parcels.weightKg(),
                parcels != null && parcels.acceptsFragile()
        };
    }
}
