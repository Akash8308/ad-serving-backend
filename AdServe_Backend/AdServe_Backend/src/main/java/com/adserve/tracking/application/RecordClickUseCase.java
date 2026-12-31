package com.adserve.tracking.application;

import com.adserve.budget.domain.BudgetLedger;
import com.adserve.budget.domain.SettlementResult;
import com.adserve.tracking.domain.AttributionWindowExpired;
import com.adserve.tracking.domain.ServeNotFound;
import com.adserve.tracking.domain.TrackingToken;
import com.adserve.tracking.domain.TrackingTokenCodec;

import java.time.Clock;

/**
 * UC-10. Settles synchronously: the ledger charges exactly the reserved amount once, and (in production) writes the
 * ClickRecorded outbox row in the same transaction. A late or unknown click is rejected explicitly.
 */
public final class RecordClickUseCase {
    private final TrackingTokenCodec codec;
    private final BudgetLedger ledger;
    private final Clock clock;

    public RecordClickUseCase(TrackingTokenCodec codec, BudgetLedger ledger, Clock clock) {
        this.codec = codec;
        this.ledger = ledger;
        this.clock = clock;
    }

    public ClickOutcome record(String signedToken) {
        TrackingToken token = codec.verify(signedToken);
        SettlementResult result = ledger.settle(token.reservationId(), clock.instant());
        switch (result) {
            case SettlementResult.Settled settled -> {
                return ClickOutcome.SETTLED;
            }
            case SettlementResult.AlreadySettled already -> {
                return ClickOutcome.DUPLICATE;
            }
            case SettlementResult.NotBillable notBillable -> {
                if (notBillable.reason() == SettlementResult.Reason.WINDOW_EXPIRED) {
                    throw new AttributionWindowExpired("the attribution window for this serve has closed");
                }
                throw new ServeNotFound("no served ad matches this token");
            }
        }
    }
}
