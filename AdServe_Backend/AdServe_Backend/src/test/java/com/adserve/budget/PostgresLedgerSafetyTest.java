package com.adserve.budget;

import com.adserve.budget.domain.AdSnapshot;
import com.adserve.budget.domain.Reservation;
import com.adserve.budget.domain.ReservationRequest;
import com.adserve.budget.domain.ReservationResult;
import com.adserve.budget.domain.SettlementResult;
import com.adserve.budget.infrastructure.PostgresBudgetLedger;
import com.adserve.events.TrackingMessageCodec;
import com.adserve.shared.AdId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.Money;
import com.adserve.shared.ReservationId;
import com.adserve.testsupport.PgFixtures;
import com.adserve.testsupport.TestPostgres;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.time.Duration;
import java.util.Map;

import static com.adserve.testsupport.TestData.NOW;
import static com.adserve.testsupport.TestData.PUBLISHER;
import static com.adserve.testsupport.TestData.limits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Database-level guarantees of the PostgreSQL ledger that the shared contract cannot express (LLD section 12). */
class PostgresLedgerSafetyTest {
    private static HikariDataSource ds;
    private static NamedParameterJdbcTemplate jdbc;
    private PostgresBudgetLedger ledger;

    @BeforeAll
    static void startDatabase() {
        ds = TestPostgres.newDatabase(8);
        jdbc = new NamedParameterJdbcTemplate(ds);
    }

    @AfterAll
    static void closeDatabase() {
        ds.close();
    }

    @BeforeEach
    void freshLedger() {
        TestPostgres.truncateAll(ds);
        jdbc.getJdbcTemplate().execute("DROP TRIGGER IF EXISTS fail_outbox ON outbox");
        ObjectMapper json = new ObjectMapper();
        ledger = new PostgresBudgetLedger(jdbc, new JdbcTransactionManager(ds), json, new TrackingMessageCodec(json),
                "tracking.v1", Duration.ofSeconds(10));
    }

    private CampaignId openCampaign(long total, long daily) {
        CampaignId id = CampaignId.newId();
        PgFixtures.insertActiveCampaign(jdbc, id, 100);
        ledger.open(id, limits(total, daily));
        return id;
    }

    private Reservation reserve(CampaignId id, String requestId, long amount) {
        AdSnapshot ad = new AdSnapshot(AdId.newId(), "headline", "https://c.example.com/a.png", "https://e.example.com");
        ReservationResult r = ledger.reserve(new ReservationRequest(ReservationId.newId(), id, PUBLISHER, requestId,
                Money.inr(amount), ad, NOW, Duration.ofMinutes(10)));
        return assertInstanceOf(ReservationResult.Reserved.class, r).reservation();
    }

    private long outboxRows() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM outbox", Map.of(), Long.class);
        return n == null ? 0 : n;
    }

    // BUD-13: the CHECK constraints are a backstop against writes that bypass the ledger.
    @Test
    void checkConstraintsRejectCorruptDirectWrites() {
        CampaignId id = openCampaign(1000, 500);
        MapSqlParameterSource p = new MapSqlParameterSource("id", id.value());
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE budget_accounts SET total_reserved = total_limit + 1 WHERE campaign_id = :id", p));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE budget_accounts SET daily_spent = -1 WHERE campaign_id = :id", p));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE budget_accounts SET daily_limit = total_limit + 1 WHERE campaign_id = :id", p));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE campaigns SET status = 'DELETED' WHERE id = :id", p));
        assertEquals(0, ledger.snapshot(id, NOW).totalReserved().minor());
    }

    // TRK-04: a duplicate click charges once and writes one outbox event.
    @Test
    void duplicateSettleChargesOnceAndWritesOneOutboxEvent() {
        CampaignId id = openCampaign(1000, 1000);
        Reservation r = reserve(id, "req-1", 100);
        assertInstanceOf(SettlementResult.Settled.class, ledger.settle(r.id(), NOW.plusSeconds(5)));
        assertInstanceOf(SettlementResult.AlreadySettled.class, ledger.settle(r.id(), NOW.plusSeconds(6)));
        assertEquals(100, ledger.snapshot(id, NOW).totalSpent().minor());
        assertEquals(1, outboxRows());
        String eventId = jdbc.queryForObject("SELECT event_id FROM outbox", Map.of(), String.class);
        assertEquals(r.id() + ":CLK", eventId);
    }

    // TRK-07: settlement and the outbox insert commit together or not at all.
    @Test
    void settleRollsBackWhenTheOutboxInsertFails() {
        CampaignId id = openCampaign(1000, 1000);
        Reservation r = reserve(id, "req-1", 100);
        jdbc.getJdbcTemplate().execute("""
                CREATE OR REPLACE FUNCTION fail_outbox_fn() RETURNS trigger AS $$
                BEGIN RAISE EXCEPTION 'injected outbox failure'; END $$ LANGUAGE plpgsql""");
        jdbc.getJdbcTemplate().execute(
                "CREATE TRIGGER fail_outbox BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION fail_outbox_fn()");

        assertThrows(DataAccessException.class, () -> ledger.settle(r.id(), NOW.plusSeconds(5)));

        String status = jdbc.queryForObject("SELECT status FROM reservations WHERE id = :id",
                new MapSqlParameterSource("id", r.id().value()), String.class);
        assertEquals("RESERVED", status);
        assertEquals(0, ledger.snapshot(id, NOW).totalSpent().minor());
        assertEquals(100, ledger.snapshot(id, NOW).totalReserved().minor());
        assertEquals(0, outboxRows());

        // once the fault clears, the same click settles normally
        jdbc.getJdbcTemplate().execute("DROP TRIGGER fail_outbox ON outbox");
        assertInstanceOf(SettlementResult.Settled.class, ledger.settle(r.id(), NOW.plusSeconds(6)));
        assertEquals(1, outboxRows());
    }
}
