package com.adserve.analytics;

import com.adserve.analytics.domain.DailyStats;
import com.adserve.analytics.infrastructure.JdbcStatsRepository;
import com.adserve.shared.CampaignId;
import com.adserve.testsupport.TestPostgres;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcStatsRepositoryTest {
    private static final LocalDate DAY1 = LocalDate.of(2026, 11, 1);
    private static final LocalDate DAY2 = LocalDate.of(2026, 11, 2);
    private static final LocalDate DAY3 = LocalDate.of(2026, 11, 3);

    private static HikariDataSource ds;
    private JdbcStatsRepository stats;

    @BeforeAll
    static void startDatabase() {
        ds = TestPostgres.newDatabase(16);
    }

    @AfterAll
    static void closeDatabase() {
        ds.close();
    }

    @BeforeEach
    void fresh() {
        TestPostgres.truncateAll(ds);
        stats = new JdbcStatsRepository(new NamedParameterJdbcTemplate(ds), new JdbcTransactionManager(ds),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    // ANL-03
    @Test
    void theSameEventIdIsCountedOnce() {
        CampaignId id = CampaignId.newId();
        assertTrue(stats.applyOnce("r1:IMP", id, DAY2, 1, 0));
        assertFalse(stats.applyOnce("r1:IMP", id, DAY2, 1, 0));
        assertTrue(stats.applyOnce("r1:CLK", id, DAY2, 0, 1));
        assertFalse(stats.applyOnce("r1:CLK", id, DAY2, 0, 1));
        assertEquals(List.of(new DailyStats(DAY2, 1, 1)), stats.daily(id, DAY1, DAY3));
    }

    @Test
    void concurrentRedeliveriesOfOneEventCountOnce() throws Exception {
        CampaignId id = CampaignId.newId();
        AtomicInteger applied = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(12)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 48; i++) {
                futures.add(pool.submit(() -> {
                    if (stats.applyOnce("dup:IMP", id, DAY2, 1, 0)) {
                        applied.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertEquals(1, applied.get());
        assertEquals(List.of(new DailyStats(DAY2, 1, 0)), stats.daily(id, DAY2, DAY2));
    }

    // ANL-04
    @Test
    void outOfOrderDeliveryGivesTheSameTotals() {
        record Ev(String id, LocalDate day, long imps, long clicks) { }
        List<Ev> events = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            LocalDate day = i % 3 == 0 ? DAY1 : (i % 3 == 1 ? DAY2 : DAY3);
            events.add(new Ev("r" + i + ":IMP", day, 1, 0));
            if (i % 4 == 0) {
                events.add(new Ev("r" + i + ":CLK", day, 0, 1));
            }
        }
        CampaignId inOrder = CampaignId.newId();
        CampaignId shuffled = CampaignId.newId();
        for (Ev e : events) {
            stats.applyOnce(inOrder + "/" + e.id(), inOrder, e.day(), e.imps(), e.clicks());
        }
        List<Ev> mixed = new ArrayList<>(events);
        mixed.addAll(events.subList(0, 10)); // plus some redeliveries
        Collections.shuffle(mixed, new Random(42));
        for (Ev e : mixed) {
            stats.applyOnce(shuffled + "/" + e.id(), shuffled, e.day(), e.imps(), e.clicks());
        }
        assertEquals(stats.daily(inOrder, DAY1, DAY3), stats.daily(shuffled, DAY1, DAY3));
        assertEquals(30, stats.daily(shuffled, DAY1, DAY3).stream().mapToLong(DailyStats::impressions).sum());
        assertEquals(8, stats.daily(shuffled, DAY1, DAY3).stream().mapToLong(DailyStats::clicks).sum());
    }

    // ANL-06
    @Test
    void dateRangeReturnsADailySeriesInOrderAndExcludesOtherCampaigns() {
        CampaignId id = CampaignId.newId();
        CampaignId other = CampaignId.newId();
        stats.applyOnce("a:IMP", id, DAY3, 1, 0);
        stats.applyOnce("b:IMP", id, DAY1, 1, 0);
        stats.applyOnce("c:IMP", id, DAY1, 1, 0);
        stats.applyOnce("c:CLK", id, DAY1, 0, 1);
        stats.applyOnce("d:IMP", other, DAY2, 1, 0);
        assertEquals(List.of(new DailyStats(DAY1, 2, 1), new DailyStats(DAY3, 1, 0)), stats.daily(id, DAY1, DAY3));
        assertEquals(List.of(new DailyStats(DAY1, 2, 1)), stats.daily(id, DAY1, DAY2));
        assertEquals(List.of(), stats.daily(id, DAY2, DAY2));
    }
}
