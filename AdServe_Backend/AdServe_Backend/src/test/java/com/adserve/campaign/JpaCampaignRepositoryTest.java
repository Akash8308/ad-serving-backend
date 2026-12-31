package com.adserve.campaign;

import com.adserve.campaign.domain.Ad;
import com.adserve.campaign.domain.Campaign;
import com.adserve.campaign.domain.CampaignStatus;
import com.adserve.campaign.domain.ConcurrentModification;
import com.adserve.campaign.infrastructure.JpaCampaignRepository;
import com.adserve.shared.AdFormat;
import com.adserve.shared.Money;
import com.adserve.shared.TargetingRules;
import com.adserve.shared.ValidationException;
import com.adserve.testsupport.TestPostgres;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static com.adserve.testsupport.TestData.ADVERTISER;
import static com.adserve.testsupport.TestData.NOW;
import static com.adserve.testsupport.TestData.ad;
import static com.adserve.testsupport.TestData.draftCampaign;
import static com.adserve.testsupport.TestData.runningSchedule;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The JPA adapter against the Flyway schema: hibernate ddl-auto=validate must accept the mapping. */
class JpaCampaignRepositoryTest {
    private static HikariDataSource ds;
    private static EntityManagerFactory emf;
    private static JpaCampaignRepository repo;

    @BeforeAll
    static void start() {
        ds = TestPostgres.newDatabase(8);
        LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(ds);
        factory.setPackagesToScan("com.adserve.campaign.infrastructure");
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        Properties props = new Properties();
        props.setProperty("hibernate.hbm2ddl.auto", "validate"); // same as spring.jpa.hibernate.ddl-auto
        props.setProperty("hibernate.jdbc.time_zone", "UTC");
        factory.setJpaProperties(props);
        factory.afterPropertiesSet(); // fails here if the mapping and the schema disagree
        emf = factory.getObject();
        repo = new JpaCampaignRepository(SharedEntityManagerCreator.createSharedEntityManager(emf),
                new JpaTransactionManager(emf), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterAll
    static void stop() {
        emf.close();
        ds.close();
    }

    @BeforeEach
    void clean() {
        TestPostgres.truncateAll(ds);
    }

    @Test
    void savedCampaignRoundTripsEveryField() {
        Campaign c = draftCampaign(250, "shoes", "running");
        c.update("Renamed", Money.inr(300), runningSchedule(),
                new TargetingRules(Set.of("shoes"), Set.of("sports"), Set.of("IN-KA", "IN"), Set.of("runners")),
                List.of(ad(AdFormat.BANNER), ad(AdFormat.NATIVE)));
        Campaign saved = repo.save(c);
        assertEquals(0, saved.version());

        Campaign loaded = repo.findById(c.id()).orElseThrow();
        assertEquals(c.id(), loaded.id());
        assertEquals(ADVERTISER, loaded.advertiserId());
        assertEquals("Renamed", loaded.name());
        assertEquals(CampaignStatus.DRAFT, loaded.status());
        assertEquals(Money.inr(300), loaded.bid());
        assertEquals(c.schedule(), loaded.schedule());
        assertEquals(c.targeting(), loaded.targeting());
        assertEquals(Set.copyOf(c.ads()), Set.copyOf(loaded.ads())); // stored order is by ad id
        assertEquals(0, loaded.version());
    }

    @Test
    void everySaveIncrementsTheVersionAndAdsAreUpdatedAddedAndRemoved() {
        Campaign c = draftCampaign(250, "shoes");
        repo.save(c);
        Campaign v0 = repo.findById(c.id()).orElseThrow();
        Ad kept = v0.ads().get(0);
        Ad changed = new Ad(kept.id(), kept.format(), "New headline", kept.creativeUrl(), kept.destinationUrl());
        Ad added = ad(AdFormat.VIDEO);
        v0.update(v0.name(), v0.bid(), v0.schedule(), v0.targeting(), List.of(changed, added));
        Campaign v1 = repo.save(v0);
        assertEquals(1, v1.version());

        Campaign loaded = repo.findById(c.id()).orElseThrow();
        assertEquals(1, loaded.version());
        assertEquals(Set.of(changed, added), Set.copyOf(loaded.ads()));

        loaded.update(loaded.name(), loaded.bid(), loaded.schedule(), loaded.targeting(), List.of(added));
        repo.save(loaded);
        Campaign v2 = repo.findById(c.id()).orElseThrow();
        assertEquals(2, v2.version());
        assertEquals(List.of(added), v2.ads());

        v2.activate(NOW);
        assertEquals(3, repo.save(v2).version());
        assertEquals(CampaignStatus.ACTIVE, repo.findById(c.id()).orElseThrow().status());
    }

    // CMP-10
    @Test
    void concurrentEditsFromTheSameVersionConflict() {
        Campaign c = draftCampaign(250, "shoes");
        repo.save(c);
        Campaign first = repo.findById(c.id()).orElseThrow();
        Campaign second = repo.findById(c.id()).orElseThrow();
        first.update("First", first.bid(), first.schedule(), first.targeting(), first.ads());
        repo.save(first);
        second.update("Second", second.bid(), second.schedule(), second.targeting(), second.ads());
        assertThrows(ConcurrentModification.class, () -> repo.save(second));
        assertEquals("First", repo.findById(c.id()).orElseThrow().name());
    }

    @Test
    void parallelSavesOfTheSameVersionLetExactlyOneWin() throws Exception {
        Campaign c = draftCampaign(250, "shoes");
        repo.save(c);
        int writers = 6;
        List<Thread> threads = new ArrayList<>();
        List<Throwable> conflicts = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < writers; i++) {
            Campaign copy = repo.findById(c.id()).orElseThrow();
            String name = "Writer " + i;
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                    copy.update(name, copy.bid(), copy.schedule(), copy.targeting(), copy.ads());
                    repo.save(copy);
                } catch (ConcurrentModification e) {
                    conflicts.add(e);
                } catch (Throwable t) {
                    conflicts.add(new AssertionError("unexpected " + t, t));
                }
            }));
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }
        assertTrue(conflicts.stream().allMatch(ConcurrentModification.class::isInstance), conflicts::toString);
        assertEquals(writers - 1, conflicts.size());
        assertEquals(1, repo.findById(c.id()).orElseThrow().version());
    }

    @Test
    void anAdIdOwnedByAnotherCampaignIsRejected() {
        Campaign owner = draftCampaign(250, "shoes");
        repo.save(owner);
        Ad stolen = owner.ads().get(0);
        Campaign thief = draftCampaign(250, "shoes");
        thief.update(thief.name(), thief.bid(), thief.schedule(), thief.targeting(), List.of(stolen));
        assertThrows(ValidationException.class, () -> repo.save(thief));
        assertTrue(repo.findById(thief.id()).isEmpty());
    }
}
