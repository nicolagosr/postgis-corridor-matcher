package dev.corridormatcher.trips;

/**
 * What one vehicle can carry on one trip. A single trip can carry passengers and
 * parcels at the same time: this is one offer with two capacity dimensions, not
 * two products.
 *
 * @param seats   passenger seats offered; 0 for parcel-only trips
 * @param parcels cargo capacity, or {@code null} when the driver carries no parcels
 */
public record VehicleCapacity(int seats, ParcelCapacity parcels) {

    public VehicleCapacity {
        if (seats < 0) {
            throw new IllegalArgumentException("seats must be non-negative");
        }
        if (seats == 0 && parcels == null) {
            throw new IllegalArgumentException("a trip must carry passengers, parcels, or both");
        }
    }

    public static VehicleCapacity seats(int seats) {
        return new VehicleCapacity(seats, null);
    }
}
