package com.adserve.api;

import com.adserve.analytics.api.AnalyticsApiMapper;
import com.adserve.analytics.api.AnalyticsResponse;
import com.adserve.analytics.application.GetCampaignAnalyticsUseCase;
import com.adserve.budget.application.ExpireReservationsUseCase;
import com.adserve.campaign.api.AdDto;
import com.adserve.campaign.api.CampaignApiMapper;
import com.adserve.campaign.api.CampaignRequest;
import com.adserve.campaign.api.CampaignResponse;
import com.adserve.campaign.api.TargetingDto;
import com.adserve.campaign.application.CampaignView;
import com.adserve.campaign.application.CreateCampaignUseCase;
import com.adserve.campaign.application.ManageCampaignUseCase;
import com.adserve.campaign.domain.Campaign;
import com.adserve.campaign.domain.CampaignNotFound;
import com.adserve.memory.InMemoryAdapters;
import com.adserve.serving.api.FilledResponse;
import com.adserve.serving.api.NoFillResponse;
import com.adserve.serving.api.ServeApiMapper;
import com.adserve.serving.api.ServeRequest;
import com.adserve.serving.application.ServeAdUseCase;
import com.adserve.serving.domain.BidTimesRelevancePolicy;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import com.adserve.shared.ValidationException;
import com.adserve.testsupport.MutableClock;
import com.adserve.tracking.application.ClickOutcome;
import com.adserve.tracking.application.RecordClickUseCase;
import com.adserve.tracking.application.RecordImpressionUseCase;
import com.adserve.tracking.domain.AttributionWindowExpired;
import com.adserve.tracking.domain.InvalidTrackingToken;
import com.adserve.tracking.domain.ServeNotFound;
import com.adserve.tracking.domain.TrackingToken;
import com.adserve.tracking.infrastructure.HmacTrackingTokenCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.adserve.testsupport.TestData.ADVERTISER;
import static com.adserve.testsupport.TestData.NOW;
import static com.adserve.testsupport.TestData.OTHER_ADVERTISER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The HTTP flow of the Postman collection, minus HTTP and JSON: real request mappers, real use cases, real in-memory
 * adapters, real signed tokens. Whatever the controllers do beyond this is parsing and status codes.
 */
class EndToEndFlowTest {
    static final Duration TTL = Duration.ofMinutes(10);
    static final String PUBLISHER = "pub-101";

    MutableClock clock;
    InMemoryAdapters adapters;
    HmacTrackingTokenCodec codec;
    CreateCampaignUseCase create;
    ManageCampaignUseCase manage;
    ServeAdUseCase serve;
    RecordImpressionUseCase impression;
    RecordClickUseCase click;
    GetCampaignAnalyticsUseCase analytics;
    ExpireReservationsUseCase sweeper;
    int requestCounter;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(NOW);
        adapters = new InMemoryAdapters(clock);
        codec = new HmacTrackingTokenCodec("k1", Map.of("k1", new byte[32]));
        create = new CreateCampaignUseCase(adapters.campaigns, adapters.ledger);
        manage = new ManageCampaignUseCase(adapters.campaigns, adapters.ledger, e -> { }, clock);
        serve = new ServeAdUseCase(adapters.candidates, new BidTimesRelevancePolicy(), adapters.ledger, codec, clock, TTL, 3);
        impression = new RecordImpressionUseCase(codec, adapters.events, clock);
        click = new RecordClickUseCase(codec, adapters.ledger, clock);
        analytics = new GetCampaignAnalyticsUseCase(adapters.campaigns, adapters.ledger, adapters.stats, clock);
        sweeper = new ExpireReservationsUseCase(adapters.ledger, clock, 100);
    }

    // ---- helpers that go through the same mappers the controllers use ----

    CampaignRequest campaignRequest(String name, long bid, long total, long daily, String... keywords) {
        return new CampaignRequest(name, bid, "INR", total, daily, NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(30)),
                new TargetingDto(Arrays.asList(keywords), List.of("sports"), List.of("IN-KA"), List.of()),
                List.of(new AdDto(null, "BANNER", "Headline", "https://cdn.example.com/a.png", "https://example.com/p")));
    }

    CampaignId activeCampaign(AdvertiserId owner, long bid, long total, long daily, String... keywords) {
        Campaign c = create.create(CampaignApiMapper.toCreateCommand(owner, campaignRequest("Campaign", bid, total, daily, keywords)));
        manage.activate(owner, c.id());
        return c.id();
    }

    Object serveFor(String requestId, String... keywords) {
        return serveWithCategories(requestId, List.of("sports"), keywords);
    }

    Object serveWithCategories(String requestId, List<String> categories, String... keywords) {
        ServeRequest r = new ServeRequest(PUBLISHER, requestId, "https://example.com/page", Arrays.asList(keywords),
                categories, "IN-KA", "BANNER", List.of());
        return ServeApiMapper.toResponse(serve.serve(ServeApiMapper.toAdRequest(PUBLISHER, r)));
    }

    FilledResponse filled(Object response) {
        return assertInstanceOf(FilledResponse.class, response);
    }

    NoFillResponse noFill(Object response) {
        return assertInstanceOf(NoFillResponse.class, response);
    }

    AnalyticsResponse analyticsFor(AdvertiserId who, CampaignId id) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
        return AnalyticsApiMapper.toResponse(analytics.get(who, id, today, today));
    }

    // ------------------------------------------------------------------ happy path (Postman folder 1)

    @Test
    void fullCampaignLifecycleThroughServeImpressionClickAndAnalytics() {
        Campaign created = create.create(CampaignApiMapper.toCreateCommand(ADVERTISER,
                campaignRequest("Monsoon Running Shoes", 1200, 5_000_000, 500_000, "running", "shoes")));
        CampaignResponse draft = CampaignApiMapper.toResponse(manage.get(ADVERTISER, created.id()));
        assertEquals("DRAFT", draft.status());
        assertEquals("DRAFT", draft.servingState());
        assertEquals(5_000_000, draft.budget().totalLimitMinor());

        manage.activate(ADVERTISER, created.id());
        CampaignResponse active = CampaignApiMapper.toResponse(manage.get(ADVERTISER, created.id()));
        assertEquals("ACTIVE", active.status());
        assertEquals("SERVING", active.servingState());

        FilledResponse first = filled(serveFor("req-1", "running", "fitness", "shoes"));
        assertEquals(created.id().toString(), first.ad().campaignId());
        assertEquals(1200, manage.get(ADVERTISER, created.id()).budget().totalReserved().minor());

        // publisher retry with the same requestId: same ad, same token, nothing reserved twice
        FilledResponse retry = filled(serveFor("req-1", "running", "fitness", "shoes"));
        assertEquals(first.tracking().token(), retry.tracking().token());
        assertEquals(1200, manage.get(ADVERTISER, created.id()).budget().totalReserved().minor());

        // no keyword and no category in common -> no fill
        assertEquals("NO_ELIGIBLE_CAMPAIGN", noFill(serveWithCategories("req-2", List.of(), "yoga")).reason());
        // a category match alone is enough to be eligible (keywords and categories are both context terms)
        assertInstanceOf(FilledResponse.class, serveWithCategories("req-2b", List.of("sports"), "yoga"));

        String token = first.tracking().token();
        impression.record(token);
        impression.record(token);                                   // duplicate beacon
        assertEquals(ClickOutcome.SETTLED, click.record(token));
        assertEquals(ClickOutcome.DUPLICATE, click.record(token));

        AnalyticsResponse stats = analyticsFor(ADVERTISER, created.id());
        assertEquals(1, stats.impressions());
        assertEquals(1, stats.clicks());
        assertEquals(new BigDecimal("1.0000"), stats.ctr());
        assertEquals(1200, stats.spentMinor());
        assertEquals(1, stats.daily().size());
        CampaignView afterClick = manage.get(ADVERTISER, created.id());
        assertEquals(1200, afterClick.budget().totalSpent().minor());
        assertEquals(1200, afterClick.budget().totalReserved().minor());   // req-2b is reserved but not clicked

        manage.pause(ADVERTISER, created.id());
        assertInstanceOf(NoFillResponse.class, serveFor("req-3", "running", "shoes"));
        manage.resume(ADVERTISER, created.id());
        assertInstanceOf(FilledResponse.class, serveFor("req-4", "running", "shoes"));
        manage.complete(ADVERTISER, created.id());
        assertInstanceOf(NoFillResponse.class, serveFor("req-5", "running", "shoes"));
    }

    // ------------------------------------------------------------------ overspend (Postman folder 2)

    @Test
    void aCampaignNeverReservesMoreThanItsBudgetAndUnclickedFundsComeBackAfterTheWindow() {
        CampaignId id = activeCampaign(ADVERTISER, 1000, 3000, 3000, "overspend-test");
        FilledResponse s1 = filled(serveFor("o-1", "overspend-test"));
        filled(serveFor("o-2", "overspend-test"));
        filled(serveFor("o-3", "overspend-test"));
        assertEquals("BUDGET_UNAVAILABLE", noFill(serveFor("o-4", "overspend-test")).reason());
        assertEquals(3000, manage.get(ADVERTISER, id).budget().totalReserved().minor());

        assertEquals(ClickOutcome.SETTLED, click.record(s1.tracking().token()));
        assertInstanceOf(NoFillResponse.class, serveFor("o-5", "overspend-test"));      // settled money is spent, not refunded

        clock.advance(TTL);                                                             // window closes for the two unclicked serves
        assertEquals(2, sweeper.sweep());
        assertEquals(1000, manage.get(ADVERTISER, id).budget().totalSpent().minor());
        assertEquals(0, manage.get(ADVERTISER, id).budget().totalReserved().minor());
        filled(serveFor("o-6", "overspend-test"));
        filled(serveFor("o-7", "overspend-test"));
        assertInstanceOf(NoFillResponse.class, serveFor("o-8", "overspend-test"));
        assertEquals(3000, manage.get(ADVERTISER, id).budget().totalSpent().minor()
                + manage.get(ADVERTISER, id).budget().totalReserved().minor());
    }

    // ------------------------------------------------------------------ tracking edge cases

    @Test
    void clickAndImpressionAfterTheAttributionWindowAreRejectedAndNothingIsCharged() {
        CampaignId id = activeCampaign(ADVERTISER, 1000, 10_000, 10_000, "running");
        String token = filled(serveFor("late-1", "running")).tracking().token();
        clock.advance(TTL);
        assertThrows(AttributionWindowExpired.class, () -> click.record(token));
        assertThrows(AttributionWindowExpired.class, () -> impression.record(token));
        assertEquals(0, manage.get(ADVERTISER, id).budget().totalSpent().minor());
    }

    @Test
    void tamperedMalformedAndUnknownTokensAreRejected() {
        activeCampaign(ADVERTISER, 1000, 10_000, 10_000, "running");
        String token = filled(serveFor("t-1", "running")).tracking().token();
        String tampered = token.substring(0, token.length() - 3) + (token.endsWith("AAA") ? "BBB" : "AAA");
        assertThrows(InvalidTrackingToken.class, () -> click.record(tampered));
        assertThrows(InvalidTrackingToken.class, () -> click.record("not-a-token"));
        assertThrows(InvalidTrackingToken.class, () -> click.record(null));
        assertThrows(InvalidTrackingToken.class, () -> impression.record(tampered));

        // a genuine signature over a serve that never happened
        String unknown = codec.sign(new TrackingToken(ReservationId.newId(), CampaignId.newId(),
                com.adserve.shared.AdId.newId(), PUBLISHER, clock.instant().plus(TTL)));
        assertThrows(ServeNotFound.class, () -> click.record(unknown));
    }

    // ------------------------------------------------------------------ ownership and validation

    @Test
    void anotherAdvertisersCampaignIsInvisibleForEveryOperation() {
        CampaignId id = activeCampaign(ADVERTISER, 1000, 10_000, 10_000, "running");
        assertThrows(CampaignNotFound.class, () -> manage.get(OTHER_ADVERTISER, id));
        assertThrows(CampaignNotFound.class, () -> manage.pause(OTHER_ADVERTISER, id));
        assertThrows(CampaignNotFound.class, () -> analytics.get(OTHER_ADVERTISER, id, null, null));
        assertEquals("ACTIVE", CampaignApiMapper.toResponse(manage.get(ADVERTISER, id)).status());
    }

    @Test
    void analyticsRangeIsValidatedAndDefaultsToTheLastSevenDays() {
        CampaignId id = activeCampaign(ADVERTISER, 1000, 10_000, 10_000, "running");
        LocalDate today = LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
        assertThrows(ValidationException.class, () -> analytics.get(ADVERTISER, id, today, today.minusDays(1)));
        assertThrows(ValidationException.class, () -> analytics.get(ADVERTISER, id, today.minusDays(400), today));
        var defaults = analytics.get(ADVERTISER, id, null, null);
        assertEquals(today, defaults.to());
        assertEquals(today.minusDays(6), defaults.from());
        assertEquals(new BigDecimal("0.0000"), defaults.ctr());
    }

    @Test
    void invalidCampaignConfigurationIsRejectedBeforeAnythingIsStored() {
        assertThrows(ValidationException.class, () -> create.create(CampaignApiMapper.toCreateCommand(ADVERTISER,
                campaignRequest("Zero bid", 0, 1000, 1000, "running"))));
        assertThrows(ValidationException.class, () -> create.create(CampaignApiMapper.toCreateCommand(ADVERTISER,
                campaignRequest("  ", 100, 1000, 1000, "running"))));
        assertThrows(ValidationException.class, () -> create.create(CampaignApiMapper.toCreateCommand(ADVERTISER,
                campaignRequest("Daily above total", 100, 1000, 2000, "running"))));
        assertEquals(0, adapters.campaigns.findAll().size());
    }

    @Test
    void theExpirySweepDrainsAnyBacklogEvenWhenItIsLargerThanOneBatch() {
        CampaignId id = activeCampaign(ADVERTISER, 100, 100_000, 100_000, "running");
        for (int i = 0; i < 5; i++) {
            filled(serveFor("backlog-" + i, "running"));
        }
        assertEquals(500, manage.get(ADVERTISER, id).budget().totalReserved().minor());
        clock.advance(TTL);
        ExpireReservationsUseCase smallBatches = new ExpireReservationsUseCase(adapters.ledger, clock, 2);
        assertEquals(5, smallBatches.sweep());                    // 2 + 2 + 1, in one run
        assertEquals(0, manage.get(ADVERTISER, id).budget().totalReserved().minor());
        assertEquals(0, smallBatches.sweep());                    // nothing left
    }

    @Test
    void eachPublisherRetryOfADifferentRequestReservesSeparately() {
        CampaignId id = activeCampaign(ADVERTISER, 500, 10_000, 10_000, "running");
        filled(serveFor("a", "running"));
        filled(serveFor("b", "running"));
        assertEquals(1000, manage.get(ADVERTISER, id).budget().totalReserved().minor());
    }
}
