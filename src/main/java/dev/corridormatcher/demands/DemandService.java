package dev.corridormatcher.demands;

import java.util.UUID;

/** Public entry point of the demands module. */
public interface DemandService {

    Demand publish(DemandDraft draft);

    /** @throws DemandNotFoundException when no such demand exists */
    Demand get(UUID demandId);

    /**
     * Withdraws an OPEN demand that is not yet committed to a trip. Live proposals
     * stay in place but can no longer be accepted, because acceptance re-reads
     * {@code available_demands} under the demand's row lock.
     *
     * @throws DemandNotWithdrawableException if the demand is committed or not OPEN
     */
    Demand withdraw(UUID demandId);
}
