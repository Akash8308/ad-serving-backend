package com.adserve.config;

import com.adserve.budget.application.ExpireReservationsUseCase;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.logging.Level;
import java.util.logging.Logger;

/** Scheduler adapter for UC-13; the interval comes from adserve.budget.expiry-sweep-interval. */
public class ReservationExpirySweeper {
    private static final Logger LOG = Logger.getLogger(ReservationExpirySweeper.class.getName());
    private final ExpireReservationsUseCase useCase;

    public ReservationExpirySweeper(ExpireReservationsUseCase useCase) {
        this.useCase = useCase;
    }

    @Scheduled(fixedDelayString = "${adserve.budget.expiry-sweep-interval}")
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
