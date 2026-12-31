package com.adserve.budget.application;

import com.adserve.budget.domain.BudgetLedger;

import java.time.Clock;

/**
 * UC-13. Releases funds held by reservations whose attribution window has passed. Sweeps in batches until a batch comes
 * back short, so a backlog drains in one run. Safe to run on every instance at once.
 */
public final class ExpireReservationsUseCase {
    private final BudgetLedger ledger;
    private final Clock clock;
    private final int batchSize;

    public ExpireReservationsUseCase(BudgetLedger ledger, Clock clock, int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        this.ledger = ledger;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /** @return total number of reservations released */
    public int sweep() {
        int total = 0;
        int released;
        do {
            released = ledger.expireDue(clock.instant(), batchSize);
            total += released;
        } while (released == batchSize);
        return total;
    }
}
