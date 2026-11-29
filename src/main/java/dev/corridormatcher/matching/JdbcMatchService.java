package dev.corridormatcher.matching;

import dev.corridormatcher.demands.DemandService;
import dev.corridormatcher.trips.TripService;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Match lifecycle with pessimistic, totally ordered locking.
 *
 * <p>Locks are {@code FOR NO KEY UPDATE}, not {@code FOR UPDATE}: inserting a
 * proposal takes {@code FOR KEY SHARE} on the referenced trip and demand (foreign
 * key checks), and {@code FOR UPDATE} would make every proposal queue behind an
 * in-flight acceptance for no reason. {@code NO KEY UPDATE} still conflicts with
 * itself, which is all the serialisation acceptance needs.
 */
@Service
class JdbcMatchService implements MatchService {

    private static final String SELECT_MATCH = """
            SELECT id, trip_id, demand_id, status, pickup_fraction, dropoff_fraction,
                   pickup_detour_m, dropoff_detour_m, created_at, updated_at
              FROM matches
            """;

    private static final RowMapper<Match> MAPPER = (rs, n) -> new Match(
            rs.getObject("id", UUID.class),
            rs.getObject("trip_id", UUID.class),
            rs.getObject("demand_id", UUID.class),
            MatchStatus.valueOf(rs.getString("status")),
            rs.getDouble("pickup_fraction"),
            rs.getDouble("dropoff_fraction"),
            rs.getInt("pickup_detour_m"),
            rs.getInt("dropoff_detour_m"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    /**
     * Peak load on the incoming match's segment, per dimension.
     *
     * <p>Occupancy along a route is a step function: every accepted match adds its
     * load on the half-open interval {@code [pickup, dropoff)}. Half-open is what
     * lets one seat serve A→B and then B→C. The maximum of a step function over an
     * interval is attained at one of its rising edges, so it is enough to evaluate
     * the load at a finite set of breakpoints: the incoming pickup, plus every
     * accepted pickup that falls strictly inside the incoming segment.
     *
     * <p>Peaks are computed per dimension because the seat peak and the volume peak
     * can occur at different points of the segment.
     */
    static final String OCCUPANCY = """
            WITH incoming AS (
                SELECT m.id, m.trip_id,
                       m.pickup_fraction                    AS p,
                       m.dropoff_fraction                   AS d,
                       COALESCE(dem.seats_needed, 0)        AS seats,
                       COALESCE(dem.parcel_volume_l, 0)     AS vol,
                       COALESCE(dem.parcel_weight_kg, 0)    AS kg
                  FROM matches m
                  JOIN demands dem ON dem.id = m.demand_id
                 WHERE m.id = ?
            ),
            committed AS (
                SELECT m.pickup_fraction                    AS p,
                       m.dropoff_fraction                   AS d,
                       COALESCE(dem.seats_needed, 0)        AS seats,
                       COALESCE(dem.parcel_volume_l, 0)     AS vol,
                       COALESCE(dem.parcel_weight_kg, 0)    AS kg
                  FROM matches m
                  JOIN demands dem ON dem.id = m.demand_id
                  JOIN incoming i  ON i.trip_id = m.trip_id AND m.id <> i.id
                 WHERE m.status = 'ACCEPTED'
                   -- only segments that share some stretch with the incoming one
                   AND m.pickup_fraction  < i.d
                   AND m.dropoff_fraction > i.p
            ),
            breakpoints AS (
                SELECT i.p AS x FROM incoming i
                UNION
                SELECT c.p FROM committed c, incoming i WHERE c.p > i.p
            ),
            load_at AS (
                SELECT b.x,
                       COALESCE(SUM(c.seats), 0) AS seats,
                       COALESCE(SUM(c.vol), 0)   AS vol,
                       COALESCE(SUM(c.kg), 0)    AS kg
                  FROM breakpoints b
                  LEFT JOIN committed c ON c.p <= b.x AND c.d > b.x
                 GROUP BY b.x
            )
            SELECT i.seats                                  AS need_seats,
                   i.vol                                    AS need_vol,
                   i.kg                                     AS need_kg,
                   (SELECT MAX(seats) FROM load_at)         AS peak_seats,
                   (SELECT MAX(vol)   FROM load_at)         AS peak_vol,
                   (SELECT MAX(kg)    FROM load_at)         AS peak_kg,
                   t.seats_total                            AS cap_seats,
                   COALESCE(t.parcel_volume_l, 0)           AS cap_vol,
                   COALESCE(t.parcel_weight_kg, 0)          AS cap_kg
              FROM incoming i
              JOIN trips t ON t.id = i.trip_id
            """;

    private final JdbcTemplate jdbc;
    private final MatchingEngine engine;
    private final TripService trips;
    private final DemandService demands;

    JdbcMatchService(JdbcTemplate jdbc, MatchingEngine engine, TripService trips, DemandService demands) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.trips = trips;
        this.demands = demands;
    }

    @Override
    @Transactional
    public Match propose(UUID tripId, UUID demandId) {
        // 404s first, so "not a candidate" is never a disguised "does not exist".
        trips.get(tripId);
        demands.get(demandId);
        MatchCandidate c = engine.evaluate(tripId, demandId)
                .orElseThrow(() -> new NotACandidateException(tripId, demandId));
        try {
            UUID id = jdbc.queryForObject("""
                    INSERT INTO matches (trip_id, demand_id, pickup_fraction, dropoff_fraction,
                                         pickup_detour_m, dropoff_detour_m)
                    VALUES (?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, UUID.class, tripId, demandId, c.pickupFraction(), c.dropoffFraction(),
                    c.pickupDetourM(), c.dropoffDetourM());
            return get(id);
        } catch (DuplicateKeyException e) {
            throw new MatchAlreadyLiveException(tripId, demandId);
        }
    }

    @Override
    @Transactional
    public Match transition(UUID matchId, MatchStatus target) {
        // Lock 1/3: the trip. Every transition that can change a trip's occupancy
        // serialises here, so concurrent acceptances see each other's commits.
        TripLock trip = jdbc.query("""
                        SELECT t.id, t.status = 'PUBLISHED' AND upper(t.departure_window) > now() AS open
                          FROM trips t
                          JOIN matches m ON m.trip_id = t.id
                         WHERE m.id = ?
                           FOR NO KEY UPDATE OF t
                        """, (rs, n) -> new TripLock(rs.getObject("id", UUID.class), rs.getBoolean("open")),
                        matchId).stream()
                .findFirst()
                .orElseThrow(() -> new MatchNotFoundException(matchId));

        // Lock 2/3: the match itself. Re-read under the lock: the status we
        // validate against is the one that will be overwritten.
        Match current = jdbc.query(SELECT_MATCH + " WHERE id = ? FOR NO KEY UPDATE", MAPPER, matchId)
                .getFirst();
        if (!current.status().canTransitionTo(target)) {
            throw new IllegalTransitionException(matchId, current.status(), target);
        }

        if (target == MatchStatus.ACCEPTED) {
            if (!trip.open()) {
                throw new TripNotOpenException(trip.id());
            }
            verifyDemandStillAvailable(current.demandId());
            verifyCapacity(matchId);
        }

        try {
            jdbc.update("UPDATE matches SET status = ?, updated_at = clock_timestamp() WHERE id = ?",
                    target.name(), matchId);
        } catch (DuplicateKeyException e) {
            // uq_matches_demand_committed. Unreachable while the demand lock is held,
            // kept as a backstop: the database, not this class, is the last word.
            throw new DemandUnavailableException(current.demandId());
        }
        return get(matchId);
    }

    @Override
    @Transactional(readOnly = true)
    public Match get(UUID matchId) {
        return jdbc.query(SELECT_MATCH + " WHERE id = ?", MAPPER, matchId).stream()
                .findFirst()
                .orElseThrow(() -> new MatchNotFoundException(matchId));
    }

    private void verifyDemandStillAvailable(UUID demandId) {
        // Lock 3/3: the demand. Two drivers accepting the same demand hold
        // different trip locks; this is where they meet. The loser re-reads the
        // view after the winner commits and sees the demand as committed.
        jdbc.query("SELECT 1 FROM demands WHERE id = ? FOR NO KEY UPDATE", rs -> null, demandId);
        Boolean available = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM available_demands WHERE id = ?)", Boolean.class, demandId);
        if (!Boolean.TRUE.equals(available)) {
            throw new DemandUnavailableException(demandId);
        }
    }

    private void verifyCapacity(UUID matchId) {
        jdbc.query(OCCUPANCY, rs -> {
            check(matchId, "seat", rs.getInt("peak_seats"), rs.getInt("need_seats"), rs.getInt("cap_seats"));
            check(matchId, "parcel volume", rs.getBigDecimal("peak_vol"), rs.getBigDecimal("need_vol"),
                    rs.getBigDecimal("cap_vol"));
            check(matchId, "parcel weight", rs.getBigDecimal("peak_kg"), rs.getBigDecimal("need_kg"),
                    rs.getBigDecimal("cap_kg"));
        }, matchId);
    }

    private static void check(UUID matchId, String dimension, int peak, int need, int capacity) {
        if (need > 0 && peak + need > capacity) {
            throw new CapacityExceededException(matchId, dimension, peak, need, capacity);
        }
    }

    private static void check(UUID matchId, String dimension, BigDecimal peak, BigDecimal need, BigDecimal capacity) {
        if (need.signum() > 0 && peak.add(need).compareTo(capacity) > 0) {
            throw new CapacityExceededException(matchId, dimension, peak, need, capacity);
        }
    }

    private record TripLock(UUID id, boolean open) {
    }
}
