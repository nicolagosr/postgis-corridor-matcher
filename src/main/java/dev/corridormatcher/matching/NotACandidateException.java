package dev.corridormatcher.matching;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

public class NotACandidateException extends ConflictException {

    public NotACandidateException(UUID tripId, UUID demandId) {
        super("demand " + demandId + " is not a candidate for trip " + tripId);
    }

    @Override
    public String code() {
        return "NOT_A_CANDIDATE";
    }
}
