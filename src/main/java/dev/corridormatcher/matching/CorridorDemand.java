package dev.corridormatcher.matching;

import java.util.List;

/**
 * Inverse demand along a prospective route: "14 passengers and 3 parcels are
 * waiting for a trip like this one". Unmatched OPEN demand is inventory, and this
 * is the query that turns it into supply.
 *
 * @param sample the first candidates in pickup order, capped by the caller
 */
public record CorridorDemand(int passengers, int parcels, List<MatchCandidate> sample) {

    public int total() {
        return passengers + parcels;
    }
}
