package com.adserve.campaign.application;

import com.adserve.budget.domain.BudgetLedger;
import com.adserve.campaign.domain.Campaign;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.shared.UnitOfWork;

/**
 * UC-01. Creates the campaign and its budget account inside ONE unit of work (a database transaction in production);
 * creation is the only place two aggregates are written together.
 */
public final class CreateCampaignUseCase {
    private final CampaignRepository campaigns;
    private final BudgetLedger ledger;
    private final UnitOfWork unitOfWork;

    public CreateCampaignUseCase(CampaignRepository campaigns, BudgetLedger ledger) {
        this(campaigns, ledger, UnitOfWork.direct());
    }

    public CreateCampaignUseCase(CampaignRepository campaigns, BudgetLedger ledger, UnitOfWork unitOfWork) {
        this.campaigns = campaigns;
        this.ledger = ledger;
        this.unitOfWork = unitOfWork;
    }

    public Campaign create(CreateCampaignCommand command) {
        Campaign campaign = Campaign.create(command.advertiserId(), command.name(), command.bid(),
                command.schedule(), command.targeting(), command.ads());
        return unitOfWork.inTransaction(() -> {
            Campaign saved = campaigns.save(campaign);
            ledger.open(saved.id(), command.budget());
            return saved;
        });
    }
}
