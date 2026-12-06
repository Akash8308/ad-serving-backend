package com.adserve.config;

import com.adserve.analytics.application.GetCampaignAnalyticsUseCase;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.api.security.AdvertiserAuthenticator;
import com.adserve.api.security.ConfiguredPublisherAuthenticator;
import com.adserve.api.security.DevTokenAdvertiserAuthenticator;
import com.adserve.api.security.PublisherAuthenticator;
import com.adserve.api.security.RejectAllAdvertiserAuthenticator;
import com.adserve.budget.application.ExpireReservationsUseCase;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.campaign.application.CampaignEventPublisher;
import com.adserve.campaign.application.CreateCampaignUseCase;
import com.adserve.campaign.application.ManageCampaignUseCase;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.serving.application.ServeAdUseCase;
import com.adserve.serving.domain.AdSelectionPolicy;
import com.adserve.serving.domain.BidTimesRelevancePolicy;
import com.adserve.serving.domain.CandidateSource;
import com.adserve.tracking.application.RecordClickUseCase;
import com.adserve.tracking.application.RecordImpressionUseCase;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.domain.TrackingTokenCodec;
import com.adserve.tracking.infrastructure.HmacTrackingTokenCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Composition root: wires use cases to whichever port implementations are active. The ports themselves come from
 * MemoryPersistenceConfig ("memory" profile) today and from the PostgreSQL/Redis/Kafka adapters later.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({TrackingProperties.class, SecurityProperties.class})
public class ApplicationConfig {
    private static final Logger LOG = Logger.getLogger(ApplicationConfig.class.getName());

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    AdSelectionPolicy adSelectionPolicy() {
        return new BidTimesRelevancePolicy();
    }

    @Bean
    CampaignEventPublisher campaignEventPublisher() {
        return new LoggingCampaignEventPublisher();
    }

    @Bean
    TrackingTokenCodec trackingTokenCodec(TrackingProperties properties) {
        Map<String, byte[]> keys = new HashMap<>();
        properties.keys().forEach((id, base64) -> keys.put(id, Base64.getDecoder().decode(base64)));
        return new HmacTrackingTokenCodec(properties.signingKeyId(), keys);
    }

    @Bean
    CreateCampaignUseCase createCampaignUseCase(CampaignRepository campaigns, BudgetLedger ledger) {
        return new CreateCampaignUseCase(campaigns, ledger);
    }

    @Bean
    ManageCampaignUseCase manageCampaignUseCase(CampaignRepository campaigns, BudgetLedger ledger,
                                                CampaignEventPublisher events, Clock clock) {
        return new ManageCampaignUseCase(campaigns, ledger, events, clock);
    }

    @Bean
    ServeAdUseCase serveAdUseCase(CandidateSource candidates, AdSelectionPolicy policy, BudgetLedger ledger,
                                  TrackingTokenCodec codec, Clock clock,
                                  @Value("${adserve.budget.reservation-ttl}") Duration reservationTtl,
                                  @Value("${adserve.serving.max-reservation-attempts}") int maxAttempts) {
        return new ServeAdUseCase(candidates, policy, ledger, codec, clock, reservationTtl, maxAttempts);
    }

    @Bean
    RecordImpressionUseCase recordImpressionUseCase(TrackingTokenCodec codec, TrackingEventPublisher publisher, Clock clock) {
        return new RecordImpressionUseCase(codec, publisher, clock);
    }

    @Bean
    RecordClickUseCase recordClickUseCase(TrackingTokenCodec codec, BudgetLedger ledger, Clock clock) {
        return new RecordClickUseCase(codec, ledger, clock);
    }

    @Bean
    GetCampaignAnalyticsUseCase getCampaignAnalyticsUseCase(CampaignRepository campaigns, BudgetLedger ledger,
                                                            StatsRepository stats, Clock clock) {
        return new GetCampaignAnalyticsUseCase(campaigns, ledger, stats, clock);
    }

    @Bean
    ExpireReservationsUseCase expireReservationsUseCase(BudgetLedger ledger, Clock clock,
                                                        @Value("${adserve.budget.expiry-sweep-batch-size}") int batchSize) {
        return new ExpireReservationsUseCase(ledger, clock, batchSize);
    }

    @Bean
    ReservationExpirySweeper reservationExpirySweeper(ExpireReservationsUseCase useCase) {
        return new ReservationExpirySweeper(useCase);
    }

    @Bean
    AdvertiserAuthenticator advertiserAuthenticator(SecurityProperties properties) {
        if ("dev-token".equals(properties.advertiserAuth())) {
            LOG.warning("adserve.security.advertiser-auth=dev-token: the bearer token is the advertiser id. "
                    + "DEVELOPMENT ONLY - anyone can act as any advertiser.");
            return new DevTokenAdvertiserAuthenticator();
        }
        LOG.warning("No advertiser authentication configured: every management request will be rejected with 401.");
        return new RejectAllAdvertiserAuthenticator();
    }

    @Bean
    PublisherAuthenticator publisherAuthenticator(SecurityProperties properties) {
        if (properties.publishers().isEmpty()) {
            LOG.warning("No publisher API keys configured (adserve.security.publishers.*): /ads/serve will reject every request.");
        }
        return new ConfiguredPublisherAuthenticator(properties.publishers());
    }
}
