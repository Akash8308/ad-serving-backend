package com.adserve.api;

import com.adserve.api.security.ConfiguredPublisherAuthenticator;
import com.adserve.api.security.DevTokenAdvertiserAuthenticator;
import com.adserve.api.security.RejectAllAdvertiserAuthenticator;
import com.adserve.budget.domain.AdSnapshot;
import com.adserve.budget.domain.BudgetBelowCommitted;
import com.adserve.budget.domain.LedgerUnavailable;
import com.adserve.campaign.api.AdDto;
import com.adserve.campaign.api.CampaignApiMapper;
import com.adserve.campaign.api.CampaignRequest;
import com.adserve.campaign.api.TargetingDto;
import com.adserve.campaign.application.CreateCampaignCommand;
import com.adserve.campaign.application.UpdateCampaignCommand;
import com.adserve.campaign.domain.CampaignNotFound;
import com.adserve.campaign.domain.CampaignNotResumable;
import com.adserve.campaign.domain.ConcurrentModification;
import com.adserve.campaign.domain.InvalidStateTransition;
import com.adserve.serving.api.FilledResponse;
import com.adserve.serving.api.NoFillResponse;
import com.adserve.serving.api.ServeApiMapper;
import com.adserve.serving.api.ServeRequest;
import com.adserve.serving.domain.AdRequest;
import com.adserve.serving.domain.CandidateSourceUnavailable;
import com.adserve.serving.domain.NoFillReason;
import com.adserve.serving.domain.ServeOutcome;
import com.adserve.shared.AdId;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import com.adserve.shared.ValidationException;
import com.adserve.tracking.domain.AttributionWindowExpired;
import com.adserve.tracking.domain.EventBusUnavailable;
import com.adserve.tracking.domain.InvalidTrackingToken;
import com.adserve.tracking.domain.ServeNotFound;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.adserve.testsupport.TestData.ADVERTISER;
import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiLayerTest {

    // ------------------------------------------------------------------ error catalog (design 10.2)

    private static void expect(Throwable t, int status, String code) {
        ApiError e = ApiErrorMapper.map(t);
        assertEquals(status, e.status());
        assertEquals(code, e.code());
    }

    @Test
    void everyKnownFailureMapsToItsDocumentedStatusAndCode() {
        expect(new ValidationException("x"), 400, "VALIDATION_FAILED");
        expect(new InvalidTrackingToken("x"), 400, "INVALID_TRACKING_TOKEN");
        expect(new UnauthenticatedException("x"), 401, "UNAUTHENTICATED");
        expect(new ForbiddenException("x"), 403, "FORBIDDEN");
        expect(new CampaignNotFound("x"), 404, "CAMPAIGN_NOT_FOUND");
        expect(new ServeNotFound("x"), 404, "SERVE_NOT_FOUND");
        expect(new InvalidStateTransition("x"), 409, "INVALID_STATE_TRANSITION");
        expect(new CampaignNotResumable("x"), 409, "CAMPAIGN_NOT_RESUMABLE");
        expect(new BudgetBelowCommitted("x"), 409, "BUDGET_BELOW_COMMITTED");
        expect(new ConcurrentModification("x"), 409, "CONCURRENT_MODIFICATION");
        expect(new AttributionWindowExpired("x"), 410, "ATTRIBUTION_WINDOW_EXPIRED");
        expect(new EventBusUnavailable("x"), 503, "EVENT_BUS_UNAVAILABLE");
        expect(new LedgerUnavailable("x"), 503, "DEPENDENCY_UNAVAILABLE");
        expect(new CandidateSourceUnavailable("x"), 503, "DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void unexpectedFailuresNeverLeakTheirMessage() {
        ApiError e = ApiErrorMapper.map(new IllegalStateException("jdbc:postgresql://secret-host password=hunter2"));
        assertEquals(500, e.status());
        assertEquals("INTERNAL_ERROR", e.code());
        assertTrue(!e.message().contains("hunter2"));
    }

    @Test
    void trackingTokenErrorsDoNotRevealWhyTheTokenFailed() {
        assertEquals("the tracking token is invalid", ApiErrorMapper.map(new InvalidTrackingToken("signature mismatch")).message());
    }

    // ------------------------------------------------------------------ authentication

    @Test
    void devTokenAuthenticatorReadsTheAdvertiserIdFromTheBearerToken() {
        DevTokenAdvertiserAuthenticator auth = new DevTokenAdvertiserAuthenticator();
        assertEquals(ADVERTISER, auth.authenticate("Bearer " + ADVERTISER));
        assertEquals(ADVERTISER, auth.authenticate("bearer   " + ADVERTISER + " "));
    }

    @Test
    void devTokenAuthenticatorRejectsMissingOrMalformedCredentials() {
        DevTokenAdvertiserAuthenticator auth = new DevTokenAdvertiserAuthenticator();
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate(null));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate(""));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate("Bearer "));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate("Basic abc"));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate("Bearer not-a-uuid"));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate(ADVERTISER.toString()));
    }

    @Test
    void withNoModeConfiguredEveryAdvertiserRequestIsRejected() {
        assertThrows(UnauthenticatedException.class,
                () -> new RejectAllAdvertiserAuthenticator().authenticate("Bearer " + ADVERTISER));
    }

    @Test
    void publisherKeysIdentifyThePublisherAndUnknownKeysAreRejected() {
        ConfiguredPublisherAuthenticator auth = new ConfiguredPublisherAuthenticator(
                Map.of("pub-101", "key-one", "pub-202", "key-two"));
        assertEquals("pub-101", auth.authenticate("key-one"));
        assertEquals("pub-202", auth.authenticate("key-two"));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate("key-three"));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate(""));
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate(null));
        assertThrows(UnauthenticatedException.class,
                () -> new ConfiguredPublisherAuthenticator(Map.of()).authenticate("key-one"));
    }

    // ------------------------------------------------------------------ campaign request mapping

    private static CampaignRequest request() {
        return new CampaignRequest("Monsoon Running Shoes", 1200L, "INR", 5_000_000L, 500_000L,
                NOW.minusSeconds(3600), NOW.plusSeconds(86_400),
                new TargetingDto(List.of("Running", "shoes"), List.of("sports"), List.of("in-ka"), List.of()),
                List.of(new AdDto(null, "banner", "Find Your Next Running Shoes", "https://cdn.example.com/a.png",
                        "https://example.com/p")));
    }

    private static CampaignRequest with(CampaignRequest r, Long bid, String currency, Long total, Long daily,
                                        TargetingDto targeting, List<AdDto> ads) {
        return new CampaignRequest(r.name(), bid, currency, total, daily, r.startAt(), r.endAt(), targeting, ads);
    }

    @Test
    void validCreateRequestBecomesADomainCommand() {
        CreateCampaignCommand c = CampaignApiMapper.toCreateCommand(ADVERTISER, request());
        assertEquals(1200, c.bid().minor());
        assertEquals(5_000_000, c.budget().total().minor());
        assertEquals(500_000, c.budget().daily().minor());
        assertTrue(c.targeting().keywords().contains("running"));      // normalized
        assertTrue(c.targeting().regions().contains("IN-KA"));          // normalized
        assertEquals(com.adserve.shared.AdFormat.BANNER, c.ads().get(0).format());
    }

    @Test
    void invalidCreateRequestsAreValidationErrors() {
        CampaignRequest ok = request();
        TargetingDto t = ok.targeting();
        List<AdDto> ads = ok.ads();
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER, null));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER, with(ok, null, "INR", 100L, 100L, t, ads)));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER, with(ok, 100L, "USD", 100L, 100L, t, ads)));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER, with(ok, 100L, "INR", null, 100L, t, ads)));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER, with(ok, 100L, "INR", 1000L, 2000L, t, ads)));   // daily > total
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER, with(ok, 100L, "INR", 1000L, 1000L, null, ads)));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER,
                with(ok, 100L, "INR", 1000L, 1000L, new TargetingDto(List.of(), List.of(), List.of(), List.of()), ads)));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER,
                with(ok, 100L, "INR", 1000L, 1000L, t, List.of(new AdDto(null, "POPUP", "h", "https://c.example.com/a.png", "https://e.example.com")))));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER,
                with(ok, 100L, "INR", 1000L, 1000L, t, List.of(new AdDto(null, "BANNER", "h", "http://insecure.example.com/a.png", "https://e.example.com")))));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toCreateCommand(ADVERTISER,
                new CampaignRequest("n", 100L, "INR", 1000L, 1000L, null, ok.endAt(), t, ads)));
    }

    @Test
    void updateKeepsSuppliedAdIdsAndTreatsBudgetAsOptional() {
        AdId existing = AdId.newId();
        CampaignRequest base = request();
        CampaignRequest keepAd = with(base, 1200L, "INR", null, null, base.targeting(),
                List.of(new AdDto(existing.toString(), "BANNER", "h", "https://c.example.com/a.png", "https://e.example.com")));
        UpdateCampaignCommand cmd = CampaignApiMapper.toUpdateCommand(ADVERTISER, CampaignId.newId(), keepAd);
        assertEquals(null, cmd.budget());
        assertEquals(existing, cmd.ads().get(0).id());
    }

    @Test
    void updateWithOnlyOneBudgetFieldIsRejected() {
        CampaignRequest base = request();
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toUpdateCommand(ADVERTISER, CampaignId.newId(),
                with(base, 1200L, "INR", 9000L, null, base.targeting(), base.ads())));
        assertThrows(ValidationException.class, () -> CampaignApiMapper.toUpdateCommand(ADVERTISER, CampaignId.newId(),
                with(base, 1200L, "INR", null, 9000L, base.targeting(), base.ads())));
    }

    // ------------------------------------------------------------------ serve request/response mapping

    private static ServeRequest serve(String publisher, String region, String format) {
        return new ServeRequest(publisher, "req-1", "https://example.com", List.of("Running"), List.of("sports"),
                region, format, List.of());
    }

    @Test
    void serveRequestMustComeFromTheAuthenticatedPublisher() {
        AdRequest ok = ServeApiMapper.toAdRequest("pub-101", serve("pub-101", "in-ka", "banner"));
        assertEquals("IN-KA", ok.region());
        assertTrue(ok.keywords().contains("running"));
        assertThrows(ForbiddenException.class, () -> ServeApiMapper.toAdRequest("pub-101", serve("someone-else", "IN-KA", "BANNER")));
        assertThrows(ValidationException.class, () -> ServeApiMapper.toAdRequest("pub-101", serve(null, "IN-KA", "BANNER")));
        assertThrows(ValidationException.class, () -> ServeApiMapper.toAdRequest("pub-101", serve("pub-101", "india", "BANNER")));
        assertThrows(ValidationException.class, () -> ServeApiMapper.toAdRequest("pub-101", serve("pub-101", "IN-KA", "POPUP")));
        assertThrows(ValidationException.class, () -> ServeApiMapper.toAdRequest("pub-101", serve("pub-101", "IN-KA", null)));
    }

    @Test
    void serveOutcomesRenderAsFilledOrNoFillShapes() {
        CampaignId campaign = CampaignId.newId();
        AdSnapshot ad = new AdSnapshot(AdId.newId(), "Headline", "https://c.example.com/a.png", "https://e.example.com/p");
        Instant exp = NOW.plusSeconds(600);
        FilledResponse filled = assertInstanceOf(FilledResponse.class,
                ServeApiMapper.toResponse(new ServeOutcome.Filled("req-1", campaign, ad, ReservationId.newId(), "tok", exp)));
        assertEquals("FILLED", filled.status());
        assertEquals(campaign.toString(), filled.ad().campaignId());
        assertEquals("https://e.example.com/p", filled.ad().clickUrl());
        assertEquals("tok", filled.tracking().token());
        assertEquals(exp, filled.tracking().expiresAt());

        NoFillResponse noFill = assertInstanceOf(NoFillResponse.class,
                ServeApiMapper.toResponse(new ServeOutcome.NoFill("req-1", NoFillReason.BUDGET_UNAVAILABLE)));
        assertEquals("NO_FILL", noFill.status());
        assertEquals("BUDGET_UNAVAILABLE", noFill.reason());
    }

    @Test
    void foreignAdvertiserIdsAreJustIds() {
        // guards the assumption the dev authenticator relies on: any UUID is a valid advertiser identity
        assertEquals(AdvertiserId.of("00000000-0000-0000-0000-0000000000b2").toString(), "00000000-0000-0000-0000-0000000000b2");
    }
}
