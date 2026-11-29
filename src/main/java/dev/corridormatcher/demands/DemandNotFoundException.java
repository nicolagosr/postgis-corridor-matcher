package dev.corridormatcher.demands;

import dev.corridormatcher.shared.NotFoundException;
import java.util.UUID;

public class DemandNotFoundException extends NotFoundException {

    public DemandNotFoundException(UUID demandId) {
        super("demand " + demandId + " does not exist");
    }
}
