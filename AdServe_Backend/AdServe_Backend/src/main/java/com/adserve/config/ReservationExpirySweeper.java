package com.adserve.config;

import com.adserve.budget.application.ExpireReservationsUseCase;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Scheduler adapter for UC-13. Registered by {@link SchedulingConfig} with adserve.budget.expiry-sweep-interval
 * (a Duration such as "30s"; {@code @Scheduled(fixedDelayString)} cannot parse that form, hence no annotation here).
 */
public class ReservationExpirySweeper {
    private static final Logger LOG = Logger.getLogger(ReservationExpirySweeper.class.getName());
    private final ExpireReservationsUseCase useCase;

    public ReservationExpirySweeper(ExpireReservationsUseCase useCase) {
        this.useCase = useCase;
    }

    public void sweep() {
        try {
            int released = useCase.sweep();
            if (released > 0) {
                LOG.fine(() -> "released " + released + " expired reservation(s)");
            }
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "reservation expiry sweep failed; will retry on the next run", e);
        }
    }
}
