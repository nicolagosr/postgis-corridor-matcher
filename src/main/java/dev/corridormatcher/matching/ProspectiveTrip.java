package dev.corridormatcher.matching;

import dev.corridormatcher.routing.Route;
import dev.corridormatcher.shared.Polyline;
import dev.corridormatcher.shared.TimeWindow;
import dev.corridormatcher.trips.TripDraft;
import dev.corridormatcher.trips.VehicleCapacity;
import java.util.UUID;

/** A trip that is being considered, not published: the input of inverse demand. */
public record ProspectiveTrip(
        UUID driverId,
        Polyline route,
        TimeWindow departureWindow,
        int detourRadiusM,
        VehicleCapacity capacity) {

    public static ProspectiveTrip of(TripDraft draft, Route route) {
        return new ProspectiveTrip(draft.driverId(), route.geometry(), draft.departureWindow(),
                draft.detourRadiusM(), draft.capacity());
    }
}
