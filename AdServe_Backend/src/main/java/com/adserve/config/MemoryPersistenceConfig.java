package com.adserve.config;

import com.adserve.analytics.application.ApplyTrackingEventUseCase;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.memory.InMemoryAdapters;
import com.adserve.serving.domain.CandidateSource;
import com.adserve.tracking.domain.TrackingEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Clock;
import java.util.logging.Logger;

/**
 * Profile "memory": every port is backed by in-process state, so the API runs with no PostgreSQL, Redis or Kafka.
 * Data is lost on restart and is not shared between instances. Not for production.
 */
@Configuration
@Profile("memory")
public class MemoryPersistenceConfig {
    private static final Logger LOG = Logger.getLogger(MemoryPersistenceConfig.class.getName());

    @Bean
    InMemoryAdapters inMemoryAdapters(Clock clock) {
        LOG.warning("Running with in-memory persistence: all data is lost on restart.");
        return new InMemoryAdapters(clock);
    }

    @Bean
    CampaignRepository campaignRepository(InMemoryAdapters adapters) {
        return adapters.campaigns;
    }

    @Bean
    BudgetLedger budgetLedger(InMemoryAdapters adapters) {
        return adapters.ledger;
    }

    @Bean
    StatsRepository statsRepository(InMemoryAdapters adapters) {
        return adapters.stats;
    }

    @Bean
    CandidateSource candidateSource(InMemoryAdapters adapters) {
        return adapters.candidates;
    }

    @Bean
    TrackingEventPublisher trackingEventPublisher(InMemoryAdapters adapters) {
        return adapters.events;
    }

    @Bean
    ApplyTrackingEventUseCase applyTrackingEventUseCase(InMemoryAdapters adapters) {
        return adapters.applyTracking;
    }
}
