package com.adserve.api;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full HTTP stack (controllers, JSON, error rendering, configuration) on the in-memory adapters, using the credentials
 * from application-dev.properties. Each test uses its own random keyword so tests do not influence each other.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"dev", "memory"})
class ApiIntegrationTest {
    static final String ADVERTISER = "00000000-0000-0000-0000-0000000000a1";
    static final String OTHER_ADVERTISER = "00000000-0000-0000-0000-0000000000b2";
    static final String PUBLISHER = "pub-101";
    static final String PUBLISHER_KEY = "dev-publisher-key-101";

    @Autowired
    MockMvc mvc;

    // ------------------------------------------------------------------ helpers

    static String campaignJson(String name, long bid, long total, long daily, String keyword) {
        return """
                {"name": "%s", "bidMinor": %d, "currency": "INR",
                 "totalBudgetMinor": %d, "dailyBudgetMinor": %d,
                 "startAt": "%s", "endAt": "%s",
                 "targeting": {"keywords": ["%s"], "categories": [], "regions": ["IN-KA"], "audienceSegments": []},
                 "ads": [{"format": "BANNER", "headline": "Headline",
                          "creativeUrl": "https://cdn.example.com/a.png", "destinationUrl": "https://example.com/p"}]}
                """.formatted(name, bid, total, daily, Instant.now().minus(1, ChronoUnit.DAYS),
                Instant.now().plus(30, ChronoUnit.DAYS), keyword);
    }

    static String serveJson(String requestId, String keyword, String publisherId, String region) {
        return """
                {"publisherId": "%s", "requestId": "%s", "pageUrl": "https://example.com/page",
                 "keywords": ["%s"], "categories": [], "region": "%s", "adFormat": "BANNER", "audienceSegments": []}
                """.formatted(publisherId, requestId, keyword, region);
    }

    String createCampaign(String advertiser, long bid, long total, long daily, String keyword) throws Exception {
        String body = mvc.perform(post("/api/v1/campaigns").header("Authorization", "Bearer " + advertiser)
                        .contentType(MediaType.APPLICATION_JSON).content(campaignJson("Test campaign", bid, total, daily, keyword)))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    String createActiveCampaign(long bid, long total, long daily, String keyword) throws Exception {
        String id = createCampaign(ADVERTISER, bid, total, daily, keyword);
        action(id, "activate").andExpect(status().isOk());
        return id;
    }

    ResultActions action(String campaignId, String action) throws Exception {
        return mvc.perform(post("/api/v1/campaigns/" + campaignId + "/" + action)
                .header("Authorization", "Bearer " + ADVERTISER));
    }

    ResultActions serve(String requestId, String keyword) throws Exception {
        return mvc.perform(post("/api/v1/ads/serve").header("X-Publisher-Key", PUBLISHER_KEY)
                .contentType(MediaType.APPLICATION_JSON).content(serveJson(requestId, keyword, PUBLISHER, "IN-KA")));
    }

    String servedToken(String requestId, String keyword) throws Exception {
        String body = serve(requestId, keyword).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.tracking.token");
    }

    ResultActions event(String kind, String token) throws Exception {
        return mvc.perform(post("/api/v1/events/" + kind).contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\": \"" + token + "\"}"));
    }

    static String unique() {
        return "kw-" + UUID.randomUUID();
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void campaignLifecycleServeImpressionClickAndAnalyticsOverHttp() throws Exception {
        String keyword = unique();
        String id = createCampaign(ADVERTISER, 1200, 5_000_000, 500_000, keyword);

        mvc.perform(get("/api/v1/campaigns/" + id).header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.servingState").value("DRAFT"))
                .andExpect(jsonPath("$.budget.totalLimitMinor").value(5_000_000));

        action(id, "activate").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.servingState").value("SERVING"));

        String request = "req-" + UUID.randomUUID();
        String token = servedToken(request, keyword);
        assertThat(servedToken(request, keyword)).isEqualTo(token);            // idempotent retry returns the same ad

        serve("req-" + UUID.randomUUID(), "no-such-" + unique()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NO_FILL"))
                .andExpect(jsonPath("$.reason").value("NO_ELIGIBLE_CAMPAIGN"));

        event("impressions", token).andExpect(status().isAccepted());
        event("impressions", token).andExpect(status().isAccepted());           // duplicate beacon is harmless
        event("clicks", token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SETTLED"));
        event("clicks", token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DUPLICATE"));

        String today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString();
        mvc.perform(get("/api/v1/campaigns/" + id + "/analytics?from=" + today + "&to=" + today)
                        .header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.impressions").value(1))
                .andExpect(jsonPath("$.clicks").value(1))
                .andExpect(jsonPath("$.spentMinor").value(1200));

        action(id, "pause").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
        serve("req-" + UUID.randomUUID(), keyword).andExpect(jsonPath("$.status").value("NO_FILL"));
        action(id, "resume").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        action(id, "complete").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
        action(id, "activate").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));
    }

    @Test
    void aCampaignCannotBeServedBeyondItsBudget() throws Exception {
        String keyword = unique();
        createActiveCampaign(1000, 3000, 3000, keyword);
        servedToken("o-1-" + UUID.randomUUID(), keyword);
        servedToken("o-2-" + UUID.randomUUID(), keyword);
        servedToken("o-3-" + UUID.randomUUID(), keyword);
        serve("o-4-" + UUID.randomUUID(), keyword).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NO_FILL"))
                .andExpect(jsonPath("$.reason").value("BUDGET_UNAVAILABLE"));
    }

    // ------------------------------------------------------------------ errors and security

    @Test
    void managementEndpointsRequireCredentials() throws Exception {
        mvc.perform(get("/api/v1/campaigns/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mvc.perform(post("/api/v1/campaigns").contentType(MediaType.APPLICATION_JSON)
                        .content(campaignJson("x", 100, 1000, 1000, unique())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anotherAdvertisersCampaignIsNotFound() throws Exception {
        String id = createCampaign(ADVERTISER, 1000, 10_000, 10_000, unique());
        mvc.perform(get("/api/v1/campaigns/" + id).header("Authorization", "Bearer " + OTHER_ADVERTISER))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));
        mvc.perform(post("/api/v1/campaigns/" + id + "/pause").header("Authorization", "Bearer " + OTHER_ADVERTISER))
                .andExpect(status().isNotFound());
    }

    @Test
    void invalidCampaignBodiesAreRejectedWithValidationErrors() throws Exception {
        mvc.perform(post("/api/v1/campaigns").header("Authorization", "Bearer " + ADVERTISER)
                        .contentType(MediaType.APPLICATION_JSON).content(campaignJson("Zero bid", 0, 1000, 1000, unique())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(post("/api/v1/campaigns").header("Authorization", "Bearer " + ADVERTISER)
                        .contentType(MediaType.APPLICATION_JSON).content("{ this is not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/campaigns/not-a-uuid").header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(status().isBadRequest());
    }

    @Test
    void serveRequiresAValidPublisherKeyAndMatchingPublisherId() throws Exception {
        mvc.perform(post("/api/v1/ads/serve").contentType(MediaType.APPLICATION_JSON)
                        .content(serveJson("r1", "k", PUBLISHER, "IN-KA")))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/ads/serve").header("X-Publisher-Key", "wrong-key").contentType(MediaType.APPLICATION_JSON)
                        .content(serveJson("r1", "k", PUBLISHER, "IN-KA")))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/ads/serve").header("X-Publisher-Key", PUBLISHER_KEY).contentType(MediaType.APPLICATION_JSON)
                        .content(serveJson("r1", "k", "someone-else", "IN-KA")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(post("/api/v1/ads/serve").header("X-Publisher-Key", PUBLISHER_KEY).contentType(MediaType.APPLICATION_JSON)
                        .content(serveJson("r1", "k", PUBLISHER, "india")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void badTrackingTokensAreRejected() throws Exception {
        String keyword = unique();
        createActiveCampaign(1000, 10_000, 10_000, keyword);
        String token = servedToken("t-" + UUID.randomUUID(), keyword);
        String tampered = token.substring(0, token.length() - 3) + (token.endsWith("AAA") ? "BBB" : "AAA");
        event("clicks", tampered).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TRACKING_TOKEN"));
        event("clicks", "not-a-token").andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/events/clicks").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TRACKING_TOKEN"));
    }
}
