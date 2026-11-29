package dev.corridormatcher.matching;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

/** Accepting would overload at least one segment of the route. */
public class CapacityExceededException extends ConflictException {

    private final String dimension;

    public CapacityExceededException(UUID matchId, String dimension, Number peak, Number need, Number capacity) {
        super("accepting match " + matchId + " exceeds " + dimension + " capacity: peak load "
                + peak + " + " + need + " > " + capacity + " on its segment");
        this.dimension = dimension;
    }

    public String dimension() {
        return dimension;
    }

    @Override
    public String code() {
        return "CAPACITY_EXCEEDED";
    }
}
