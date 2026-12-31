package com.adserve.campaign.infrastructure;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Row of table campaigns plus its ads. A persistence shape only: every rule lives in the Campaign aggregate, which
 * {@link JpaCampaignRepository} rebuilds (and so re-validates) on every load.
 */
@Entity
@Table(name = "campaigns")
public class CampaignEntity {
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "advertiser_id", nullable = false, columnDefinition = "uuid")
    private UUID advertiserId;

    @Column(name = "name", nullable = false, columnDefinition = "text")
    private String name;

    @Column(name = "status", nullable = false, columnDefinition = "text")
    private String status;

    @Column(name = "bid_minor", nullable = false)
    private long bidMinor;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, length = 3, columnDefinition = "char(3)")
    private String currency;

    @Column(name = "start_at", nullable = false, columnDefinition = "timestamptz")
    private Instant startAt;

    @Column(name = "end_at", nullable = false, columnDefinition = "timestamptz")
    private Instant endAt;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "keywords", nullable = false, columnDefinition = "text[]")
    private String[] keywords;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "categories", nullable = false, columnDefinition = "text[]")
    private String[] categories;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "regions", nullable = false, columnDefinition = "text[]")
    private String[] regions;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "audience_segments", nullable = false, columnDefinition = "text[]")
    private String[] audienceSegments;

    /** null until first persisted; Hibernate then writes 0 and increments it on every update. */
    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "campaign_id", nullable = false)
    @OrderBy("id")
    private List<AdEntity> ads = new ArrayList<>();

    protected CampaignEntity() { }

    CampaignEntity(UUID id, Instant createdAt) {
        this.id = id;
        this.createdAt = createdAt;
    }

    UUID getId() { return id; }
    UUID getAdvertiserId() { return advertiserId; }
    String getName() { return name; }
    String getStatus() { return status; }
    long getBidMinor() { return bidMinor; }
    String getCurrency() { return currency; }
    Instant getStartAt() { return startAt; }
    Instant getEndAt() { return endAt; }
    String[] getKeywords() { return keywords; }
    String[] getCategories() { return categories; }
    String[] getRegions() { return regions; }
    String[] getAudienceSegments() { return audienceSegments; }
    Long getVersion() { return version; }
    Instant getUpdatedAt() { return updatedAt; }
    List<AdEntity> getAds() { return ads; }

    void setAdvertiserId(UUID advertiserId) { this.advertiserId = advertiserId; }
    void setName(String name) { this.name = name; }
    void setStatus(String status) { this.status = status; }
    void setBidMinor(long bidMinor) { this.bidMinor = bidMinor; }
    void setCurrency(String currency) { this.currency = currency; }
    void setStartAt(Instant startAt) { this.startAt = startAt; }
    void setEndAt(Instant endAt) { this.endAt = endAt; }
    void setKeywords(String[] keywords) { this.keywords = keywords; }
    void setCategories(String[] categories) { this.categories = categories; }
    void setRegions(String[] regions) { this.regions = regions; }
    void setAudienceSegments(String[] audienceSegments) { this.audienceSegments = audienceSegments; }
    void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
