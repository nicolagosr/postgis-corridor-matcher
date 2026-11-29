package dev.corridormatcher.demands;

/** One booking of {@code seats} seats travelling together. */
public record PassengerLoad(int seats) implements Load {

    public PassengerLoad {
        if (seats < 1) {
            throw new IllegalArgumentException("a passenger demand needs at least one seat");
        }
    }

    @Override
    public DemandType type() {
        return DemandType.PASSENGER;
    }
}
