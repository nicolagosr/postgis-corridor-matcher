package dev.corridormatcher.demands;

import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.TimeWindow;
import java.time.OffsetDateTime;
import java.util.UUID;

public record Demand(
        UUID id,
        UUID requesterId,
        GeoPoint origin,
        GeoPoint destination,
        TimeWindow window,
        Load load,
        DemandStatus status,
        OffsetDateTime createdAt) {

    public DemandType type() {
        return load.type();
    }
}
