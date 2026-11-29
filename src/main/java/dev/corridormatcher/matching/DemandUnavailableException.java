package dev.corridormatcher.matching;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

public class DemandUnavailableException extends ConflictException {

    public DemandUnavailableException(UUID demandId) {
        super("demand " + demandId + " is no longer available (withdrawn, expired or committed elsewhere)");
    }

    @Override
    public String code() {
        return "DEMAND_UNAVAILABLE";
    }
}
