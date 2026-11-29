package dev.corridormatcher.matching;

import java.util.EnumSet;
import java.util.Set;

/**
 * The match state machine. Transitions are declared here once; the service
 * validates against this table while holding the row lock, so two concurrent
 * transitions of the same match can never both succeed.
 *
 * <pre>
 *   PROPOSED ──► ACCEPTED ──► COMPLETED
 *      │            │    └──► NO_SHOW
 *      │            └───────► CANCELLED
 *      ├──────────► REJECTED
 *      └──────────► CANCELLED
 * </pre>
 */
public enum MatchStatus {
    PROPOSED,
    ACCEPTED,
    REJECTED,
    CANCELLED,
    COMPLETED,
    NO_SHOW;

    public Set<MatchStatus> successors() {
        return switch (this) {
            case PROPOSED -> EnumSet.of(ACCEPTED, REJECTED, CANCELLED);
            case ACCEPTED -> EnumSet.of(COMPLETED, NO_SHOW, CANCELLED);
            case REJECTED, CANCELLED, COMPLETED, NO_SHOW -> EnumSet.noneOf(MatchStatus.class);
        };
    }

    public boolean canTransitionTo(MatchStatus target) {
        return successors().contains(target);
    }

    public boolean isTerminal() {
        return successors().isEmpty();
    }

    /** Statuses that consume vehicle capacity along their segment. */
    public boolean occupiesCapacity() {
        return this == ACCEPTED;
    }
}
