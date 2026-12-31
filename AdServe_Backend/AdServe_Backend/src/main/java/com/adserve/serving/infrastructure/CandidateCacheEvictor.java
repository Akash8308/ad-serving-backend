package com.adserve.serving.infrastructure;

import com.adserve.campaign.domain.CampaignEvent;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Drops all cached candidate lists once a campaign change has committed (LLD section 6.2), so a pause or edit is
 * visible to serving immediately on this instance and within the cache TTL everywhere else.
 */
public class CandidateCacheEvictor {
    private static final Logger LOG = Logger.getLogger(CandidateCacheEvictor.class.getName());

    private final RedisCandidateCache cache;

    public CandidateCacheEvictor(RedisCandidateCache cache) {
        this.cache = cache;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(CampaignEvent event) {
        try {
            cache.evictAll();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "candidate cache eviction failed after " + event, e);
        }
    }
}
