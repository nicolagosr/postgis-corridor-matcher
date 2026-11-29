package dev.corridormatcher.matching;

import dev.corridormatcher.shared.NotFoundException;
import java.util.UUID;

public class MatchNotFoundException extends NotFoundException {

    public MatchNotFoundException(UUID matchId) {
        super("match " + matchId + " does not exist");
    }
}
