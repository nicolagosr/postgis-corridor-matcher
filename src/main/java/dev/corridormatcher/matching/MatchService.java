package dev.corridormatcher.matching;

import java.util.UUID;

/**
 * Public contract of the match lifecycle.
 *
 * <p><strong>Lock order.</strong> Every transition locks, in this order:
 * the trip row, then the match row, then (on acceptance) the demand row. A single
 * global order is what rules out deadlocks: two transactions can wait on each
 * other only if they acquire a pair of locks in opposite orders.
 */
public interface MatchService {

    /**
     * Proposes a pair, re-validating it with the engine's own predicate.
     *
     * @throws NotACandidateException  if the pair does not satisfy the engine
     * @throws MatchAlreadyLiveException if the pair already has a live match
     */
    Match propose(UUID tripId, UUID demandId);

    /**
     * Moves a match to {@code target}. Accepting additionally verifies, under the
     * trip lock, that the demand is still available and that the load fits on
     * every segment of the route it occupies.
     *
     * @throws IllegalTransitionException  if the state machine forbids it
     * @throws CapacityExceededException   if accepting would overload any segment
     * @throws DemandUnavailableException  if the demand is no longer servable
     * @throws TripNotOpenException        if the trip is no longer accepting matches
     */
    Match transition(UUID matchId, MatchStatus target);

    Match get(UUID matchId);
}
