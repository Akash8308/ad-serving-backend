package com.adserve.budget.infrastructure;

import com.adserve.budget.domain.AdSnapshot;
import com.adserve.budget.domain.BudgetAccountNotFound;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.budget.domain.BudgetLimits;
import com.adserve.budget.domain.BudgetView;
import com.adserve.budget.domain.LedgerUnavailable;
import com.adserve.budget.domain.LimitChangeResult;
import com.adserve.budget.domain.Reservation;
import com.adserve.budget.domain.ReservationRequest;
import com.adserve.budget.domain.ReservationResult;
import com.adserve.budget.domain.ReservationStatus;
import com.adserve.budget.domain.SettlementResult;
import com.adserve.events.TrackingMessage;
import com.adserve.events.TrackingMessageCodec;
import com.adserve.shared.AdId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.Money;
import com.adserve.shared.ReservationId;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The authoritative budget ledger (LLD section 5). Every money movement is one conditional statement, so two
 * replicas can never both spend the same rupee: the row lock taken by the UPDATE serialises them and PostgreSQL
 * re-checks the WHERE clause against the committed row.
 * <p>
 * reserve, settle and expireDue are on the serving path: each runs in its own short transaction (REQUIRES_NEW) with a
 * statement timeout. open, adjustLimits and snapshot join the caller's campaign transaction if there is one.
 */
public final class PostgresBudgetLedger implements BudgetLedger {
    private static final Logger LOG = Logger.getLogger(PostgresBudgetLedger.class.getName());

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate servingTx;
    private final TransactionTemplate joinTx;
    private final ObjectMapper json;
    private final TrackingMessageCodec codec;
    private final String trackingTopic;
    private final long statementTimeoutMillis;

    public PostgresBudgetLedger(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                                ObjectMapper json, TrackingMessageCodec codec, String trackingTopic,
                                Duration statementTimeout) {
        this.jdbc = jdbc;
        this.servingTx = new TransactionTemplate(transactions);
        this.servingTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.joinTx = new TransactionTemplate(transactions);
        this.joinTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.json = json;
        this.codec = codec;
        this.trackingTopic = trackingTopic;
        this.statementTimeoutMillis = Math.max(1, statementTimeout.toMillis());
    }

    @Override
    public void open(CampaignId campaignId, BudgetLimits limits) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("cid", campaignId.value())
                .addValue("total", limits.total().minor())
                .addValue("daily", limits.daily().minor());
        try {
            translate(() -> joinTx.execute(s -> jdbc.update(LedgerSql.OPEN, p)));
        } catch (DuplicateKeyException e) {
            throw new IllegalStateException("budget account already exists: " + campaignId, e);
        }
    }

    @Override
    public ReservationResult reserve(ReservationRequest r) {
        LocalDate today = dayOf(r.now());
        Instant expiresAt = r.now().plus(r.ttl());
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("id", r.id().value())
                .addValue("cid", r.campaignId().value())
                .addValue("adId", r.ad().adId().value())
                .addValue("pub", r.publisherId())
                .addValue("req", r.requestId())
                .addValue("amt", r.amount().minor())
                .addValue("today", today)
                .addValue("now", ts(r.now()))
                .addValue("expiresAt", ts(expiresAt))
                .addValue("snapshot", writeSnapshot(r.ad()));
        return translate(() -> {
            ReservationResult inTx = servingTx.execute(status -> {
                limitStatementTime();
                if (jdbc.update(LedgerSql.RESERVE_FUNDS, p) == 0) {
                    return new ReservationResult.Rejected();
                }
                if (jdbc.update(LedgerSql.INSERT_RESERVATION, p) == 0) {
                    status.setRollbackOnly(); // undo the funds update; the original serve already holds them
                    return null;
                }
                return new ReservationResult.Reserved(new Reservation(r.id(), r.campaignId(), r.publisherId(),
                        r.requestId(), r.amount(), today, ReservationStatus.RESERVED, r.now(), expiresAt, null, r.ad()));
            });
            if (inTx != null) {
                return inTx;
            }
            Reservation existing = servingTx.execute(s -> {
                limitStatementTime();
                return jdbc.query(LedgerSql.FIND_BY_REQUEST, p, this::reservation).stream().findFirst()
                        .orElseThrow(() -> new IllegalStateException("duplicate serve vanished: " + r.requestId()));
            });
            return new ReservationResult.Duplicate(existing);
        });
    }

    @Override
    public SettlementResult settle(ReservationId id, Instant now) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("rid", id.value()).addValue("now", ts(now));
        return translate(() -> servingTx.execute(status -> {
            limitStatementTime();
            List<Reservation> settled = jdbc.query(LedgerSql.SETTLE_RESERVATION, p, this::reservation);
            if (!settled.isEmpty()) {
                Reservation res = settled.get(0);
                jdbc.update(LedgerSql.SETTLE_FUNDS, new MapSqlParameterSource()
                        .addValue("cid", res.campaignId().value())
                        .addValue("amt", res.amount().minor())
                        .addValue("rday", res.day()));
                TrackingMessage click = TrackingMessage.click(res.id(), res.campaignId(), now);
                jdbc.update(LedgerSql.INSERT_OUTBOX, new MapSqlParameterSource()
                        .addValue("eventId", click.eventId())
                        .addValue("topic", trackingTopic)
                        .addValue("key", click.key())
                        .addValue("payload", codec.encode(click)));
                return new SettlementResult.Settled(res);
            }
            Optional<Reservation> existing = jdbc.query(LedgerSql.FIND_BY_ID, p, this::reservation).stream().findFirst();
            if (existing.isEmpty()) {
                return new SettlementResult.NotBillable(SettlementResult.Reason.UNKNOWN);
            }
            if (existing.get().status() == ReservationStatus.SETTLED) {
                return new SettlementResult.AlreadySettled(existing.get());
            }
            return new SettlementResult.NotBillable(SettlementResult.Reason.WINDOW_EXPIRED);
        }));
    }

    @Override
    public int expireDue(Instant now, int batchSize) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("now", ts(now)).addValue("batch", batchSize);
        try {
            return translate(() -> servingTx.execute(s -> {
                limitStatementTime();
                Long released = jdbc.queryForObject(LedgerSql.EXPIRE_DUE, p, Long.class);
                return released == null ? 0 : released.intValue();
            }));
        } catch (LedgerUnavailable e) {
            if (e.getCause() instanceof PessimisticLockingFailureException) {
                // Lost a lock race against a click; nothing was changed. The next sweep picks these rows up.
                LOG.log(Level.FINE, "expiry sweep lost a lock race; retrying on the next run", e.getCause());
                return 0;
            }
            throw e;
        }
    }

    @Override
    public LimitChangeResult adjustLimits(CampaignId campaignId, BudgetLimits limits, Instant now) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("cid", campaignId.value())
                .addValue("total", limits.total().minor())
                .addValue("daily", limits.daily().minor())
                .addValue("today", dayOf(now));
        return translate(() -> joinTx.execute(s -> {
            if (jdbc.update(LedgerSql.ADJUST_LIMITS, p) == 1) {
                return LimitChangeResult.CHANGED;
            }
            Long accounts = jdbc.queryForObject(LedgerSql.ACCOUNT_EXISTS, p, Long.class);
            if (accounts == null || accounts == 0) {
                throw new BudgetAccountNotFound("no budget account for campaign " + campaignId);
            }
            return LimitChangeResult.BELOW_COMMITTED;
        }));
    }

    @Override
    public BudgetView snapshot(CampaignId campaignId, Instant now) {
        LocalDate today = dayOf(now);
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("cid", campaignId.value());
        return translate(() -> joinTx.execute(s -> jdbc.query(LedgerSql.SNAPSHOT, p, (rs, n) -> {
            boolean sameDay = today.equals(rs.getObject("daily_day", LocalDate.class));
            return new BudgetView(
                    Money.inr(rs.getLong("total_limit")),
                    Money.inr(rs.getLong("total_spent")),
                    Money.inr(rs.getLong("total_reserved")),
                    Money.inr(rs.getLong("daily_limit")),
                    Money.inr(sameDay ? rs.getLong("daily_spent") : 0),
                    Money.inr(sameDay ? rs.getLong("daily_reserved") : 0));
        }).stream().findFirst()
                .orElseThrow(() -> new BudgetAccountNotFound("no budget account for campaign " + campaignId))));
    }

    // ---- helpers ----

    /** SET LOCAL lasts until the end of the current transaction only, so it never leaks to pooled connections. */
    private void limitStatementTime() {
        jdbc.getJdbcOperations().execute("SET LOCAL statement_timeout = " + statementTimeoutMillis);
    }

    private <T> T translate(Supplier<T> work) {
        try {
            return work.get();
        } catch (DataAccessException | TransactionException e) {
            if (isUnavailable(e)) {
                throw unavailable(e);
            }
            throw e;
        }
    }

    /**
     * Infrastructure trouble (connection, timeout, lock contention, server shutting down) as opposed to a bug.
     * SQLState classes are checked too because a statement_timeout cancel (57014) is not mapped to
     * QueryTimeoutException by every Spring version.
     */
    static boolean isUnavailable(Throwable e) {
        if (e instanceof TransientDataAccessException || e instanceof RecoverableDataAccessException
                || e instanceof DataAccessResourceFailureException || e instanceof CannotCreateTransactionException
                || e instanceof QueryTimeoutException) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                String state = sql.getSQLState();
                if (state.startsWith("08") || state.startsWith("53") || state.startsWith("57")
                        || state.equals("40001") || state.equals("40P01") || state.equals("55P03")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static LedgerUnavailable unavailable(Throwable cause) {
        LedgerUnavailable e = new LedgerUnavailable("budget ledger unavailable: " + cause.getClass().getSimpleName());
        e.initCause(cause);
        return e;
    }

    private Reservation reservation(ResultSet rs, int rowNum) throws SQLException {
        Instant settledAt = instant(rs, "settled_at");
        return new Reservation(
                new ReservationId(rs.getObject("id", UUID.class)),
                new CampaignId(rs.getObject("campaign_id", UUID.class)),
                rs.getString("publisher_id"),
                rs.getString("request_id"),
                Money.inr(rs.getLong("amount")),
                rs.getObject("day", LocalDate.class),
                ReservationStatus.valueOf(rs.getString("status")),
                instant(rs, "created_at"),
                instant(rs, "expires_at"),
                settledAt,
                readSnapshot(rs.getObject("ad_id", UUID.class), rs.getString("ad_snapshot")));
    }

    private String writeSnapshot(AdSnapshot ad) {
        ObjectNode node = json.createObjectNode();
        node.put("adId", ad.adId().toString());
        node.put("headline", ad.headline());
        node.put("creativeUrl", ad.creativeUrl());
        node.put("destinationUrl", ad.destinationUrl());
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot encode ad snapshot", e);
        }
    }

    private AdSnapshot readSnapshot(UUID adId, String text) throws SQLException {
        try {
            JsonNode node = json.readTree(text);
            return new AdSnapshot(new AdId(adId), node.path("headline").asText(), node.path("creativeUrl").asText(),
                    node.path("destinationUrl").asText());
        } catch (JsonProcessingException e) {
            throw new SQLException("corrupt ad_snapshot for ad " + adId, e);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime ts(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static LocalDate dayOf(Instant instant) {
        return LocalDate.ofInstant(instant, ZoneOffset.UTC);
    }
}
