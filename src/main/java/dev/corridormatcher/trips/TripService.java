package dev.corridormatcher.trips;

import java.util.UUID;

/** Public entry point of the trips module. */
public interface TripService {

    /** Routes the draft's waypoints and persists the trip as PUBLISHED. */
    Trip publish(TripDraft draft);

    /** @throws TripNotFoundException when no such trip exists */
    Trip get(UUID tripId);
}
