package dev.corridormatcher.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class MatchStatusTest {

    @Test
    void happyPath() {
        assertThat(MatchStatus.PROPOSED.canTransitionTo(MatchStatus.ACCEPTED)).isTrue();
        assertThat(MatchStatus.ACCEPTED.canTransitionTo(MatchStatus.COMPLETED)).isTrue();
    }

    @Test
    void proposedCanBeDeclinedEitherWay() {
        assertThat(MatchStatus.PROPOSED.successors())
                .containsExactlyInAnyOrder(MatchStatus.ACCEPTED, MatchStatus.REJECTED, MatchStatus.CANCELLED);
    }

    @Test
    void acceptedCannotBeRejectedOrCompletedTwice() {
        assertThat(MatchStatus.ACCEPTED.canTransitionTo(MatchStatus.REJECTED)).isFalse();
        assertThat(MatchStatus.ACCEPTED.canTransitionTo(MatchStatus.ACCEPTED)).isFalse();
        assertThat(MatchStatus.PROPOSED.canTransitionTo(MatchStatus.COMPLETED)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = MatchStatus.class, names = {"REJECTED", "CANCELLED", "COMPLETED", "NO_SHOW"})
    void terminalStatesHaveNoSuccessors(MatchStatus terminal) {
        assertThat(terminal.isTerminal()).isTrue();
        EnumSet.allOf(MatchStatus.class).forEach(s -> assertThat(terminal.canTransitionTo(s)).isFalse());
    }

    @Test
    void onlyAcceptedOccupiesCapacity() {
        assertThat(EnumSet.allOf(MatchStatus.class).stream().filter(MatchStatus::occupiesCapacity))
                .containsExactly(MatchStatus.ACCEPTED);
    }
}
