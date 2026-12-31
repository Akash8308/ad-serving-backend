# AdServe — Low-Level Design (LLD)

| | |
|---|---|
| Status | Implemented. Read this document together with the code. |
| Parent | [`HLD.md`](HLD.md) |
| Behavioural spec | [`AD_SERVE_OOAD.md`](AD_SERVE_OOAD.md) v2. Section numbers below (§n) refer to that document. |

The domain and application layers (entities, value objects, use cases, ports) were already complete and tested before
this phase. This document specifies the **adapters, wiring and operational code** that make the system run against
PostgreSQL, Redis and Kafka, and it records every decision taken while building them.

---

## 1. Package map

```
com.adserve
├── shared                     value objects + UnitOfWork port (framework-free)
├── campaign
│   ├── domain | application | api
│   └── infrastructure         CampaignEntity, AdEntity, JpaCampaignRepository, SpringCampaignEventPublisher
├── budget
│   ├── domain | application
│   └── infrastructure         PostgresBudgetLedger, LedgerSql, MeteredBudgetLedger
├── serving
│   ├── domain | application | api
│   └── infrastructure         JdbcCandidateQuery, RedisCandidateCache, CandidateCacheEvictor,
│                              CircuitBreaker, SingleFlight, CachedCandidates (JSON DTO)
├── tracking
│   ├── domain | application | api
│   └── infrastructure         HmacTrackingTokenCodec, KafkaTrackingEventPublisher
├── analytics
│   ├── domain | application | api
│   └── infrastructure         JdbcStatsRepository, TrackingEventListener, DeadLetterCounter
├── events                     TrackingMessage (wire v1), TrackingMessageCodec, MalformedTrackingMessage
│   └── outbox                 OutboxRelay, OutboxMaintenance
├── ops                        RedisHealthIndicator, KafkaHealthIndicator, ServeMetrics
├── api                        error mapping; api.security: JWT, dev token, publisher keys
├── memory                     in-memory adapters (profile "memory" and tests)
└── config                     composition root, profiles, properties, scheduling
```

### 1.1 Dependency rules (enforced by `ArchitectureTest`)

| Rule | Consequence for the new code |
|---|---|
| `..domain..` and `shared` use no framework or infrastructure library | `UnitOfWork` is a plain interface in `shared`. Spring's `TransactionTemplate` implementation lives in `config`. |
| `..application..` never uses `..infrastructure..` | Use cases receive ports only. |
| `serving..` never uses Kafka or `analytics..` | The Redis cache and JDBC query use only Redis, JDBC and Jackson. |
| campaign, budget and serving never use `tracking.infrastructure` or `analytics.infrastructure` | The click outbox payload is built with `com.adserve.events.TrackingMessageCodec`, a shared wire-contract package, not with tracking infrastructure. |
| `..api..` never uses `..infrastructure..` or `memory` | `JwtAdvertiserAuthenticator` sits in `api.security` and depends only on Nimbus. |
| `memory` is used only by `memory` and `config` | Unchanged. |

---

## 2. Profiles and composition

| Profile | Ports bound to | Purpose |
|---|---|---|
| `memory` | `InMemoryAdapters`, `UnitOfWork.direct()`, `LoggingCampaignEventPublisher` | Demo or API work with no external services. Data is lost on restart. |
| any profile without `memory` (`dev`, `prod`) | PostgreSQL, Redis and Kafka adapters | Real deployment |
| `dev` | Local hosts and credentials, dev HMAC key, dev-token advertiser auth, `pub-101` key | Developer machine only |

```mermaid
classDiagram
  class ApplicationConfig {
    Clock, policy, token codec, use cases,
    authenticators, MeteredBudgetLedger wrapper
  }
  class MemoryPersistenceConfig { <<@Profile memory>> }
  class PostgresPersistenceConfig { <<@Profile !memory>> JPA repo, ledger, stats, UnitOfWork }
  class RedisCacheConfig { <<@Profile !memory>> JdbcCandidateQuery, RedisCandidateCache, evictor }
  class KafkaEventsConfig { <<@Profile !memory>> topics, publisher, relay, listener, error handler }
  class SchedulingConfig { SchedulingConfigurer: expiry, outbox relay, purge, gauges }
  ApplicationConfig ..> MemoryPersistenceConfig : ports
  ApplicationConfig ..> PostgresPersistenceConfig : ports
```

The port beans have the same names in both profiles: `campaignRepository`, `rawBudgetLedger`, `statsRepository`,
`candidateSource`, `trackingEventPublisher`, `campaignEventPublisher`, `unitOfWork` and `applyTrackingEventUseCase`.
`ApplicationConfig` wraps `rawBudgetLedger` in `MeteredBudgetLedger` and exposes the result as the primary
`BudgetLedger`.

### 2.1 Transaction boundary: `UnitOfWork`

```java
package com.adserve.shared;
public interface UnitOfWork {
    <T> T inTransaction(Supplier<T> work);
    static UnitOfWork direct() {            // an anonymous class: a generic method cannot be a lambda target
        return new UnitOfWork() {
            @Override public <T> T inTransaction(Supplier<T> work) { return work.get(); }
        };
    }
}
```

- `CreateCampaignUseCase` and `ManageCampaignUseCase` each gain a constructor that takes a `UnitOfWork`. The old
  constructors delegate with `UnitOfWork.direct()`, so the existing tests compile unchanged.
- Each command runs fully inside `inTransaction`. For `update` that covers the campaign save, `adjustLimits` and the
  events, so a version conflict also rolls back the limit change.
- `SpringUnitOfWork` (in `config`) is a `TransactionTemplate` that uses `PROPAGATION_REQUIRED` and the JPA
  transaction manager. `JdbcTemplate` takes part in the same transaction because `JpaTransactionManager` exposes the
  JDBC connection.

---

## 3. Database schema (`db/migration/V1__init.sql`, `V2__retention_indexes.sql`)

V1 is the §12 DDL verbatim: seven tables (`campaigns`, `ads`, `budget_accounts`, `reservations`, `outbox`,
`processed_events`, `campaign_daily_stats`), every `CHECK` constraint, the partial indexes `ix_reservations_due` and
`ix_outbox_pending`, and the unique `(publisher_id, request_id)` key on `reservations`. Other points to note:

- `reservations` deliberately has **no** foreign keys, so reserve inserts take no extra locks.
- `campaign_daily_stats` has no FK, so the consumer never blocks on, or fails because of, campaign rows.
- `campaigns.version` is the JPA `@Version` column, and `budget_accounts.campaign_id` is a FK to `campaigns`.
- Money is `bigint` minor units. Every timestamp is `timestamptz`, and the JDBC session uses UTC
  (`hibernate.jdbc.time_zone=UTC`, and `OffsetDateTime` at UTC in the JDBC adapters).
- V2 adds `ix_outbox_published` (partial, on `published_at`) and `ix_processed_events_at`, so the hourly retention
  purge (§7.3) deletes by index range instead of scanning either table.

---

## 4. Campaign persistence (`campaign.infrastructure`)

### 4.1 Mapping

| Domain | `CampaignEntity` column | JPA mapping |
|---|---|---|
| `CampaignId` | `id uuid` | `@Id UUID` |
| `AdvertiserId` | `advertiser_id uuid` | `UUID` |
| `version` | `version bigint` | `@Version Long`, `null` for a new campaign (Hibernate then inserts 0) |
| `status` | `status text` | `String` (`CampaignStatus.name()`) |
| `Money bid` | `bid_minor bigint`, `currency char(3)` | `long`; `@JdbcTypeCode(SqlTypes.CHAR) @Column(length = 3)` |
| `CampaignSchedule` | `start_at`, `end_at timestamptz` | `Instant` |
| `TargetingRules` | `keywords`, `categories`, `regions`, `audience_segments text[]` | `@JdbcTypeCode(SqlTypes.ARRAY) String[]`, sorted for stable diffs |
| `List<Ad>` | `ads` table | `@OneToMany(cascade = ALL, orphanRemoval = true) @JoinColumn(name = "campaign_id", nullable = false) @OrderBy("id")` (unidirectional, so there are no proxies and no back reference; ads load in id order, not insertion order) |
| — | `created_at`, `updated_at` | set by the repository from the application `Clock` |

### 4.2 `JpaCampaignRepository.save(Campaign c)`

```
entity = em.find(CampaignEntity, c.id)
if entity == null:
    reject ad ids already owned by another campaign (SELECT campaign_id FROM ads WHERE id IN (...))  → ValidationException
    em.persist(new entity from c, version = null, createdAt = updatedAt = now)
else:
    if entity.version != c.version → ConcurrentModification
    reject ad ids owned by another campaign → ValidationException
    copy fields; sync ads by id (update in place, add new, remove missing)
    entity.updatedAt = max(now, previous + 1µs)      // always dirty → version always increments
em.flush()                                          // FK target exists for ledger.open; surfaces lock conflicts
catch OptimisticLockException | StaleObjectStateException | ObjectOptimisticLockingFailureException
    → ConcurrentModification
return c.withVersion(entity.version)
```

`findById` runs `em.find(...)` and maps the entity back with `Campaign.restore(...)`, which re-runs the domain
validation.

### 4.3 Campaign events → cache eviction

- `SpringCampaignEventPublisher` implements `CampaignEventPublisher` by calling
  `ApplicationEventPublisher.publishEvent(event)`.
- `CandidateCacheEvictor` in `serving.infrastructure` handles those events with
  `@TransactionalEventListener(phase = AFTER_COMMIT, fallbackExecution = true)` and calls
  `RedisCandidateCache.evictAll()`.
- Eviction failures are logged and swallowed. The TTL still bounds staleness (§8.2).

---

## 5. Budget ledger (`budget.infrastructure.PostgresBudgetLedger`)

It uses `NamedParameterJdbcTemplate` with two `TransactionTemplate`s:

- **`servingTx`**: `REQUIRES_NEW`, used by reserve, settle and expireDue. Each call starts with
  `SET LOCAL statement_timeout = <db-timeout ms>`.
- **`joinTx`**: `REQUIRED`, used by open, adjustLimits and snapshot, which run inside the campaign transaction.

`:now` and `:today` always come from the arguments, which in turn come from the application `Clock`, never from
`now()`. That keeps tests deterministic and keeps every replica on the same notion of the day.

**Error mapping:** `TransientDataAccessException`, `RecoverableDataAccessException`,
`DataAccessResourceFailureException`, `CannotCreateTransactionException` and `QueryTimeoutException` all become
`LedgerUnavailable`. Constraint violations are bugs and propagate as they are.

### 5.1 reserve (§7.2): one transaction, two statements

```sql
-- (1) gate + funds + lazy day rollover; 0 rows = Rejected
UPDATE budget_accounts b
   SET total_reserved = b.total_reserved + :amt,
       daily_spent    = CASE WHEN b.daily_day = :today THEN b.daily_spent    ELSE 0 END,
       daily_reserved = CASE WHEN b.daily_day = :today THEN b.daily_reserved ELSE 0 END + :amt,
       daily_day      = :today
  FROM campaigns c
 WHERE b.campaign_id = :cid AND c.id = b.campaign_id
   AND c.status = 'ACTIVE' AND c.start_at <= :now AND c.end_at > :now
   AND b.total_spent + b.total_reserved + :amt <= b.total_limit
   AND (CASE WHEN b.daily_day = :today THEN b.daily_spent + b.daily_reserved ELSE 0 END) + :amt <= b.daily_limit;

-- (2) record the serve; 0 rows = duplicate (publisher_id, request_id)
INSERT INTO reservations (id, campaign_id, ad_id, publisher_id, request_id, amount, day, status,
                          created_at, expires_at, ad_snapshot)
VALUES (:id, :cid, :adId, :pub, :req, :amt, :today, 'RESERVED', :now, :expiresAt, CAST(:snapshot AS jsonb))
ON CONFLICT (publisher_id, request_id) DO NOTHING;
```

The steps run in the same order as in the in-memory ledger: gate, then funds, then duplicate check, then write.
If (2) inserts nothing, the transaction is marked rollback-only, which undoes (1). After that,
`SELECT ... WHERE publisher_id = :pub AND request_id = :req` returns `Duplicate(existing)`.

Concurrency: the `UPDATE` takes the row lock on the budget account. Under READ COMMITTED, PostgreSQL re-evaluates the
`WHERE` clause against the latest committed row once it gets the lock. So two serves can never both pass a
`remaining >= bid` check against the same money (BUD-11).

`ad_snapshot` is stored as JSON (`{"adId","headline","creativeUrl","destinationUrl"}`) and written with the shared
Jackson `ObjectMapper`.

### 5.2 settle (§7.3)

```sql
UPDATE reservations SET status = 'SETTLED', settled_at = :now
 WHERE id = :rid AND status = 'RESERVED' AND expires_at > :now
RETURNING campaign_id, ad_id, publisher_id, request_id, amount, day, created_at, expires_at, ad_snapshot;
```

| Rows | Action |
|---|---|
| 1 | `UPDATE budget_accounts SET total_reserved -= :amt, total_spent += :amt, daily_reserved = CASE WHEN daily_day = :rday THEN daily_reserved - :amt ELSE daily_reserved END, daily_spent = CASE WHEN daily_day = :rday THEN daily_spent + :amt ELSE daily_spent END WHERE campaign_id = :cid`, then `INSERT INTO outbox (event_id, topic, event_key, payload) VALUES (:rid || ':CLK', 'tracking.v1', :rid, :payload::jsonb) ON CONFLICT (event_id) DO NOTHING`. Returns `Settled`. |
| 0 | `SELECT status, expires_at ...`: `SETTLED` gives `AlreadySettled`; `EXPIRED` or past expiry gives `NotBillable(WINDOW_EXPIRED)`; no row gives `NotBillable(UNKNOWN)`. |

The guard `status = 'RESERVED'` makes a click and the sweeper mutually exclusive, and makes a second click a no-op
(BUD-06, TRK-04). The outbox insert happens in the same transaction, so the charge and the event commit or roll
back together (TRK-07).

### 5.3 expireDue (§7.4), rewritten to return the count of released reservations

The design's version returned the number of budget rows updated, which breaks the use case's `released == batch`
loop. This version returns the number of reservations released. It locks budget rows in `campaign_id` order, so
concurrent sweepers cannot deadlock against each other:

```sql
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
SELECT count(*) FROM expired;
```

A deadlock against a concurrent click (which locks the reservation first, then the budget row) is caught as
`CannotAcquireLockException` or `DeadlockLoserDataAccessException`. The sweep then logs at debug, returns 0, and the
next run retries. BUD-12 runs 200 settles against 8 concurrent sweeps.

### 5.4 adjustLimits (§7.5), open, snapshot

```sql
UPDATE budget_accounts
   SET total_limit = :total, daily_limit = :daily,
       daily_spent    = CASE WHEN daily_day = :today THEN daily_spent    ELSE 0 END,
       daily_reserved = CASE WHEN daily_day = :today THEN daily_reserved ELSE 0 END,
       daily_day = :today
 WHERE campaign_id = :cid
   AND total_spent + total_reserved <= :total
   AND (CASE WHEN daily_day = :today THEN daily_spent + daily_reserved ELSE 0 END) <= :daily;
```

- **adjustLimits** returns `CHANGED` when one row is updated. When none are, it checks whether the account exists:
  if it does, the result is `BELOW_COMMITTED`; if not, it throws `BudgetAccountNotFound`.
- **open** inserts the limits with zero counters and `daily_day NULL`. A duplicate key throws
  `IllegalStateException`, which matches the in-memory ledger.
- **snapshot** selects the row and zeroes the daily counters when `daily_day <> :today`, as `BudgetAccount.view` does.
  It throws `BudgetAccountNotFound` when the row is absent.

### 5.5 `MeteredBudgetLedger`

A decorator around either ledger implementation. It counts:

- `adserve.ledger.reservations{result=reserved|rejected|duplicate|unavailable}`
- `adserve.ledger.settlements{result=settled|already_settled|window_expired|unknown}`
- `adserve.ledger.expired` (released reservations)

---

## 6. Serving read path (`serving.infrastructure`)

### 6.1 `JdbcCandidateQuery`

```sql
SELECT c.id, c.bid_minor, c.currency, c.start_at, c.end_at,
       c.keywords, c.categories, c.regions, c.audience_segments,
       a.id AS ad_id, a.format, a.headline, a.creative_url, a.destination_url
  FROM campaigns c JOIN ads a ON a.campaign_id = c.id
 WHERE c.status = 'ACTIVE' AND c.end_at > :now AND a.format = :format
   AND (cardinality(c.regions) = 0 OR :region = ANY(c.regions) OR :country = ANY(c.regions))
 ORDER BY c.id, a.id;
```

- `:country` is the first two characters of the region.
- The query runs inside a read-only transaction with `SET LOCAL statement_timeout`.
- Rows are grouped into `ServableCampaign` records.
- Not-yet-started campaigns are included on purpose, so the cached list stays valid as start times pass. The policy
  filters them out with `schedule.isActiveAt`.

### 6.2 `RedisCandidateCache implements CandidateSource`

| Item | Value |
|---|---|
| Key | `adserve:cand:v1:{FORMAT}:{REGION}` (`REGION = "_"` when null) |
| Key registry | Redis set `adserve:cand:keys`, used by `evictAll` |
| Value | JSON `CachedCandidates {schemaVersion: 1, campaigns: [{id, bidMinor, currency, startAt, endAt, keywords[], categories[], regions[], audienceSegments[], ads: [{id, format, headline, creativeUrl, destinationUrl}]}]}`. An empty list is cached too (negative caching). |
| TTL | `adserve.serving.candidate-cache-ttl` (30 s), applied with `SET ... PX` |
| Redis timeout | 30 ms (Lettuce command timeout) |

```
candidates(format, region):
  key = keyFor(format, region)
  if breaker.allowRequest():
      try  json = GET key; breaker.success()
           if json != null and decode(json).schemaVersion == 1: return hit   // CCH-03: other version = miss
      catch RedisException|DataAccessException|SerializationException: breaker.failure(); redisDown = true
  return singleFlight.run(key, () -> loadAndFill(key, format, region, redisDown))

loadAndFill:
  if !redisDown and breaker.allowRequest(): re-check GET key      // a concurrent leader may have just filled it
  if !dbPermits.tryAcquire(dbTimeout): throw CandidateSourceUnavailable   // max 10 concurrent DB loads (§8.3)
  try   list = jdbcQuery.load(format, region, clock.instant())
  catch DataAccessException: throw CandidateSourceUnavailable          // SRV-09
  finally dbPermits.release()
  if epoch unchanged and breaker.allowRequest(): try SET key json PX ttl; SADD keys key; catch → breaker.failure()
  return list
```

- **Eviction-epoch guard**: `loadAndFill` reads an `AtomicLong` eviction counter before the DB load and writes the
  result only if no `evictAll()` ran meanwhile. Without it, a load that started before a campaign update commits
  could write the pre-update list back after the eviction, and serving would stay stale for the full TTL (CCH-01).
  The guard is per instance. An eviction on another replica during the load can still be overwritten, which the
  30 s TTL bounds.

- **`SingleFlight<K, V>`**: a `ConcurrentHashMap<K, CompletableFuture<V>>`. The first caller computes the value;
  concurrent callers for the same key wait on the same future (CCH-02: 100 concurrent misses give 1 DB load). The
  entry is removed when the future completes, and exceptions propagate to every waiter.
- **`CircuitBreaker`** (Clock-based, lock-free):
  - CLOSED: after `failure-threshold` (5) consecutive failures it moves to OPEN.
  - OPEN: rejects calls for `open-duration` (5 s), then moves to HALF_OPEN.
  - HALF_OPEN: lets one trial call through. Success returns it to CLOSED; failure returns it to OPEN.
  - The state is exported as gauge `adserve.cache.breaker.open` (0 or 1).
- **`evictAll()`**: `SMEMBERS adserve:cand:keys`, then `UNLINK` those keys and `SREM` them. Errors are logged.
- **Metrics**:
  - `adserve.cache.requests{result=hit|miss|error}`
  - `adserve.cache.db.loads`

---

## 7. Tracking events

### 7.1 Wire contract (`com.adserve.events`)

```json
{ "schemaVersion": 1, "eventId": "8b0f...:CLK", "type": "CLICK",
  "campaignId": "c0ffee...", "reservationId": "8b0f...", "occurredAt": "2026-11-02T10:00:00Z" }
```

- **`TrackingMessage`**: a record with a `toEvent()` method that maps it to `TrackingEvent`.
- **`TrackingMessageCodec`**: `encode(TrackingMessage) → String` and `decode(String) → TrackingMessage`.
  Decoding throws `MalformedTrackingMessage` for unparseable JSON, a missing field, or an unknown
  `schemaVersion`/type.
- **Topics**:
  - `tracking.v1`: 6 partitions; replication factor `adserve.events.replication-factor`, default 1 for local use.
  - `tracking.v1.dlt`: same settings.
  - Both are created as `NewTopic` beans through `KafkaAdmin`.
- **Record key**: `reservationId`, so the impression and the click of one serve go to the same partition.

### 7.2 Impressions: `KafkaTrackingEventPublisher`

`kafkaTemplate.send(topic, reservationId, json).get(impression-publish-timeout)` with these producer settings:

- `acks=all`
- `enable.idempotence=true`
- `max.block.ms=300`
- `delivery.timeout.ms=1000`
- `request.timeout.ms=500`
- `linger.ms=0`

Any `ExecutionException`, `TimeoutException`, `KafkaException`, or interrupt becomes `EventBusUnavailable`, which the
API returns as 503 (TRK-06). Nothing is persisted, so a failure has no side effects.

### 7.3 Clicks: `OutboxRelay` (`events.outbox`)

The relay runs every `outbox-poll-interval` (200 ms) on every replica:

```
tx (REQUIRED, statement_timeout 5 s):
  rows = SELECT id, event_key, payload::text FROM outbox
          WHERE published_at IS NULL ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED
  futures = rows.map(r -> kafka.send(r.topic, r.event_key, r.payload))
  sent = ids whose future completes within the send timeout
  UPDATE outbox SET published_at = now() WHERE id = ANY(:sent)
```

- A crash after the send but before the commit means the rows are re-sent. The consumer absorbs the duplicate
  (TRK-08).
- `SKIP LOCKED` lets several replicas share the backlog without double-sending under normal operation.
- Ordering is not required, because the counters are commutative.
- **`OutboxMaintenance`** runs every `purge-interval` (1 h). It deletes `outbox` rows with
  `published_at < now - outbox-retention` and `processed_events` rows with
  `processed_at < now - processed-events-retention`, in chunks of 10,000.
- **Gauges** (refreshed every 5 s):
  - `adserve.outbox.pending`: count of unpublished rows
  - `adserve.outbox.lag.seconds`: age of the oldest unpublished row

### 7.4 Consumer (`analytics.infrastructure`)

- **`TrackingEventListener`**: `@KafkaListener(topics = "${adserve.events.topic}", groupId = "adserve-analytics")`.
  It decodes the message and calls `ApplyTrackingEventUseCase.apply`. It counts
  `adserve.events.consumed{type, result=applied|duplicate}`.
- **`JdbcStatsRepository.applyOnce`**: one transaction.

  ```sql
  INSERT INTO processed_events (event_id, processed_at) VALUES (:eventId, :now) ON CONFLICT DO NOTHING;
  -- only when that inserted 1 row:
  INSERT INTO campaign_daily_stats (campaign_id, day, impressions, clicks) VALUES (:cid, :day, :i, :c)
  ON CONFLICT (campaign_id, day) DO UPDATE
     SET impressions = campaign_daily_stats.impressions + EXCLUDED.impressions,
         clicks      = campaign_daily_stats.clicks      + EXCLUDED.clicks;
  ```

  `daily(cid, from, to)` is a plain range `SELECT ... ORDER BY day`.
- **Error handling**: a `DefaultErrorHandler` with `ExponentialBackOffWithMaxRetries(consumer-max-retries = 3)`,
  starting at 200 ms with a multiplier of 2.
  - `MalformedTrackingMessage` is not retryable, so it goes straight to the DLT.
  - When retries run out, a `DeadLetterPublishingRecoverer` sends the record to `tracking.v1.dlt` (partition -1, so
    the broker chooses it) and increments `adserve.events.dead.letter`.
  - The partition then moves on to the next record (ANL-05).
- **Offsets**: `ack-mode=record`, so the offset is committed after the listener returns, which is after the DB
  commit.

---

## 8. Security

| Caller | Mechanism | Class |
|---|---|---|
| Advertiser (`advertiser-auth=jwt`) | `Authorization: Bearer <JWT>`. Signature checked with HS256 (`jwt.hmac-secret`, base64, at least 32 bytes) or RS256/ES256 through `jwt.jwk-set-uri`. Required claims: `exp` (with `jwt.clock-skew`, default 30 s), `iss == jwt.issuer`, `aud` containing `jwt.audience`, and the claim named by `jwt.advertiser-claim` (default `advertiserId`) holding a UUID. Any failure throws `UnauthenticatedException`, which returns 401. | `JwtAdvertiserAuthenticator` (Nimbus `DefaultJWTProcessor`) |
| Advertiser (`advertiser-auth=dev-token`) | The bearer value is the advertiser UUID. Dev profile only, and a startup warning is logged. | `DevTokenAdvertiserAuthenticator` |
| Advertiser (unset) | Every request gets 401. | `RejectAllAdvertiserAuthenticator` |
| Publisher | `X-Publisher-Key`, compared in constant time against `adserve.security.publishers.*`. A key that belongs to a different publisher than the body's `publisherId` gets 403. | `ConfiguredPublisherAuthenticator` |
| Browser beacon | HMAC-SHA256 tracking token `kid.payload.sig`. Several keys are accepted during rotation. | `HmacTrackingTokenCodec` |

Secrets come from the environment (`ADSERVE_TOKEN_KEY_K1`, `ADSERVE_JWT_HMAC_SECRET`, `DB_PASSWORD`). The `dev`
profile carries **dev-only** fixture values that are labelled as such.

---

## 9. Operations

### 9.1 Scheduling (`SchedulingConfig implements SchedulingConfigurer`)

Spring 6.1 `@Scheduled(fixedDelayString = "30s")` rejects the `30s` format. That was a pre-existing defect: the Spring
context could not start in any profile. All jobs are now registered in code with `Duration` values bound from typed
properties:

| Job | Interval property | Profile |
|---|---|---|
| `ReservationExpirySweeper.sweep` | `adserve.budget.expiry-sweep-interval` (30 s) | all |
| `OutboxRelay.relayOnce` | `adserve.events.outbox-poll-interval` (200 ms) | !memory |
| `OutboxMaintenance.purge` | `adserve.events.purge-interval` (1 h) | !memory |
| `OutboxMaintenance.refreshGauges` | `adserve.events.lag-refresh-interval` (5 s) | !memory |

The scheduler pool size is 4 (`spring.task.scheduling.pool.size`), so a slow purge never delays the relay. Each job
catches and logs its own exceptions.

### 9.2 Health

- `management.health.redis.enabled=false`. Spring's built-in Redis indicator reports DOWN, which would make the whole
  app DOWN.
- **`ops.RedisHealthIndicator`**: sends `PING` through a connection with a 100 ms budget. It reports `UP`, or
  `DEGRADED` with error detail.
- **`ops.KafkaHealthIndicator`**: calls `AdminClient.describeCluster().nodes().get(500 ms)` and caches the result for
  5 s. It reports `UP` or `DEGRADED`.
- **`db`**: the built-in indicator, which reports `DOWN` on failure.
- **Aggregation**: `management.endpoint.health.status.order=DOWN,OUT_OF_SERVICE,DEGRADED,UP,UNKNOWN`.
- **HTTP mapping**: `http-mapping.DEGRADED=200`, `http-mapping.DOWN=503`, `http-mapping.OUT_OF_SERVICE=503`. Any
  custom mapping replaces Spring Boot's default map, so without the last two a `DOWN` app would answer 200 and a load
  balancer would keep routing to it. `FullStackIntegrationTest` asserts all three codes.
- **Readiness group**: `readinessState`, `db`. The `memory` profile has no datasource, so
  `application-memory.properties` narrows the group to `readinessState`. Otherwise the group would name a missing
  contributor and the app would fail to start.
- **Liveness group**: `livenessState` only. A dependency outage must never get the pod restarted.

### 9.3 Metrics (Micrometer, exposed at `/actuator/prometheus`)

| Metric | Type | Tags | Source |
|---|---|---|---|
| `adserve.serve.latency` | timer: percentile histogram plus SLO buckets at 50 ms and 100 ms | `outcome` | `AdServeController` via `ServeMetrics` |
| `adserve.serve.requests` | counter | `outcome=filled\|no_fill`, `reason` | `ServeMetrics` (fill rate = filled / total) |
| `adserve.ledger.reservations` | counter | `result` | `MeteredBudgetLedger` (reservation rejects) |
| `adserve.ledger.settlements` | counter | `result` | `MeteredBudgetLedger` |
| `adserve.ledger.expired` | counter | — | `MeteredBudgetLedger` |
| `adserve.cache.requests` | counter | `result=hit\|miss\|error` | `RedisCandidateCache` |
| `adserve.cache.db.loads` | counter | — | `RedisCandidateCache` |
| `adserve.cache.breaker.open` | gauge | — | `CircuitBreaker` |
| `adserve.outbox.pending` | gauge | — | `OutboxMaintenance` |
| `adserve.outbox.lag.seconds` | gauge | — | `OutboxMaintenance` |
| `adserve.outbox.published` | counter | — | `OutboxRelay` (rows acknowledged and marked) |
| `adserve.outbox.publish.failures` | counter | — | `OutboxRelay` (rows claimed but not acknowledged; they retry next poll) |
| `adserve.events.consumed` | counter | `type`, `result` | `TrackingEventListener` |
| `adserve.events.dead.letter` | counter | — | DLT recoverer |

Standard JVM, HTTP server (`http.server.requests`), Hikari, Kafka client and Lettuce metrics come from Spring Boot.

---

## 10. Configuration reference (`adserve.*`)

Typed `@ConfigurationProperties` records with `@DefaultValue`. Duration values accept `ms`, `s`, `m`, `h` and `d`.

| Property | Default | Record |
|---|---|---|
| `adserve.budget.reservation-ttl` | `10m` | `BudgetProperties` |
| `adserve.budget.expiry-sweep-interval` | `30s` | `BudgetProperties` |
| `adserve.budget.expiry-sweep-batch-size` | `1000` | `BudgetProperties` |
| `adserve.serving.max-reservation-attempts` | `3` | `ServingProperties` |
| `adserve.serving.candidate-cache-ttl` | `30s` | `ServingProperties` |
| `adserve.serving.redis-timeout` | `30ms` | `ServingProperties` |
| `adserve.serving.db-timeout` | `200ms` | `ServingProperties` |
| `adserve.serving.db-fallback-max-concurrency` | `10` | `ServingProperties` |
| `adserve.serving.breaker-failure-threshold` | `5` | `ServingProperties` |
| `adserve.serving.breaker-open-duration` | `5s` | `ServingProperties` |
| `adserve.events.topic` | `tracking.v1` | `EventsProperties` |
| `adserve.events.dead-letter-topic` | `tracking.v1.dlt` | `EventsProperties` |
| `adserve.events.partitions` | `6` | `EventsProperties` |
| `adserve.events.replication-factor` | `1` | `EventsProperties` |
| `adserve.events.impression-publish-timeout` | `300ms` | `EventsProperties` |
| `adserve.events.outbox-poll-interval` | `200ms` | `EventsProperties` |
| `adserve.events.outbox-batch-size` | `100` | `EventsProperties` |
| `adserve.events.outbox-send-timeout` | `2s` | `EventsProperties` (one shared deadline for a whole batch's acknowledgements) |
| `adserve.events.outbox-retention` | `1d` | `EventsProperties` |
| `adserve.events.processed-events-retention` | `7d` | `EventsProperties` |
| `adserve.events.purge-interval` | `1h` | `EventsProperties` |
| `adserve.events.lag-refresh-interval` | `5s` | `EventsProperties` |
| `adserve.events.consumer-max-retries` | `3` | `EventsProperties` |
| `adserve.events.consumer-initial-backoff` | `200ms` | `EventsProperties` (doubles per retry) |
| `adserve.scheduling.enabled` | `true` | `SchedulingConfig` condition; `false` turns every background job off (tests, serving-only instances) |
| `adserve.tracking.signing-key-id`, `adserve.tracking.keys.*` | — | `TrackingProperties` |
| `adserve.security.advertiser-auth` | unset, so every advertiser request is rejected | `SecurityProperties` |
| `adserve.security.publishers.*` | — | `SecurityProperties` |
| `adserve.security.jwt.issuer`, `.audience`, `.hmac-secret`, `.jwk-set-uri`, `.advertiser-claim` (`advertiserId`), `.clock-skew` (`30s`) | — | `SecurityProperties.Jwt` |

---

## 11. Click and sweep sequences in detail

```mermaid
sequenceDiagram
  autonumber
  participant C as RecordClickUseCase
  participant L as PostgresBudgetLedger
  participant DB as PostgreSQL
  C->>L: settle(rid, now)
  L->>DB: BEGIN; SET LOCAL statement_timeout
  L->>DB: UPDATE reservations ... status='RESERVED' AND expires_at > now RETURNING
  alt 1 row
    L->>DB: UPDATE budget_accounts reserved -> spent
    L->>DB: INSERT outbox (rid:CLK) ON CONFLICT DO NOTHING
    L->>DB: COMMIT
    L-->>C: Settled
  else 0 rows
    L->>DB: SELECT status, expires_at
    L->>DB: COMMIT
    L-->>C: AlreadySettled / NotBillable
  end
```

```mermaid
sequenceDiagram
  autonumber
  participant S as Sweeper (each replica)
  participant DB as PostgreSQL
  S->>DB: CTE: pick due (SKIP LOCKED) -> EXPIRED -> lock budgets by id -> release
  DB-->>S: count released
  Note over S,DB: loop while count == batch size
  Note over S,DB: a click that wins the reservation row lock first makes the sweep skip it
```

---

## 12. Test plan

Catalog IDs come from §14.3. Every class lives in `src/test/java/com/adserve`.

| Area | IDs | Class | Infrastructure |
|---|---|---|---|
| Domain and use cases (existing) | CMP-01..10, ELG, RNK, SRV-01..12, BUD-01..10, TRK-01..05, TRK-09, ANL-01..02 | `CampaignTest`, `CampaignUseCasesTest`, `BudgetAccountTest`, `ServeAdUseCaseTest`, `BidTimesRelevancePolicyTest`, `ServableCampaignTest`, `HmacTrackingTokenCodecTest`, `EndToEndFlowTest` | none |
| Ledger contract on PostgreSQL | BUD-01..12 | `PostgresBudgetLedgerContractTest extends BudgetLedgerContract` | PostgreSQL |
| Ledger SQL backstops and atomicity | BUD-13, TRK-07 | `PostgresLedgerSafetyTest` (direct corrupt `UPDATE` rejected by `CHECK`; outbox insert fails, so the settle rolls back) | PostgreSQL |
| JPA campaign repository | CMP-10, schema validation, foreign ad id | `JpaCampaignRepositoryTest` | PostgreSQL |
| Stats repository | ANL-03, ANL-04, ANL-06 | `JdbcStatsRepositoryTest` | PostgreSQL |
| Candidate cache | CCH-02, CCH-03, SRV-08, SRV-09, eviction | `RedisCandidateCacheTest` | Redis + PostgreSQL |
| Circuit breaker, single-flight | — | `CircuitBreakerTest`, `SingleFlightTest` | none |
| JWT | OPS-05 | `JwtAdvertiserAuthenticatorTest` | none |
| Wire codec | ANL-05 (malformed) | `TrackingMessageCodecTest` | none |
| Kafka publisher | TRK-06 (broker error, timeout, metadata failure) | `KafkaTrackingEventPublisherTest` | mock producer |
| Outbox relay and maintenance | TRK-08, partial acknowledgement, purge, lag gauges | `OutboxRelayTest` | PostgreSQL + mock producer |
| Health indicators | OPS-03 (DEGRADED, cache window) | `HealthIndicatorsTest` | Redis; an unreachable port for Kafka |
| Full stack (`dev` profile) | CCH-01, SRV-11, TRK-04, TRK-06, TRK-08, ANL-05, OPS-03, OPS-04, end-to-end | `FullStackIntegrationTest` | PostgreSQL + Redis + Kafka |
| Memory profile API | OPS-05, error catalog | `ApiIntegrationTest` (existing) | none |
| Architecture | OPS-01, OPS-02, SRV-10 | `ArchitectureTest` (existing) | none |
| Performance | PRF-01, PRF-02 | `perf/serve-load.js` (k6) run against `docker compose` | full stack |

**Test infrastructure** (`testsupport`):

- **`TestPostgres`**: one embedded PostgreSQL 16 per JVM (zonky `embedded-postgres`, no Docker needed). It creates a
  fresh database per test class and migrates it with Flyway.
- **`TestRedis`**: one in-process Redis per JVM: jedis-mock, a pure-Java server that speaks RESP over TCP, so
  Lettuce talks to it as it would to real Redis. A native embedded Redis was tried first and dropped, because its
  binary needs a system OpenSSL. jedis-mock is pinned to 1.1.4, the last release compatible with the jedis 5.0.x
  that Spring Boot manages. `connectionFactory(freePort())` simulates Redis being down.
- **`MockKafka`**: a close-safe `MockProducer` behind a `KafkaTemplate`, for adapter tests. `KafkaTemplate` closes a
  non-transactional producer after every send. Boot's factory hands out a close-safe wrapper, but
  `MockProducerFactory` returns the mock itself.
- **Kafka for the full stack**: an embedded KRaft broker (`spring-kafka-test`, `@EmbeddedKafka(kraft = true)`). No
  topics are declared, so the application's `NewTopic` beans create them, as in production.
- **Dependency pins** (test scope only): `commons-lang3` 3.22.0, which zonky needs and which is newer than Boot's
  managed version. The surefire `argLine` sets `-Dnet.bytebuddy.experimental=true`, so Hibernate and Mockito run on
  JDKs newer than 23.

None of these need Docker, so the suite runs on a laptop and in CI the same way: 209 tests in about 20 s.

---

## 13. Local tooling

- `docker-compose.yml` runs `postgres:16-alpine` (db `adserve`, user `adserve`, dev password), `redis:7-alpine` and
  `apache/kafka:3.7.1` (single-node KRaft), with health checks.
- To run the app against them: `SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run`.
- `perf/serve-load.js` is a k6 script that creates and activates campaigns, then drives `/api/v1/ads/serve` with
  thresholds `p(95) < 100 ms` and an error rate below 1%.
