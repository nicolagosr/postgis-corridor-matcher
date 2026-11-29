package dev.corridormatcher.demands;

import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.TimeWindow;
import java.util.Objects;
import java.util.UUID;

public record DemandDraft(
        UUID requesterId,
        GeoPoint origin,
        GeoPoint destination,
        TimeWindow window,
        Load load) {

    public DemandDraft {
        Objects.requireNonNull(requesterId, "requesterId is required");
        Objects.requireNonNull(origin, "origin is required");
        Objects.requireNonNull(destination, "destination is required");
        Objects.requireNonNull(window, "window is required");
        Objects.requireNonNull(load, "load is required");
        if (origin.equals(destination)) {
            throw new IllegalArgumentException("origin and destination must differ");
        }
    }
}
