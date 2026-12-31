package com.adserve.campaign.api;

import com.adserve.api.RequestValues;
import com.adserve.budget.domain.BudgetLimits;
import com.adserve.budget.domain.BudgetView;
import com.adserve.campaign.application.CampaignView;
import com.adserve.campaign.application.CreateCampaignCommand;
import com.adserve.campaign.application.UpdateCampaignCommand;
import com.adserve.campaign.domain.Ad;
import com.adserve.campaign.domain.Campaign;
import com.adserve.shared.AdId;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.CampaignSchedule;
import com.adserve.shared.Money;
import com.adserve.shared.TargetingRules;
import com.adserve.shared.ValidationException;

import java.util.ArrayList;
import java.util.List;

import static com.adserve.api.RequestValues.required;

/** Pure translation between HTTP DTOs and domain commands/views. All input problems surface as ValidationException. */
public final class CampaignApiMapper {
    private CampaignApiMapper() { }

    public static CreateCampaignCommand toCreateCommand(AdvertiserId advertiser, CampaignRequest r) {
        required(r, "request body");
        Money bid = RequestValues.inr(r.bidMinor(), r.currency(), "bidMinor");
        BudgetLimits budget = new BudgetLimits(
                RequestValues.inr(r.totalBudgetMinor(), r.currency(), "totalBudgetMinor"),
                RequestValues.inr(r.dailyBudgetMinor(), r.currency(), "dailyBudgetMinor"));
        return new CreateCampaignCommand(advertiser, r.name(), bid, budget,
                schedule(r), targeting(r.targeting()), ads(r.ads()));
    }

    public static UpdateCampaignCommand toUpdateCommand(AdvertiserId advertiser, CampaignId id, CampaignRequest r) {
        required(r, "request body");
        Money bid = RequestValues.inr(r.bidMinor(), r.currency(), "bidMinor");
        BudgetLimits budget = null;
        if (r.totalBudgetMinor() != null || r.dailyBudgetMinor() != null) {
            if (r.totalBudgetMinor() == null || r.dailyBudgetMinor() == null) {
                throw new ValidationException("provide both totalBudgetMinor and dailyBudgetMinor, or neither");
            }
            budget = new BudgetLimits(RequestValues.inr(r.totalBudgetMinor(), r.currency(), "totalBudgetMinor"),
                    RequestValues.inr(r.dailyBudgetMinor(), r.currency(), "dailyBudgetMinor"));
        }
        return new UpdateCampaignCommand(advertiser, id, r.name(), bid, budget,
                schedule(r), targeting(r.targeting()), ads(r.ads()));
    }

    public static CampaignResponse toResponse(CampaignView view) {
        Campaign c = view.campaign();
        return new CampaignResponse(c.id().toString(), c.name(), c.status().name(), view.servingState().name(),
                c.bid().minor(), c.bid().currency(), c.schedule().startAt(), c.schedule().endAt(),
                targetingDto(c.targeting()), c.ads().stream().map(CampaignApiMapper::adDto).toList(),
                budgetDto(view.budget()), c.version());
    }

    // ---- input ----

    private static CampaignSchedule schedule(CampaignRequest r) {
        return new CampaignSchedule(required(r.startAt(), "startAt"), required(r.endAt(), "endAt"));
    }

    private static TargetingRules targeting(TargetingDto dto) {
        required(dto, "targeting");
        return new TargetingRules(RequestValues.setOf(dto.keywords()), RequestValues.setOf(dto.categories()),
                RequestValues.setOf(dto.regions()), RequestValues.setOf(dto.audienceSegments()));
    }

    private static List<Ad> ads(List<AdDto> dtos) {
        List<Ad> ads = new ArrayList<>();
        if (dtos != null) {
            for (AdDto dto : dtos) {
                required(dto, "ads[]");
                AdId id = dto.id() == null ? AdId.newId() : AdId.of(dto.id());
                ads.add(new Ad(id, RequestValues.adFormat(dto.format(), "ads[].format"), dto.headline(),
                        dto.creativeUrl(), dto.destinationUrl()));
            }
        }
        return ads;
    }

    // ---- output ----

    private static TargetingDto targetingDto(TargetingRules t) {
        return new TargetingDto(sorted(t.keywords()), sorted(t.categories()), sorted(t.regions()),
                sorted(t.audienceSegments()));
    }

    private static List<String> sorted(java.util.Set<String> values) {
        return values.stream().sorted().toList();
    }

    private static AdDto adDto(Ad ad) {
        return new AdDto(ad.id().toString(), ad.format().name(), ad.headline(), ad.creativeUrl(), ad.destinationUrl());
    }

    private static BudgetDto budgetDto(BudgetView b) {
        return new BudgetDto(b.totalLimit().minor(), b.totalSpent().minor(), b.totalReserved().minor(),
                b.remainingTotal().minor(), b.dailyLimit().minor(), b.dailySpent().minor(), b.dailyReserved().minor(),
                b.remainingToday().minor());
    }
}
