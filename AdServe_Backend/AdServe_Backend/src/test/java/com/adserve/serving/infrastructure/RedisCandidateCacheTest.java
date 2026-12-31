package com.adserve.serving.infrastructure;

import com.adserve.serving.domain.CandidateSourceUnavailable;
import com.adserve.serving.domain.ServableCampaign;
import com.adserve.shared.AdFormat;
import com.adserve.shared.CampaignId;
import com.adserve.testsupport.PgFixtures;
import com.adserve.testsupport.TestPostgres;
import com.adserve.testsupport.TestRedis;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Redis candidate cache against real Redis and PostgreSQL (LLD section 6, CCH-01..03, SRV-08, SRV-09). */
class RedisCandidateCacheTest {
    private static final String REGION = "IN-KA";
    private static final String KEY = RedisCandidateCache.keyFor(AdFormat.BANNER, REGION);

    private static HikariDataSource ds;
    private static NamedParameterJdbcTemplate fixtures;
    private static GatedDataSource gated;
    private static LettuceConnectionFactory upFactory;
    private static LettuceConnectionFactory downFactory;
    private static StringRedisTemplate redis;
    private static StringRedisTemplate deadRedis;

    private final ObjectMapper json = new ObjectMapper();
    private SimpleMeterRegistry registry;
    private CircuitBreaker breaker;
    private JdbcCandidateQuery query;

    @BeforeAll
    static void start() {
        ds = TestPostgres.newDatabase(30);
        fixtures = new NamedParameterJdbcTemplate(ds);
        gated = new GatedDataSource(ds);
        upFactory = TestRedis.connectionFactory();
        redis = new StringRedisTemplate(upFactory);
        downFactory = TestRedis.connectionFactory(TestRedis.freePort()); // nothing listens there
        deadRedis = new StringRedisTemplate(downFactory);
    }

    @AfterAll
    static void stop() {
        upFactory.destroy();
        downFactory.destroy();
        ds.close();
    }

    @BeforeEach
    void fresh() {
        TestPostgres.truncateAll(ds);
        redis.execute(c -> {
            c.serverCommands().flushAll();
            return null;
        }, true);
        gated.reset();
        registry = new SimpleMeterRegistry();
        breaker = new CircuitBreaker(3, Duration.ofSeconds(30), Clock.fixed(NOW, ZoneOffset.UTC));
        query = new JdbcCandidateQuery(new NamedParameterJdbcTemplate(gated), new JdbcTransactionManager(gated),
                Duration.ofSeconds(2));
    }

    @AfterEach
    void openGate() {
        gated.reset();
    }

    private RedisCandidateCache cache(StringRedisTemplate template, int maxDbConcurrency, Duration dbTimeout) {
        return new RedisCandidateCache(template, query, json, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(30),
                dbTimeout, maxDbConcurrency, breaker, registry);
    }

    private RedisCandidateCache cache() {
        return cache(redis, 10, Duration.ofSeconds(2));
    }

    private CampaignId campaign(AdFormat format) {
        CampaignId id = CampaignId.newId();
        PgFixtures.insertActiveCampaign(fixtures, id, 100);
        PgFixtures.insertAd(fixtures, id, format);
        return id;
    }

    private static Set<CampaignId> ids(List<ServableCampaign> campaigns) {
        return campaigns.stream().map(ServableCampaign::id).collect(Collectors.toSet());
    }

    private double count(String name, String... tags) {
        var search = registry.find(name);
        if (tags.length > 0) {
            search = search.tags(tags);
        }
        var counter = search.counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void theQuerySelectsOnlyActiveUnexpiredCampaignsWithTheFormatAndAMatchingRegion() {
        CampaignId everywhere = campaign(AdFormat.BANNER);
        CampaignId paused = campaign(AdFormat.BANNER);
        PgFixtures.setStatus(fixtures, paused, "PAUSED");
        CampaignId ended = campaign(AdFormat.BANNER);
        PgFixtures.setEndAt(fixtures, ended, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC).minusDays(1));
        CampaignId otherState = campaign(AdFormat.BANNER);
        PgFixtures.setRegions(fixtures, otherState, "IN-MH");
        CampaignId wholeCountry = campaign(AdFormat.BANNER);
        PgFixtures.setRegions(fixtures, wholeCountry, "IN");
        CampaignId exactRegion = campaign(AdFormat.BANNER);
        PgFixtures.setRegions(fixtures, exactRegion, "US", REGION);
        CampaignId videoOnly = campaign(AdFormat.VIDEO);

        List<ServableCampaign> found = query.load(AdFormat.BANNER, REGION, NOW);
        assertEquals(Set.of(everywhere, wholeCountry, exactRegion), ids(found));
        assertEquals(Set.of(videoOnly), ids(query.load(AdFormat.VIDEO, REGION, NOW)));
        found.forEach(c -> assertFalse(c.ads().isEmpty()));
    }

    @Test
    void aMissLoadsOnceAndTheNextReadIsAHit() {
        CampaignId id = campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache();
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertEquals(1, count("adserve.cache.db.loads"));
        assertEquals(1, count("adserve.cache.requests", "result", "hit"));
        assertEquals(1, count("adserve.cache.requests", "result", "miss"));
        assertNotNull(redis.opsForValue().get(KEY));
        assertTrue(redis.opsForSet().isMember(RedisCandidateCache.KEY_REGISTRY, KEY));
        Long ttl = redis.getExpire(KEY, TimeUnit.SECONDS);
        assertTrue(ttl != null && ttl > 0 && ttl <= 30, "entry has the configured TTL, was " + ttl);
    }

    @Test
    void cachedCampaignsRoundTripExactly() {
        campaign(AdFormat.BANNER);
        CampaignId regional = campaign(AdFormat.BANNER);
        PgFixtures.setRegions(fixtures, regional, REGION);
        RedisCandidateCache cache = cache();
        List<ServableCampaign> fromDb = cache.candidates(AdFormat.BANNER, REGION);
        List<ServableCampaign> fromRedis = cache.candidates(AdFormat.BANNER, REGION);
        assertEquals(1, count("adserve.cache.requests", "result", "hit"));
        assertEquals(fromDb, fromRedis);
    }

    // CCH-02
    @Test
    void hundredConcurrentMissesCauseOneDatabaseLoad() throws Exception {
        CampaignId id = campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache();
        gated.arm();
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<ServableCampaign>>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(100)) {
            for (int i = 0; i < 100; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return cache.candidates(AdFormat.BANNER, REGION);
                }));
            }
            go.countDown();
            assertTrue(gated.awaitEntered(), "the leader reached the database");
            Thread.sleep(200); // let the others pile up behind it
            gated.release();
            for (Future<List<ServableCampaign>> r : results) {
                assertEquals(Set.of(id), ids(r.get(10, TimeUnit.SECONDS)));
            }
        }
        assertEquals(1, count("adserve.cache.db.loads"));
        assertEquals(1, gated.connections());
    }

    // CCH-03
    @Test
    void anEntryWithAnotherSchemaVersionOrUnreadableJsonIsAMiss() {
        CampaignId id = campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache();
        redis.opsForValue().set(KEY, "{\"schemaVersion\":99,\"campaigns\":[]}");
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertTrue(redis.opsForValue().get(KEY).contains("\"schemaVersion\":1"), "rewritten in the current schema");

        redis.opsForValue().set(KEY, "not json");
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertEquals(2, count("adserve.cache.db.loads"));
        assertEquals(0, count("adserve.cache.requests", "result", "hit"));
    }

    // CCH-01 (adapter level; the full-stack test covers the after-commit listener)
    @Test
    void evictionRemovesEveryEntrySoTheNextReadSeesTheChange() {
        CampaignId id = campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache();
        cache.candidates(AdFormat.BANNER, REGION);
        cache.candidates(AdFormat.BANNER, "IN-MH");
        PgFixtures.setStatus(fixtures, id, "PAUSED");
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)), "stale until evicted");

        cache.evictAll();
        assertNull(redis.opsForValue().get(KEY));
        assertNull(redis.opsForValue().get(RedisCandidateCache.keyFor(AdFormat.BANNER, "IN-MH")));
        assertEquals(0, redis.opsForSet().size(RedisCandidateCache.KEY_REGISTRY));
        assertEquals(Set.of(), ids(cache.candidates(AdFormat.BANNER, REGION)));
    }

    @Test
    void aLoadThatStartedBeforeAnEvictionDoesNotWriteItsResultBack() throws Exception {
        campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache();
        gated.arm();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<List<ServableCampaign>> inFlight = pool.submit(() -> cache.candidates(AdFormat.BANNER, REGION));
            assertTrue(gated.awaitEntered());
            cache.evictAll(); // a campaign change committed while the load was running
            gated.release();
            assertEquals(1, inFlight.get(10, TimeUnit.SECONDS).size());
        }
        assertNull(redis.opsForValue().get(KEY), "the possibly stale result was not cached");
        cache.candidates(AdFormat.BANNER, REGION);
        assertEquals(2, count("adserve.cache.db.loads"));
        assertNotNull(redis.opsForValue().get(KEY));
    }

    @Test
    void evictionWithRedisDownDoesNotThrow() {
        RedisCandidateCache cache = cache(deadRedis, 10, Duration.ofSeconds(2));
        cache.evictAll();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    // SRV-08
    @Test
    void withRedisDownCandidatesComeFromTheDatabaseAndTheBreakerOpens() {
        CampaignId id = campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache(deadRedis, 10, Duration.ofSeconds(2));
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertTrue(breaker.isOpen(), "read and write failures trip the breaker");
        double errorsWhenOpened = count("adserve.cache.requests", "result", "error");
        assertTrue(errorsWhenOpened >= 3);

        for (int i = 0; i < 5; i++) {
            assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        }
        assertEquals(errorsWhenOpened, count("adserve.cache.requests", "result", "error"), "Redis is skipped while open");
        assertEquals(7, count("adserve.cache.db.loads"));
        assertEquals(1.0, registry.get("adserve.cache.breaker.open").gauge().value());
    }

    // SRV-09
    @Test
    void withRedisAndTheDatabaseDownTheSourceIsUnavailable() {
        campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache(deadRedis, 10, Duration.ofSeconds(2));
        gated.fail();
        assertThrows(CandidateSourceUnavailable.class, () -> cache.candidates(AdFormat.BANNER, REGION));
    }

    @Test
    void aCachedListIsStillServedWhileTheDatabaseIsDown() {
        CampaignId id = campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache();
        cache.candidates(AdFormat.BANNER, REGION);
        gated.fail();
        assertEquals(Set.of(id), ids(cache.candidates(AdFormat.BANNER, REGION)));
        assertThrows(CandidateSourceUnavailable.class, () -> cache.candidates(AdFormat.NATIVE, REGION));
    }

    @Test
    void databaseLoadsBeyondTheConcurrencyLimitFailFast() throws Exception {
        campaign(AdFormat.BANNER);
        RedisCandidateCache cache = cache(redis, 1, Duration.ofMillis(100));
        gated.arm();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<List<ServableCampaign>> holder = pool.submit(() -> cache.candidates(AdFormat.BANNER, REGION));
            assertTrue(gated.awaitEntered());
            CandidateSourceUnavailable e = assertThrows(CandidateSourceUnavailable.class,
                    () -> cache.candidates(AdFormat.NATIVE, REGION));
            assertTrue(e.getMessage().contains("saturated"), e.getMessage());
            gated.release();
            assertEquals(1, holder.get(10, TimeUnit.SECONDS).size());
        }
    }

    /** A DataSource that can hold the next connection request until released, or fail every request. */
    static final class GatedDataSource extends DelegatingDataSource {
        private volatile CountDownLatch entered;
        private volatile CountDownLatch release;
        private volatile boolean failing;
        private final java.util.concurrent.atomic.AtomicInteger connections = new java.util.concurrent.atomic.AtomicInteger();

        GatedDataSource(javax.sql.DataSource target) {
            super(target);
        }

        void arm() {
            entered = new CountDownLatch(1);
            release = new CountDownLatch(1);
        }

        boolean awaitEntered() throws InterruptedException {
            return entered.await(10, TimeUnit.SECONDS);
        }

        void release() {
            if (release != null) {
                release.countDown();
            }
        }

        void fail() {
            failing = true;
        }

        void reset() {
            failing = false;
            release();
            entered = null;
            release = null;
            connections.set(0);
        }

        int connections() {
            return connections.get();
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (failing) {
                throw new SQLException("injected: database unreachable", "08001");
            }
            connections.incrementAndGet();
            CountDownLatch in = entered;
            CountDownLatch out = release;
            if (in != null && out != null) {
                in.countDown();
                try {
                    if (!out.await(10, TimeUnit.SECONDS)) {
                        throw new SQLException("gate never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("interrupted at gate", e);
                }
            }
            return super.getConnection();
        }
    }
}
