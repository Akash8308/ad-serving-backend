package com.adserve.tracking.api;

import com.adserve.tracking.application.ClickOutcome;
import com.adserve.tracking.application.ImpressionReceipt;
import com.adserve.tracking.application.RecordClickUseCase;
import com.adserve.tracking.application.RecordImpressionUseCase;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** UC-09 and UC-10. Authorized by possession of a valid signed tracking token, not by an API key. */
@RestController
@RequestMapping("/api/v1/events")
public class TrackingController {
    private final RecordImpressionUseCase recordImpression;
    private final RecordClickUseCase recordClick;

    public TrackingController(RecordImpressionUseCase recordImpression, RecordClickUseCase recordClick) {
        this.recordImpression = recordImpression;
        this.recordClick = recordClick;
    }

    @PostMapping("/impressions")
    public ResponseEntity<ImpressionResponse> impression(@RequestBody TokenRequest request) {
        ImpressionReceipt receipt = recordImpression.record(request == null ? null : request.token());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new ImpressionResponse(receipt.eventId(), "ACCEPTED"));
    }

    @PostMapping("/clicks")
    public ClickResponse click(@RequestBody TokenRequest request) {
        ClickOutcome outcome = recordClick.record(request == null ? null : request.token());
        return new ClickResponse(outcome.name());
    }
}
