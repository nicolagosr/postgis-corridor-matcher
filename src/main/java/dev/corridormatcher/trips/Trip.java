package dev.corridormatcher.trips;

import dev.corridormatcher.shared.Polyline;
import dev.corridormatcher.shared.TimeWindow;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A published trip, as persisted. Immutable once published, except for its status. */
public record Trip(
        UUID id,
        UUID driverId,
        Polyline route,
        int routeDistanceM,
        int routeDurationS,
        TimeWindow departureWindow,
        int detourRadiusM,
        VehicleCapacity capacity,
        TripStatus status,
        OffsetDateTime createdAt) {
}
