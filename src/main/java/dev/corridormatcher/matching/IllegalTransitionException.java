package dev.corridormatcher.matching;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

public class IllegalTransitionException extends ConflictException {

    public IllegalTransitionException(UUID matchId, MatchStatus from, MatchStatus to) {
        super("match " + matchId + " cannot go from " + from + " to " + to
                + "; allowed: " + from.successors());
    }

    @Override
    public String code() {
        return "ILLEGAL_TRANSITION";
    }
}
