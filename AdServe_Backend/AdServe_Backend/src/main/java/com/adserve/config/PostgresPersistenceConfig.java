package com.adserve.config;

import com.adserve.analytics.application.ApplyTrackingEventUseCase;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.analytics.infrastructure.JdbcStatsRepository;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.budget.infrastructure.PostgresBudgetLedger;
import com.adserve.campaign.application.CampaignEventPublisher;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.campaign.infrastructure.JpaCampaignRepository;
import com.adserve.campaign.infrastructure.SpringCampaignEventPublisher;
import com.adserve.events.TrackingMessageCodec;
import com.adserve.shared.UnitOfWork;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/**
 * Every profile except "memory": PostgreSQL is the authority for campaigns, budgets, reservations, the outbox and
 * the analytics counters (LLD sections 3-5). Campaign events are published as Spring application events, so the
 * cache evictor runs after the surrounding transaction commits.
 */
@Configuration
@Profile("!memory")
public class PostgresPersistenceConfig {

    @Bean
    TrackingMessageCodec trackingMessageCodec(ObjectMapper json) {
        return new TrackingMessageCodec(json);
    }

    @Bean
    CampaignRepository campaignRepository(EntityManagerFactory emf, PlatformTransactionManager transactions,
                                          Clock clock) {
        return new JpaCampaignRepository(SharedEntityManagerCreator.createSharedEntityManager(emf), transactions,
                clock);
    }

    /** Wrapped by ApplicationConfig's metered ledger, which is the one callers get. */
    @Bean
    BudgetLedger rawBudgetLedger(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                                 ObjectMapper json, TrackingMessageCodec codec, EventsProperties events,
                                 ServingProperties serving) {
        return new PostgresBudgetLedger(jdbc, transactions, json, codec, events.topic(), serving.dbTimeout());
    }

    @Bean
    StatsRepository statsRepository(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                                    Clock clock) {
        return new JdbcStatsRepository(jdbc, transactions, clock);
    }

    @Bean
    UnitOfWork unitOfWork(PlatformTransactionManager transactions) {
        return new SpringUnitOfWork(transactions);
    }

    @Bean
    CampaignEventPublisher campaignEventPublisher(ApplicationEventPublisher publisher) {
        return new SpringCampaignEventPublisher(publisher);
    }

    @Bean
    ApplyTrackingEventUseCase applyTrackingEventUseCase(StatsRepository stats) {
        return new ApplyTrackingEventUseCase(stats);
    }
}
