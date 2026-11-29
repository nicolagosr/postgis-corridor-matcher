package dev.corridormatcher.demands;

import java.math.BigDecimal;
import java.util.Objects;

/** A parcel. Volume and weight are additive per segment; fragility is a vehicle property. */
public record ParcelLoad(int volumeL, BigDecimal weightKg, boolean fragile) implements Load {

    public ParcelLoad {
        Objects.requireNonNull(weightKg, "weightKg is required");
        if (volumeL <= 0 || weightKg.signum() <= 0) {
            throw new IllegalArgumentException("a parcel must have positive volume and weight");
        }
    }

    @Override
    public DemandType type() {
        return DemandType.PARCEL;
    }
}
