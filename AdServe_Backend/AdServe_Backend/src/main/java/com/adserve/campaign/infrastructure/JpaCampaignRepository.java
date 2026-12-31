package com.adserve.campaign.infrastructure;

import com.adserve.campaign.domain.Ad;
import com.adserve.campaign.domain.Campaign;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.campaign.domain.CampaignStatus;
import com.adserve.campaign.domain.ConcurrentModification;
import com.adserve.shared.AdFormat;
import com.adserve.shared.AdId;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.CampaignSchedule;
import com.adserve.shared.Money;
import com.adserve.shared.TargetingRules;
import com.adserve.shared.ValidationException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.OptimisticLockException;
import org.hibernate.StaleStateException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * CampaignRepository on PostgreSQL through JPA (LLD section 4.2). Optimistic locking uses campaigns.version:
 * the version the caller loaded must still be the stored one, otherwise {@link ConcurrentModification} (CMP-10).
 * Each call joins the caller's transaction (the use case's UnitOfWork) or opens its own.
 */
public final class JpaCampaignRepository implements CampaignRepository {
    private final EntityManager em;
    private final TransactionTemplate tx;
    private final Clock clock;

    public JpaCampaignRepository(EntityManager em, PlatformTransactionManager transactions, Clock clock) {
        this.em = em;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.clock = clock;
    }

    @Override
    public Campaign save(Campaign campaign) {
        try {
            return tx.execute(s -> doSave(campaign));
        } catch (OptimisticLockException | StaleStateException | ObjectOptimisticLockingFailureException e) {
            throw conflict(campaign.id());
        }
    }

    private Campaign doSave(Campaign c) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS); // timestamptz keeps microseconds
        CampaignEntity entity = em.find(CampaignEntity.class, c.id().value());
        if (entity == null) {
            rejectForeignAds(c);
            entity = new CampaignEntity(c.id().value(), now);
            copy(c, entity);
            entity.setUpdatedAt(now);
            em.persist(entity);
        } else {
            if (entity.getVersion() == null || entity.getVersion() != c.version()) {
                throw conflict(c.id());
            }
            rejectForeignAds(c);
            copy(c, entity);
            // Always dirty, so the version increments on every save, exactly like the in-memory repository.
            Instant previous = entity.getUpdatedAt();
            entity.setUpdatedAt(now.isAfter(previous) ? now : previous.plus(1, ChronoUnit.MICROS));
        }
        em.flush(); // the FK target must exist for ledger.open; also surfaces version conflicts here, not at commit
        return c.withVersion(entity.getVersion());
    }

    @Override
    public Optional<Campaign> findById(CampaignId id) {
        return tx.execute(s -> Optional.ofNullable(em.find(CampaignEntity.class, id.value())).map(this::toDomain));
    }

    // ---- mapping ----

    private void rejectForeignAds(Campaign c) {
        List<UUID> ids = c.ads().stream().map(ad -> ad.id().value()).toList();
        @SuppressWarnings("unchecked")
        List<Object[]> owners = em.createNativeQuery("SELECT id, campaign_id FROM ads WHERE id IN (:ids)")
                .setParameter("ids", ids)
                .getResultList();
        for (Object[] row : owners) {
            if (!c.id().value().toString().equals(String.valueOf(row[1]))) {
                throw new ValidationException("ad " + row[0] + " belongs to another campaign");
            }
        }
    }

    private static void copy(Campaign c, CampaignEntity e) {
        e.setAdvertiserId(c.advertiserId().value());
        e.setName(c.name());
        e.setStatus(c.status().name());
        e.setBidMinor(c.bid().minor());
        e.setCurrency(c.bid().currency());
        e.setStartAt(c.schedule().startAt());
        e.setEndAt(c.schedule().endAt());
        TargetingRules t = c.targeting();
        setIfChanged(e.getKeywords(), sorted(t.keywords()), e::setKeywords);
        setIfChanged(e.getCategories(), sorted(t.categories()), e::setCategories);
        setIfChanged(e.getRegions(), sorted(t.regions()), e::setRegions);
        setIfChanged(e.getAudienceSegments(), sorted(t.audienceSegments()), e::setAudienceSegments);
        syncAds(c.ads(), e.getAds());
    }

    /** Update in place, add new, remove missing (orphanRemoval deletes the rows). */
    private static void syncAds(List<Ad> wanted, List<AdEntity> current) {
        Map<UUID, AdEntity> byId = new HashMap<>();
        for (AdEntity a : current) {
            byId.put(a.getId(), a);
        }
        Set<UUID> keep = new HashSet<>();
        for (Ad ad : wanted) {
            UUID id = ad.id().value();
            keep.add(id);
            AdEntity entity = byId.get(id);
            if (entity == null) {
                entity = new AdEntity(id);
                current.add(entity);
            }
            entity.setFormat(ad.format().name());
            entity.setHeadline(ad.headline());
            entity.setCreativeUrl(ad.creativeUrl());
            entity.setDestinationUrl(ad.destinationUrl());
        }
        current.removeIf(a -> !keep.contains(a.getId()));
    }

    private Campaign toDomain(CampaignEntity e) {
        List<Ad> ads = e.getAds().stream()
                .map(a -> new Ad(new AdId(a.getId()), AdFormat.valueOf(a.getFormat()), a.getHeadline(),
                        a.getCreativeUrl(), a.getDestinationUrl()))
                .toList();
        return Campaign.restore(
                new CampaignId(e.getId()),
                new AdvertiserId(e.getAdvertiserId()),
                e.getVersion(),
                e.getName(),
                CampaignStatus.valueOf(e.getStatus()),
                new Money(e.getBidMinor(), e.getCurrency().trim()),
                new CampaignSchedule(e.getStartAt(), e.getEndAt()),
                new TargetingRules(set(e.getKeywords()), set(e.getCategories()), set(e.getRegions()),
                        set(e.getAudienceSegments())),
                ads);
    }

    private static String[] sorted(Collection<String> values) {
        return values.stream().sorted().toArray(String[]::new);
    }

    /** Arrays compare by identity in Hibernate's dirty check; only replace one whose content really changed. */
    private static void setIfChanged(String[] current, String[] next, Consumer<String[]> setter) {
        if (!Arrays.equals(current, next)) {
            setter.accept(next);
        }
    }

    private static Set<String> set(String[] values) {
        return values == null ? Set.of() : new HashSet<>(Arrays.asList(values));
    }

    private static ConcurrentModification conflict(CampaignId id) {
        return new ConcurrentModification("campaign " + id + " was modified concurrently");
    }
}
