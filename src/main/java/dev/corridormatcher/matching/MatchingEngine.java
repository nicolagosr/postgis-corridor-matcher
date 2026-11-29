package dev.corridormatcher.matching;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public contract of the spatial matching engine. Read-only: it never mutates
 * state, and a demand that does not match stays OPEN as inventory.
 *
 * <p>A demand {@code d} is a candidate for a trip {@code t} iff all hold:
 * <ol>
 *   <li>{@code t} is PUBLISHED and its departure window has not ended;</li>
 *   <li>{@code d} is in {@code available_demands} (OPEN, not expired, not committed);</li>
 *   <li>their time windows overlap;</li>
 *   <li>{@code d} was not requested by {@code t}'s driver;</li>
 *   <li>origin and destination are within {@code t.detour_radius_m} metres of the
 *       route, measured geodesically;</li>
 *   <li>the origin projects strictly before the destination along the route
 *       (direction of travel);</li>
 *   <li>the empty vehicle can carry the load: seats for passengers; volume,
 *       weight and fragility for parcels.</li>
 * </ol>
 * Every method evaluates that same definition; only the anchored side changes.
 */
public interface MatchingEngine {

    /** Candidates for a trip, in pickup order along the route. */
    List<MatchCandidate> findCandidatesForTrip(UUID tripId);

    /** Trips that can serve a demand, least total detour first. */
    List<MatchCandidate> findTripsForDemand(UUID demandId);

    /** The pair's metrics if — and only if — it satisfies the definition. */
    Optional<MatchCandidate> evaluate(UUID tripId, UUID demandId);

    /**
     * Inverse demand: what the engine <em>would</em> match if this trip were
     * published right now.
     *
     * @param sampleSize maximum number of candidates returned in the sample;
     *                   counts always cover all of them
     */
    CorridorDemand findDemandAlongRoute(ProspectiveTrip trip, int sampleSize);
}
