package dev.corridormatcher.matching;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Match(
        UUID id,
        UUID tripId,
        UUID demandId,
        MatchStatus status,
        double pickupFraction,
        double dropoffFraction,
        int pickupDetourM,
        int dropoffDetourM,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
