package com.adserve.analytics.api;

import com.adserve.analytics.application.GetCampaignAnalyticsUseCase;
import com.adserve.api.security.AdvertiserAuthenticator;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** UC-12. Dates are ISO yyyy-MM-dd (UTC days); both are optional and default to the last seven days. */
@RestController
@RequestMapping("/api/v1/campaigns")
public class AnalyticsController {
    private final GetCampaignAnalyticsUseCase analytics;
    private final AdvertiserAuthenticator authenticator;

    public AnalyticsController(GetCampaignAnalyticsUseCase analytics, AdvertiserAuthenticator authenticator) {
        this.analytics = analytics;
        this.authenticator = authenticator;
    }

    @GetMapping("/{id}/analytics")
    public AnalyticsResponse get(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id,
            @RequestParam(value = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(value = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        AdvertiserId advertiser = authenticator.authenticate(authorization);
        return AnalyticsApiMapper.toResponse(analytics.get(advertiser, CampaignId.of(id), from, to));
    }
}
