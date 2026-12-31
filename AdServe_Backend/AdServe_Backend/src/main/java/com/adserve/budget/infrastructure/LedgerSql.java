package com.adserve.budget.infrastructure;

/**
 * Every statement the PostgreSQL ledger runs (LLD section 5). Each is a single atomic statement; the CHECK constraints
 * on budget_accounts are a backstop that turns any arithmetic bug into an error instead of an overspend.
 * {@code :now} and {@code :today} are always bound from the application Clock, never from now().
 */
final class LedgerSql {
    private LedgerSql() { }

    /** Gate (ACTIVE, inside schedule) + funds (total and daily) + lazy UTC day rollover. 0 rows = Rejected. */
    static final String RESERVE_FUNDS = """
            UPDATE budget_accounts b
               SET total_reserved = b.total_reserved + :amt,
                   daily_spent    = CASE WHEN b.daily_day = :today THEN b.daily_spent    ELSE 0 END,
                   daily_reserved = CASE WHEN b.daily_day = :today THEN b.daily_reserved ELSE 0 END + :amt,
                   daily_day      = :today
              FROM campaigns c
             WHERE b.campaign_id = :cid AND c.id = b.campaign_id
               AND c.status = 'ACTIVE' AND c.start_at <= :now AND c.end_at > :now
               AND b.total_spent + b.total_reserved + :amt <= b.total_limit
               AND (CASE WHEN b.daily_day = :today THEN b.daily_spent + b.daily_reserved ELSE 0 END) + :amt
                   <= b.daily_limit
            """;

    /** 0 rows = this (publisher, requestId) was already served: the caller rolls back and returns Duplicate. */
    static final String INSERT_RESERVATION = """
            INSERT INTO reservations (id, campaign_id, ad_id, publisher_id, request_id, amount, day, status,
                                      created_at, expires_at, ad_snapshot)
            VALUES (:id, :cid, :adId, :pub, :req, :amt, :today, 'RESERVED', :now, :expiresAt, CAST(:snapshot AS jsonb))
            ON CONFLICT (publisher_id, request_id) DO NOTHING
            """;

    static final String RESERVATION_COLUMNS = """
            id, campaign_id, ad_id, publisher_id, request_id, amount, day, status, created_at, expires_at,
            settled_at, ad_snapshot::text AS ad_snapshot""";

    static final String FIND_BY_REQUEST =
            "SELECT " + RESERVATION_COLUMNS + " FROM reservations WHERE publisher_id = :pub AND request_id = :req";

    static final String FIND_BY_ID = "SELECT " + RESERVATION_COLUMNS + " FROM reservations WHERE id = :rid";

    /** The status guard makes a click and the sweeper mutually exclusive and a repeated click a no-op. */
    static final String SETTLE_RESERVATION = """
            UPDATE reservations SET status = 'SETTLED', settled_at = :now
             WHERE id = :rid AND status = 'RESERVED' AND expires_at > :now
            RETURNING""" + " " + RESERVATION_COLUMNS;

    /** Moves the amount from reserved to spent; the daily counters move only if they still belong to that day. */
    static final String SETTLE_FUNDS = """
            UPDATE budget_accounts
               SET total_reserved = total_reserved - :amt,
                   total_spent    = total_spent + :amt,
                   daily_reserved = CASE WHEN daily_day = :rday THEN daily_reserved - :amt ELSE daily_reserved END,
                   daily_spent    = CASE WHEN daily_day = :rday THEN daily_spent + :amt    ELSE daily_spent END
             WHERE campaign_id = :cid
            """;

    /** Same transaction as the charge: the click event commits or rolls back with the money (TRK-07). */
    static final String INSERT_OUTBOX = """
            INSERT INTO outbox (event_id, topic, event_key, payload)
            VALUES (:eventId, :topic, :key, CAST(:payload AS jsonb))
            ON CONFLICT (event_id) DO NOTHING
            """;

    /**
     * Releases up to :batch due reservations and returns how many were released. Budget rows are locked in
     * campaign_id order so concurrent sweepers cannot deadlock against each other.
     */
    static final String EXPIRE_DUE = """
            WITH due AS (
              SELECT id FROM reservations
               WHERE status = 'RESERVED' AND expires_at <= :now
               ORDER BY expires_at LIMIT :batch
               FOR UPDATE SKIP LOCKED),
            expired AS (
              UPDATE reservations r SET status = 'EXPIRED'
                FROM due WHERE r.id = due.id AND r.status = 'RESERVED'
              RETURNING r.campaign_id, r.day, r.amount),
            per_day AS (
              SELECT campaign_id, day, sum(amount) AS amt FROM expired GROUP BY campaign_id, day),
            per_campaign AS (
              SELECT campaign_id, sum(amt) AS total_amt FROM per_day GROUP BY campaign_id),
            locked AS (
              SELECT b.campaign_id, b.daily_day FROM budget_accounts b
                JOIN per_campaign p ON p.campaign_id = b.campaign_id
               ORDER BY b.campaign_id FOR UPDATE OF b),
            released AS (
              UPDATE budget_accounts b
                 SET total_reserved = b.total_reserved - p.total_amt,
                     daily_reserved = b.daily_reserved - COALESCE(
                         (SELECT d.amt FROM per_day d WHERE d.campaign_id = b.campaign_id AND d.day = b.daily_day), 0)
                FROM per_campaign p, locked l
               WHERE b.campaign_id = p.campaign_id AND l.campaign_id = b.campaign_id
              RETURNING b.campaign_id)
            SELECT count(*) FROM expired
            """;

    /** 0 rows = the new limits are below what is already committed (or the account does not exist). */
    static final String ADJUST_LIMITS = """
            UPDATE budget_accounts
               SET total_limit = :total, daily_limit = :daily,
                   daily_spent    = CASE WHEN daily_day = :today THEN daily_spent    ELSE 0 END,
                   daily_reserved = CASE WHEN daily_day = :today THEN daily_reserved ELSE 0 END,
                   daily_day = :today
             WHERE campaign_id = :cid
               AND total_spent + total_reserved <= :total
               AND (CASE WHEN daily_day = :today THEN daily_spent + daily_reserved ELSE 0 END) <= :daily
            """;

    static final String OPEN = """
            INSERT INTO budget_accounts (campaign_id, total_limit, daily_limit) VALUES (:cid, :total, :daily)
            """;

    static final String ACCOUNT_EXISTS = "SELECT count(*) FROM budget_accounts WHERE campaign_id = :cid";

    static final String SNAPSHOT = """
            SELECT total_limit, total_spent, total_reserved, daily_limit, daily_day, daily_spent, daily_reserved
              FROM budget_accounts WHERE campaign_id = :cid
            """;
}
