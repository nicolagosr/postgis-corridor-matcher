package dev.corridormatcher.trips;

import java.math.BigDecimal;
import java.util.Objects;

/** Cargo space of a vehicle. Volume and weight always travel together. */
public record ParcelCapacity(int volumeL, BigDecimal weightKg, boolean acceptsFragile) {

    public ParcelCapacity {
        Objects.requireNonNull(weightKg, "weightKg is required");
        if (volumeL <= 0 || weightKg.signum() <= 0) {
            throw new IllegalArgumentException("parcel capacity must be positive in volume and weight");
        }
    }
}
