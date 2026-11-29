package dev.corridormatcher.demands;

import dev.corridormatcher.shared.ConflictException;
import java.util.UUID;

public class DemandNotWithdrawableException extends ConflictException {

    public DemandNotWithdrawableException(UUID demandId, String reason) {
        super("demand " + demandId + " cannot be withdrawn: " + reason);
    }

    @Override
    public String code() {
        return "DEMAND_NOT_WITHDRAWABLE";
    }
}
