package dev.corridormatcher.matching;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

public class TripNotOpenException extends ConflictException {

    public TripNotOpenException(UUID tripId) {
        super("trip " + tripId + " is not open to new commitments");
    }

    @Override
    public String code() {
        return "TRIP_NOT_OPEN";
    }
}
