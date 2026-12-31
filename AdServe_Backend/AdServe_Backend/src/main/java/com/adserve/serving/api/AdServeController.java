package com.adserve.serving.api;

import com.adserve.api.security.PublisherAuthenticator;
import com.adserve.ops.ServeMetrics;
import com.adserve.serving.application.ServeAdUseCase;
import com.adserve.serving.domain.AdRequest;
import com.adserve.serving.domain.ServeOutcome;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** UC-08. Always answers 200 for business outcomes (including NO_FILL); only bad input or bad credentials are HTTP errors. */
@RestController
@RequestMapping("/api/v1/ads")
public class AdServeController {
    private final ServeAdUseCase serveAd;
    private final PublisherAuthenticator authenticator;
    private final ServeMetrics metrics;

    public AdServeController(ServeAdUseCase serveAd, PublisherAuthenticator authenticator, ServeMetrics metrics) {
        this.serveAd = serveAd;
        this.authenticator = authenticator;
        this.metrics = metrics;
    }

    @PostMapping("/serve")
    public Object serve(@RequestHeader(value = "X-Publisher-Key", required = false) String publisherKey,
                        @RequestBody ServeRequest request) {
        long start = System.nanoTime();
        try {
            String publisher = authenticator.authenticate(publisherKey);
            AdRequest adRequest = ServeApiMapper.toAdRequest(publisher, request);
            ServeOutcome outcome = serveAd.serve(adRequest);
            metrics.record(outcome, System.nanoTime() - start);
            return ServeApiMapper.toResponse(outcome);
        } catch (RuntimeException e) {
            metrics.recordError(System.nanoTime() - start);
            throw e;
        }
    }
}
