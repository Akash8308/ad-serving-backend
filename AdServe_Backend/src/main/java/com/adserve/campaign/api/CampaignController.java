package com.adserve.campaign.api;

import com.adserve.api.security.AdvertiserAuthenticator;
import com.adserve.campaign.application.CreateCampaignUseCase;
import com.adserve.campaign.application.ManageCampaignUseCase;
import com.adserve.campaign.domain.Campaign;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.function.BiFunction;

/** Advertiser-facing campaign management (UC-01 .. UC-07). Thin: authenticate, map, call the use case, map back. */
@RestController
@RequestMapping("/api/v1/campaigns")
public class CampaignController {
    private final CreateCampaignUseCase createCampaign;
    private final ManageCampaignUseCase manageCampaign;
    private final AdvertiserAuthenticator authenticator;

    public CampaignController(CreateCampaignUseCase createCampaign, ManageCampaignUseCase manageCampaign,
                              AdvertiserAuthenticator authenticator) {
        this.createCampaign = createCampaign;
        this.manageCampaign = manageCampaign;
        this.authenticator = authenticator;
    }

    @PostMapping
    public ResponseEntity<CampaignResponse> create(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody CampaignRequest request) {
        AdvertiserId advertiser = authenticator.authenticate(authorization);
        Campaign created = createCampaign.create(CampaignApiMapper.toCreateCommand(advertiser, request));
        CampaignResponse body = view(advertiser, created.id());
        return ResponseEntity.created(URI.create("/api/v1/campaigns/" + created.id())).body(body);
    }

    @GetMapping("/{id}")
    public CampaignResponse get(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id) {
        AdvertiserId advertiser = authenticator.authenticate(authorization);
        return view(advertiser, CampaignId.of(id));
    }

    @PutMapping("/{id}")
    public CampaignResponse update(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id, @RequestBody CampaignRequest request) {
        AdvertiserId advertiser = authenticator.authenticate(authorization);
        CampaignId campaignId = CampaignId.of(id);
        manageCampaign.update(CampaignApiMapper.toUpdateCommand(advertiser, campaignId, request));
        return view(advertiser, campaignId);
    }

    @PostMapping("/{id}/activate")
    public CampaignResponse activate(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id) {
        return transition(authorization, id, manageCampaign::activate);
    }

    @PostMapping("/{id}/pause")
    public CampaignResponse pause(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id) {
        return transition(authorization, id, manageCampaign::pause);
    }

    @PostMapping("/{id}/resume")
    public CampaignResponse resume(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id) {
        return transition(authorization, id, manageCampaign::resume);
    }

    @PostMapping("/{id}/complete")
    public CampaignResponse complete(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id) {
        return transition(authorization, id, manageCampaign::complete);
    }

    private CampaignResponse transition(String authorization, String id,
                                        BiFunction<AdvertiserId, CampaignId, Campaign> action) {
        AdvertiserId advertiser = authenticator.authenticate(authorization);
        CampaignId campaignId = CampaignId.of(id);
        action.apply(advertiser, campaignId);
        return view(advertiser, campaignId);
    }

    private CampaignResponse view(AdvertiserId advertiser, CampaignId id) {
        return CampaignApiMapper.toResponse(manageCampaign.get(advertiser, id));
    }
}
