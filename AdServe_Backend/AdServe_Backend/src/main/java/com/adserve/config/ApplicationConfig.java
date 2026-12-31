package com.adserve.config;

import com.adserve.analytics.application.GetCampaignAnalyticsUseCase;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.api.security.AdvertiserAuthenticator;
import com.adserve.api.security.ConfiguredPublisherAuthenticator;
import com.adserve.api.security.DevTokenAdvertiserAuthenticator;
import com.adserve.api.security.JwtAdvertiserAuthenticator;
import com.adserve.api.security.PublisherAuthenticator;
import com.adserve.api.security.RejectAllAdvertiserAuthenticator;
import com.adserve.budget.application.ExpireReservationsUseCase;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.budget.infrastructure.MeteredBudgetLedger;
import com.adserve.campaign.application.CampaignEventPublisher;
import com.adserve.campaign.application.CreateCampaignUseCase;
import com.adserve.campaign.application.ManageCampaignUseCase;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.ops.ServeMetrics;
import com.adserve.serving.application.ServeAdUseCase;
import com.adserve.serving.domain.AdSelectionPolicy;
import com.adserve.serving.domain.BidTimesRelevancePolicy;
import com.adserve.serving.domain.CandidateSource;
import com.adserve.shared.UnitOfWork;
import com.adserve.tracking.application.RecordClickUseCase;
import com.adserve.tracking.application.RecordImpressionUseCase;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.domain.TrackingTokenCodec;
import com.adserve.tracking.infrastructure.HmacTrackingTokenCodec;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Composition root: wires use cases to whichever port implementations the active profile provides.
 * <ul>
 *   <li>"memory": {@link MemoryPersistenceConfig} - in-process state, no external services.</li>
 *   <li>default (not "memory"): {@link PostgresPersistenceConfig}, {@link RedisCacheConfig},
 *       {@link KafkaEventsConfig}.</li>
 * </ul>
 * Both profiles register the same bean names (LLD section 2), so nothing here depends on the profile.
 */
@Configuration
@EnableConfigurationProperties({TrackingProperties.class, SecurityProperties.class, BudgetProperties.class,
        ServingProperties.class, EventsProperties.class})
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

    /** Every caller sees the metered ledger; the profile config supplies the raw one as "rawBudgetLedger". */
    @Bean
    @Primary
    BudgetLedger budgetLedger(@Qualifier("rawBudgetLedger") BudgetLedger rawBudgetLedger, MeterRegistry registry) {
        return new MeteredBudgetLedger(rawBudgetLedger, registry);
    }

    @Bean
    ServeMetrics serveMetrics(MeterRegistry registry) {
        return new ServeMetrics(registry);
    }

    @Bean
    TrackingTokenCodec trackingTokenCodec(TrackingProperties properties) {
        Map<String, byte[]> keys = new HashMap<>();
        properties.keys().forEach((id, base64) -> keys.put(id, Base64.getDecoder().decode(base64)));
        return new HmacTrackingTokenCodec(properties.signingKeyId(), keys);
    }

    @Bean
    CreateCampaignUseCase createCampaignUseCase(CampaignRepository campaigns, BudgetLedger ledger, UnitOfWork unitOfWork) {
        return new CreateCampaignUseCase(campaigns, ledger, unitOfWork);
    }

    @Bean
    ManageCampaignUseCase manageCampaignUseCase(CampaignRepository campaigns, BudgetLedger ledger,
                                                CampaignEventPublisher events, Clock clock, UnitOfWork unitOfWork) {
        return new ManageCampaignUseCase(campaigns, ledger, events, clock, unitOfWork);
    }

    @Bean
    ServeAdUseCase serveAdUseCase(CandidateSource candidates, AdSelectionPolicy policy, BudgetLedger ledger,
                                  TrackingTokenCodec codec, Clock clock, BudgetProperties budget,
                                  ServingProperties serving) {
        return new ServeAdUseCase(candidates, policy, ledger, codec, clock, budget.reservationTtl(),
                serving.maxReservationAttempts());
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
    ExpireReservationsUseCase expireReservationsUseCase(BudgetLedger ledger, Clock clock, BudgetProperties budget) {
        return new ExpireReservationsUseCase(ledger, clock, budget.expirySweepBatchSize());
    }

    @Bean
    ReservationExpirySweeper reservationExpirySweeper(ExpireReservationsUseCase useCase) {
        return new ReservationExpirySweeper(useCase);
    }

    @Bean
    AdvertiserAuthenticator advertiserAuthenticator(SecurityProperties properties, Clock clock) {
        String mode = properties.advertiserAuth();
        if ("jwt".equals(mode)) {
            SecurityProperties.Jwt jwt = properties.jwt();
            return new JwtAdvertiserAuthenticator(jwt.issuer(), jwt.audience(), jwt.hmacSecret(), jwt.jwkSetUri(),
                    jwt.advertiserClaim(), jwt.clockSkew(), clock);
        }
        if ("dev-token".equals(mode)) {
            LOG.warning("adserve.security.advertiser-auth=dev-token: the bearer token is the advertiser id. "
                    + "DEVELOPMENT ONLY - anyone can act as any advertiser.");
            return new DevTokenAdvertiserAuthenticator();
        }
        if (mode != null && !mode.isBlank()) {
            throw new IllegalStateException("unknown adserve.security.advertiser-auth=" + mode
                    + " (expected jwt or dev-token)");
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
