package com.adserve.budget;

import com.adserve.budget.domain.BudgetLedger;
import com.adserve.budget.infrastructure.PostgresBudgetLedger;
import com.adserve.events.TrackingMessageCodec;
import com.adserve.shared.CampaignId;
import com.adserve.testsupport.PgFixtures;
import com.adserve.testsupport.TestPostgres;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.time.Duration;

import static com.adserve.testsupport.TestData.limits;

/** BUD-01..12 against real PostgreSQL: the same contract the in-memory ledger passes. */
class PostgresBudgetLedgerContractTest extends BudgetLedgerContract {
    private static HikariDataSource dataSource;
    private static NamedParameterJdbcTemplate jdbc;

    @BeforeAll
    static void startDatabase() {
        dataSource = TestPostgres.newDatabase(40); // BUD-11 runs 32 concurrent reservers
        jdbc = new NamedParameterJdbcTemplate(dataSource);
    }

    @AfterAll
    static void closeDatabase() {
        dataSource.close();
    }

    @Override
    BudgetLedger newLedger() {
        TestPostgres.truncateAll(dataSource);
        ObjectMapper json = new ObjectMapper();
        // Generous statement timeout: the contention tests queue 32 transactions on one budget row.
        return new PostgresBudgetLedger(jdbc, new JdbcTransactionManager(dataSource), json,
                new TrackingMessageCodec(json), "tracking.v1", Duration.ofSeconds(10));
    }

    @Override
    CampaignId open(long total, long daily) {
        CampaignId id = CampaignId.newId();
        PgFixtures.insertActiveCampaign(jdbc, id, 100);
        ledger.open(id, limits(total, daily));
        return id;
    }

    @Override
    void setServable(CampaignId id, boolean servable) {
        PgFixtures.setStatus(jdbc, id, servable ? "ACTIVE" : "PAUSED");
    }
}
