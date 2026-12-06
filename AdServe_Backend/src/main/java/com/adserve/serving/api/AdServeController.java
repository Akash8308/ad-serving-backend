package com.adserve.serving.api;

import com.adserve.api.security.PublisherAuthenticator;
import com.adserve.serving.application.ServeAdUseCase;
import com.adserve.serving.domain.AdRequest;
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

    public AdServeController(ServeAdUseCase serveAd, PublisherAuthenticator authenticator) {
        this.serveAd = serveAd;
        this.authenticator = authenticator;
    }

    @PostMapping("/serve")
    public Object serve(@RequestHeader(value = "X-Publisher-Key", required = false) String publisherKey,
                        @RequestBody ServeRequest request) {
        String publisher = authenticator.authenticate(publisherKey);
        AdRequest adRequest = ServeApiMapper.toAdRequest(publisher, request);
        return ServeApiMapper.toResponse(serveAd.serve(adRequest));
    }
}
