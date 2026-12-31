package com.adserve.campaign.infrastructure;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.util.UUID;

/** Row of table ads. Owned by {@link CampaignEntity} through a unidirectional one-to-many (LLD section 4.1). */
@Entity
@Table(name = "ads")
public class AdEntity {
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "format", nullable = false, columnDefinition = "text")
    private String format;

    @Column(name = "headline", nullable = false, columnDefinition = "text")
    private String headline;

    @Column(name = "creative_url", nullable = false, columnDefinition = "text")
    private String creativeUrl;

    @Column(name = "destination_url", nullable = false, columnDefinition = "text")
    private String destinationUrl;

    protected AdEntity() { }

    AdEntity(UUID id) {
        this.id = id;
    }

    UUID getId() { return id; }
    String getFormat() { return format; }
    String getHeadline() { return headline; }
    String getCreativeUrl() { return creativeUrl; }
    String getDestinationUrl() { return destinationUrl; }

    void setFormat(String format) { this.format = format; }
    void setHeadline(String headline) { this.headline = headline; }
    void setCreativeUrl(String creativeUrl) { this.creativeUrl = creativeUrl; }
    void setDestinationUrl(String destinationUrl) { this.destinationUrl = destinationUrl; }
}
