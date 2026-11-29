package dev.corridormatcher.matching;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

public class MatchAlreadyLiveException extends ConflictException {

    public MatchAlreadyLiveException(UUID tripId, UUID demandId) {
        super("trip " + tripId + " and demand " + demandId + " already have a live match");
    }

    @Override
    public String code() {
        return "MATCH_ALREADY_LIVE";
    }
}
