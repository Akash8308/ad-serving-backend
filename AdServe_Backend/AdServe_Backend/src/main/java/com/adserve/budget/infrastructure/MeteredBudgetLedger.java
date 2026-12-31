package com.adserve.budget.infrastructure;

import com.adserve.budget.domain.BudgetLedger;
import com.adserve.budget.domain.BudgetLimits;
import com.adserve.budget.domain.BudgetView;
import com.adserve.budget.domain.LedgerUnavailable;
import com.adserve.budget.domain.LimitChangeResult;
import com.adserve.budget.domain.ReservationRequest;
import com.adserve.budget.domain.ReservationResult;
import com.adserve.budget.domain.SettlementResult;
import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Instant;

/**
 * Decorator that counts ledger outcomes (LLD section 9.3) without touching the ledger's behaviour:
 * adserve.ledger.reservations{result}, adserve.ledger.settlements{result}, adserve.ledger.expired.
 */
public final class MeteredBudgetLedger implements BudgetLedger {
    private final BudgetLedger delegate;
    private final Counter reserved;
    private final Counter rejected;
    private final Counter duplicate;
    private final Counter reserveUnavailable;
    private final Counter settled;
    private final Counter alreadySettled;
    private final Counter windowExpired;
    private final Counter unknown;
    private final Counter expired;

    public MeteredBudgetLedger(BudgetLedger delegate, MeterRegistry registry) {
        this.delegate = delegate;
        this.reserved = reservations(registry, "reserved");
        this.rejected = reservations(registry, "rejected");
        this.duplicate = reservations(registry, "duplicate");
        this.reserveUnavailable = reservations(registry, "unavailable");
        this.settled = settlements(registry, "settled");
        this.alreadySettled = settlements(registry, "already_settled");
        this.windowExpired = settlements(registry, "window_expired");
        this.unknown = settlements(registry, "unknown");
        this.expired = Counter.builder("adserve.ledger.expired")
                .description("Reservations released by the expiry sweep").register(registry);
    }

    @Override
    public void open(CampaignId campaignId, BudgetLimits limits) {
        delegate.open(campaignId, limits);
    }

    @Override
    public ReservationResult reserve(ReservationRequest request) {
        ReservationResult result;
        try {
            result = delegate.reserve(request);
        } catch (LedgerUnavailable e) {
            reserveUnavailable.increment();
            throw e;
        }
        switch (result) {
            case ReservationResult.Reserved r -> reserved.increment();
            case ReservationResult.Rejected r -> rejected.increment();
            case ReservationResult.Duplicate d -> duplicate.increment();
        }
        return result;
    }

    @Override
    public SettlementResult settle(ReservationId id, Instant now) {
        SettlementResult result = delegate.settle(id, now);
        switch (result) {
            case SettlementResult.Settled s -> settled.increment();
            case SettlementResult.AlreadySettled s -> alreadySettled.increment();
            case SettlementResult.NotBillable n -> {
                if (n.reason() == SettlementResult.Reason.WINDOW_EXPIRED) {
                    windowExpired.increment();
                } else {
                    unknown.increment();
                }
            }
        }
        return result;
    }

    @Override
    public int expireDue(Instant now, int batchSize) {
        int released = delegate.expireDue(now, batchSize);
        if (released > 0) {
            expired.increment(released);
        }
        return released;
    }

    @Override
    public LimitChangeResult adjustLimits(CampaignId campaignId, BudgetLimits limits, Instant now) {
        return delegate.adjustLimits(campaignId, limits, now);
    }

    @Override
    public BudgetView snapshot(CampaignId campaignId, Instant now) {
        return delegate.snapshot(campaignId, now);
    }

    private static Counter reservations(MeterRegistry registry, String result) {
        return Counter.builder("adserve.ledger.reservations").tag("result", result)
                .description("Budget reservation attempts by outcome").register(registry);
    }

    private static Counter settlements(MeterRegistry registry, String result) {
        return Counter.builder("adserve.ledger.settlements").tag("result", result)
                .description("Click settlements by outcome").register(registry);
    }
}
