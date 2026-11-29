package dev.corridormatcher.shared;

import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * A half-open interval {@code [from, to)}, persisted as {@code TSTZRANGE}. Two
 * windows are compatible when they overlap ({@code &&}), which is what lets a
 * driver say "between 7 and 8:30" and a passenger say "before 8".
 */
public record TimeWindow(OffsetDateTime from, OffsetDateTime to) {

    public TimeWindow {
        Objects.requireNonNull(from, "from is required");
        Objects.requireNonNull(to, "to is required");
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("time window must satisfy from < to");
        }
    }
}
