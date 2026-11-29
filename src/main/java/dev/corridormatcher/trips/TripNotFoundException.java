package dev.corridormatcher.trips;

import dev.corridormatcher.shared.NotFoundException;
import java.util.UUID;

public class TripNotFoundException extends NotFoundException {

    public TripNotFoundException(UUID tripId) {
        super("trip " + tripId + " does not exist");
    }
}
