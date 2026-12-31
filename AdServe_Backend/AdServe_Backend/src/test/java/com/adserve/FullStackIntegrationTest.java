package com.adserve;

import com.adserve.events.outbox.OutboxMaintenance;
import com.adserve.events.outbox.OutboxRelay;
import com.adserve.ops.RedisHealthIndicator;
import com.adserve.testsupport.TestPostgres;
import com.adserve.testsupport.TestRedis;
import com.adserve.tracking.domain.EventBusUnavailable;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.domain.TrackingToken;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.health.HealthEndpointGroups;
import org.springframework.boot.actuate.health.HttpCodeStatusMapper;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The production wiring (every profile except "memory") end to end: PostgreSQL through Flyway, JPA and the SQL
 * ledger; Redis as the candidate cache; Kafka for impressions, the outbox relay for clicks, the consumer, the DLT;
 * actuator health and Prometheus. Embedded servers stand in for the real ones, so no Docker is needed.
 * Scheduled jobs are off: the test runs the outbox relay itself so each step is deterministic.
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("dev")
@EmbeddedKafka(kraft = true, partitions = 1, bootstrapServersProperty = "spring.kafka.bootstrap-servers")
class FullStackIntegrationTest {
    static final String ADVERTISER = "00000000-0000-0000-0000-0000000000a1";
    static final String PUBLISHER = "pub-101";
    static final String PUBLISHER_KEY = "dev-publisher-key-101";   // dev-only fixture from application-dev.properties
    static final Duration EVENTUALLY = Duration.ofSeconds(30);

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        String database = TestPostgres.createDatabase();
        registry.add("spring.datasource.url", () -> TestPostgres.jdbcUrl(database));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", TestRedis::port);
        // The in-process Redis is slower than a real one; production timeouts are tested at the adapter level.
        registry.add("spring.data.redis.timeout", () -> "1s");
        registry.add("adserve.serving.redis-timeout", () -> "1s");
        registry.add("adserve.events.impression-publish-timeout", () -> "5s");
        registry.add("adserve.events.consumer-initial-backoff", () -> "50ms");
        registry.add("adserve.scheduling.enabled", () -> "false");
    }

    /** Lets a test make the event bus unavailable (TRK-06) without stopping the shared broker. */
    @TestConfiguration
    static class SwitchablePublisher {
        static final AtomicBoolean BUS_DOWN = new AtomicBoolean();

        @Bean
        @Primary
        TrackingEventPublisher switchableTrackingEventPublisher(
                @Qualifier("trackingEventPublisher") TrackingEventPublisher kafka) {
            return (TrackingToken token, Instant occurredAt) -> {
                if (BUS_DOWN.get()) {
                    throw new EventBusUnavailable("injected: broker unreachable");
                }
                kafka.publishImpression(token, occurredAt);
            };
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired OutboxRelay relay;
    @Autowired OutboxMaintenance maintenance;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired MeterRegistry meters;
    @Autowired HealthEndpointGroups healthGroups;
    @Autowired HttpCodeStatusMapper httpCodes;

    @BeforeEach
    void reset() {
        SwitchablePublisher.BUS_DOWN.set(false);
    }

    // ------------------------------------------------------------------ helpers

    static String campaignJson(long bid, String keyword) {
        return """
                {"name": "Full stack", "bidMinor": %d, "currency": "INR",
                 "totalBudgetMinor": 5000000, "dailyBudgetMinor": 500000,
                 "startAt": "%s", "endAt": "%s",
                 "targeting": {"keywords": ["%s"], "categories": [], "regions": ["IN-KA"], "audienceSegments": []},
                 "ads": [{"format": "BANNER", "headline": "Headline",
                          "creativeUrl": "https://cdn.example.com/a.png", "destinationUrl": "https://example.com/p"}]}
                """.formatted(bid, Instant.now().minus(1, ChronoUnit.DAYS), Instant.now().plus(30, ChronoUnit.DAYS),
                keyword);
    }

    String createActiveCampaign(long bid, String keyword) throws Exception {
        String body = mvc.perform(post("/api/v1/campaigns").header("Authorization", "Bearer " + ADVERTISER)
                        .contentType(MediaType.APPLICATION_JSON).content(campaignJson(bid, keyword)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");
        mvc.perform(post("/api/v1/campaigns/" + id + "/activate").header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(status().isOk());
        return id;
    }

    ResultActions serve(String requestId, String keyword) throws Exception {
        return mvc.perform(post("/api/v1/ads/serve").header("X-Publisher-Key", PUBLISHER_KEY)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"publisherId": "%s", "requestId": "%s", "pageUrl": "https://example.com/page",
                         "keywords": ["%s"], "categories": [], "region": "IN-KA", "adFormat": "BANNER",
                         "audienceSegments": []}
                        """.formatted(PUBLISHER, requestId, keyword)));
    }

    String servedToken(String requestId, String keyword) throws Exception {
        String body = serve(requestId, keyword).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED")).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.tracking.token");
    }

    ResultActions event(String kind, String token) throws Exception {
        return mvc.perform(post("/api/v1/events/" + kind).contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\": \"" + token + "\"}"));
    }

    String analytics(String campaignId) throws Exception {
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        return mvc.perform(get("/api/v1/campaigns/" + campaignId + "/analytics?from=" + today + "&to=" + today)
                        .header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    void awaitStats(String campaignId, int impressions, int clicks) {
        await().atMost(EVENTUALLY).untilAsserted(() -> {
            String body = analytics(campaignId);
            assertThat((Integer) JsonPath.read(body, "$.impressions")).isEqualTo(impressions);
            assertThat((Integer) JsonPath.read(body, "$.clicks")).isEqualTo(clicks);
        });
    }

    double count(String name, String... tags) {
        Counter counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    static String unique() {
        return "kw-" + UUID.randomUUID();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void serveImpressionClickFlowThroughKafkaIntoAnalytics() throws Exception {
        String keyword = unique();
        String id = createActiveCampaign(1200, keyword);

        String request = "req-" + UUID.randomUUID();
        String token = servedToken(request, keyword);
        // SRV-11: a retried request gets the same ad and token and reserves the bid once.
        assertThat(servedToken(request, keyword)).isEqualTo(token);
        mvc.perform(get("/api/v1/campaigns/" + id).header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(jsonPath("$.budget.totalReservedMinor").value(1200));

        event("impressions", token).andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("ACCEPTED"));
        event("clicks", token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SETTLED"));
        // TRK-04: the second click neither charges again nor writes a second outbox row.
        event("clicks", token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DUPLICATE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE event_key = ?", Long.class,
                reservationFor(request))).isEqualTo(1);
        mvc.perform(get("/api/v1/campaigns/" + id).header("Authorization", "Bearer " + ADVERTISER))
                .andExpect(jsonPath("$.budget.totalSpentMinor").value(1200))
                .andExpect(jsonPath("$.budget.totalReservedMinor").value(0));

        awaitStats(id, 1, 0);                       // the impression went straight to Kafka
        maintenance.refreshGauges();
        assertThat(maintenance.pending()).isGreaterThanOrEqualTo(1);
        drainOutbox();                              // the click travels through the outbox
        awaitStats(id, 1, 1);

        // TRK-08: a relay that crashed before marking the row sends it again; the consumer counts it once.
        double duplicatesBefore = count("adserve.events.consumed", "type", "CLICK", "result", "duplicate");
        jdbc.update("UPDATE outbox SET published_at = NULL WHERE event_key = ?", reservationFor(request));
        drainOutbox();
        await().atMost(EVENTUALLY).until(() ->
                count("adserve.events.consumed", "type", "CLICK", "result", "duplicate") == duplicatesBefore + 1);
        awaitStats(id, 1, 1);
    }

    @Test
    void anUpdateEvictsTheCachedCandidatesAfterCommit() throws Exception {
        String oldKeyword = unique();
        String newKeyword = unique();
        String id = createActiveCampaign(900, oldKeyword);
        servedToken("req-" + UUID.randomUUID(), oldKeyword);
        assertThat(redis.keys("adserve:cand:v1:*")).isNotEmpty();

        mvc.perform(put("/api/v1/campaigns/" + id).header("Authorization", "Bearer " + ADVERTISER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(campaignJson(900, newKeyword).replace(
                                "\"totalBudgetMinor\": 5000000, \"dailyBudgetMinor\": 500000,", "")))
                .andExpect(status().isOk());

        // CCH-01: the next serve sees the change at once instead of waiting out the 30 s TTL.
        assertThat(redis.keys("adserve:cand:v1:*")).isEmpty();
        serve("req-" + UUID.randomUUID(), oldKeyword).andExpect(jsonPath("$.status").value("NO_FILL"));
        servedToken("req-" + UUID.randomUUID(), newKeyword);
    }

    @Test
    void anUnavailableEventBusRejectsImpressionsWith503() throws Exception {
        String keyword = unique();
        createActiveCampaign(500, keyword);
        String token = servedToken("req-" + UUID.randomUUID(), keyword);

        SwitchablePublisher.BUS_DOWN.set(true);
        // TRK-06: the beacon is not silently dropped; the client is told to retry.
        event("impressions", token).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("EVENT_BUS_UNAVAILABLE"));
        // Clicks do not depend on Kafka: they settle and queue in the outbox.
        event("clicks", token).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SETTLED"));

        SwitchablePublisher.BUS_DOWN.set(false);
        event("impressions", token).andExpect(status().isAccepted());
    }

    @Test
    void aPoisonMessageIsDeadLetteredAndTheConsumerKeepsGoing() throws Exception {
        double deadBefore = count("adserve.events.dead.letter");
        kafka.send("tracking.v1", "poison", "{not json").get();

        await().atMost(EVENTUALLY).until(() -> count("adserve.events.dead.letter") == deadBefore + 1);
        try (Consumer<String, String> dlt = new DefaultKafkaConsumerFactory<>(Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString(),
                ConsumerConfig.GROUP_ID_CONFIG, "dlt-reader-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"),
                new StringDeserializer(), new StringDeserializer()).createConsumer()) {
            dlt.subscribe(Set.of("tracking.v1.dlt"));
            ConsumerRecord<String, String> dead = KafkaTestUtils.getSingleRecord(dlt, "tracking.v1.dlt",
                    Duration.ofSeconds(30));
            assertThat(dead.key()).isEqualTo("poison");
            assertThat(dead.value()).isEqualTo("{not json");
            assertThat(dead.headers().lastHeader("kafka_dlt-exception-fqcn")).isNotNull();
        }

        // ANL-05: one bad record does not block the partition.
        String keyword = unique();
        String id = createActiveCampaign(700, keyword);
        event("impressions", servedToken("req-" + UUID.randomUUID(), keyword)).andExpect(status().isAccepted());
        awaitStats(id, 1, 0);
    }

    @Test
    void healthDegradesOnOptionalDependenciesAndProbesStayUp() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.db.status").value("UP"))
                .andExpect(jsonPath("$.components.redis.status").value("UP"))
                .andExpect(jsonPath("$.components.kafka.status").value("UP"));
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        // OPS-03, with the configured ordering and HTTP mapping: DEGRADED serves 200, only DOWN serves 503.
        Status degraded = RedisHealthIndicator.DEGRADED;
        var aggregator = healthGroups.getPrimary().getStatusAggregator();
        assertThat(aggregator.getAggregateStatus(Status.UP, degraded)).isEqualTo(degraded);
        assertThat(aggregator.getAggregateStatus(degraded, Status.DOWN)).isEqualTo(Status.DOWN);
        assertThat(healthGroups.getPrimary().getHttpCodeStatusMapper().getStatusCode(degraded)).isEqualTo(200);
        assertThat(httpCodes.getStatusCode(Status.DOWN)).isEqualTo(503);
    }

    @Test
    void prometheusExposesTheServingAndPipelineMetrics() throws Exception {
        String keyword = unique();
        createActiveCampaign(300, keyword);
        servedToken("req-" + UUID.randomUUID(), keyword);
        maintenance.refreshGauges();

        String scrape = mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        // OPS-04
        assertThat(scrape).contains("adserve_serve_latency_seconds_bucket", "adserve_serve_requests_total",
                "adserve_ledger_reservations_total", "adserve_outbox_pending", "adserve_outbox_lag_seconds",
                "adserve_events_dead_letter_total", "adserve_cache_requests_total");
        mvc.perform(get("/actuator/prometheus")).andExpect(content().string(
                org.hamcrest.Matchers.containsString("outcome=\"filled\"")));
    }

    // ------------------------------------------------------------------ plumbing

    /** Outbox rows are keyed by reservation id, the Kafka partition key for every event of one serve. */
    private String reservationFor(String requestId) {
        return jdbc.queryForObject("SELECT id::text FROM reservations WHERE publisher_id = ? AND request_id = ?",
                String.class, PUBLISHER, requestId);
    }

    private void drainOutbox() {
        await().atMost(EVENTUALLY).until(() -> {
            relay.relayOnce();
            return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class) == 0;
        });
    }
}
