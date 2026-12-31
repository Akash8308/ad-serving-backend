# AdServe — High-Level Design (HLD)

| | |
|---|---|
| Status | Implemented. This document describes the system as built. |
| Source of truth for behaviour | [`AD_SERVE_OOAD.md`](AD_SERVE_OOAD.md) (v2), which applies the review in [`AD_SERVE_DESIGN_REVIEW.md`](AD_SERVE_DESIGN_REVIEW.md) |
| Companion | [`LLD.md`](LLD.md): classes, SQL, sequences, configuration and the test plan |
| Problem statement | [`AdServe_Project_Problem_Statement.md`](AdServe_Project_Problem_Statement.md) |

---

## 1. Purpose and scope

AdServe is a contextual ad-serving backend. Advertisers create campaigns with a bid, a budget and targeting rules.
Publishers call one endpoint to get the best ad for a page. AdServe picks an eligible campaign, reserves its bid
against the budget, returns the ad with a signed tracking token, and later records impressions and clicks to bill the
campaign and build analytics.

| In scope | Out of scope (OOAD §15) |
|---|---|
| Campaign management and lifecycle (Module A) | Fraud and invalid-click detection, refunds |
| Contextual matching and ranking (Module B) | Pacing, frequency capping |
| Budget control that never overspends (Module C) | Multi-currency, local-day caps |
| Impression and click tracking, analytics (Module D) | Advertiser and publisher self-service onboarding |
| Health, metrics, resilience to dependency failure | Real-time bidding with external exchanges |

**Billing model:** CPC. The charge equals the bid snapshotted when the ad was served (assumption A1). Money is `long`
minor units of INR (A2). The budget day is the UTC calendar day (A3). The attribution window, which is also the
reservation TTL, is 10 minutes (A4).

---

## 2. System context

```mermaid
flowchart LR
  ADV[Advertiser<br/>console or API client] -- "HTTPS + JWT<br/>/api/v1/campaigns" --> AS
  PUB[Publisher site<br/>or ad SDK] -- "HTTPS + X-Publisher-Key<br/>/api/v1/ads/serve" --> AS
  BR[End-user browser] -- "impression and click beacons<br/>signed token" --> AS
  AS[AdServe<br/>modular monolith]
  IDP[Identity provider<br/>issues advertiser JWTs] -. JWKS .-> AS
  OPS[Monitoring<br/>Prometheus, alerting] -- "/actuator/health<br/>/actuator/prometheus" --> AS
  AS --- PG[(PostgreSQL<br/>authority)]
  AS --- RD[(Redis<br/>candidate cache)]
  AS --- KF[[Kafka<br/>tracking.v1]]
```

| Actor | Interaction | Authentication |
|---|---|---|
| Advertiser | Create, update, activate, pause, resume and complete campaigns; read analytics | Bearer JWT (HS256 secret or JWKS); `dev-token` stub only in the `dev` profile |
| Publisher | Request an ad for a page | `X-Publisher-Key`, which must belong to the `publisherId` in the body |
| End-user browser | Report impression and click | The HMAC-signed tracking token returned by the serve call |
| Operator | Health probes, metrics, logs | Network policy (actuator is not on the public ingress) |

---

## 3. Architecture style

**Modular monolith, DDD, Clean Architecture.** One deployable Spring Boot application, split into bounded contexts.
Each context is layered `api → application → domain ← infrastructure`, and ArchUnit tests enforce the dependency rules.
Contexts can later be split into services along the same lines (the event contract is already a wire format).

| Decision | Choice | Why |
|---|---|---|
| Deployment unit | One stateless service, N replicas | Low latency on the serving path (in-process calls), simple operations. Contexts are already isolated in code. |
| Authority for money and attribution | PostgreSQL only (D1) | Redis can lose data; Kafka is asynchronous. |
| Overspend protection | One conditional `UPDATE` per serve that checks funds **and** campaign status/schedule (D2) | Atomic, one round trip, and closes the stale-cache hole. |
| Billing timing | Click settles synchronously in the request (D4) | Billing must never depend on consumer lag or a dead-letter queue. |
| Analytics transport | Kafka, at-least-once, idempotent consumer | Decouples counting from serving; replays are harmless. |
| Event atomicity | Transactional outbox for clicks only (D5) | The click event must be atomic with the charge. An impression has no DB write to be atomic with. |
| Caching | Redis holds candidate *hints* only, TTL 30 s (D7) | A stale entry can only waste one reservation attempt, never cause an ineligible serve. |
| Serving vs Kafka | Serving never touches Kafka (D6) | Business rule 9: an analytics outage cannot fail a serve. |

---

## 4. Logical components

```mermaid
flowchart TB
  subgraph API["api layer (REST, RFC 7807 errors, authentication)"]
    CC[CampaignController]
    SC[AdServeController]
    TC[TrackingController]
    AC[AnalyticsController]
    SEC[Advertiser JWT / publisher key]
  end
  subgraph CAMP[campaign context]
    CUC[Create / Manage campaign use cases]
    CDOM[Campaign aggregate, lifecycle]
    CREPO[(JPA campaign repository)]
  end
  subgraph BUD[budget context]
    LED[BudgetLedger port]
    PGL[(PostgresBudgetLedger)]
    SWEEP[Expiry sweeper]
  end
  subgraph SRV[serving context]
    SUC[ServeAdUseCase]
    POL[BidTimesRelevancePolicy]
    CS[CandidateSource port]
    RC[(Redis candidate cache<br/>+ circuit breaker + single-flight)]
    JQ[(JDBC candidate query)]
  end
  subgraph TRK[tracking context]
    IMP[RecordImpression]
    CLK[RecordClick]
    TOK[HMAC token codec]
    KP[(Kafka impression publisher)]
  end
  subgraph EVT[events: wire contract + outbox]
    OB[(Outbox relay)]
    MSG[TrackingMessage codec]
  end
  subgraph ANL[analytics context]
    APPLY[ApplyTrackingEvent]
    KL[(Kafka listener + DLT)]
    ST[(JDBC stats repository)]
    GA[GetCampaignAnalytics]
  end
  OPS[ops: health indicators, metrics]

  CC --> CUC --> CDOM
  CUC --> CREPO
  CUC --> LED
  SC --> SUC --> CS --> RC --> JQ
  SUC --> POL
  SUC --> LED
  SUC --> TOK
  TC --> IMP --> KP
  TC --> CLK --> LED
  LED -.implemented by.-> PGL
  PGL -- "click: outbox row in settle tx" --> OB
  OB --> MSG
  KP --> MSG
  KL --> APPLY --> ST
  AC --> GA --> ST
  GA --> LED
  CUC -- "after commit: evict" --> RC
```

| Context | Responsibility | Owns tables |
|---|---|---|
| campaign | Configuration, lifecycle state machine, ownership checks | `campaigns`, `ads` |
| budget | Ledger of limits, spent and reserved amounts; reservations (the serve record); expiry | `budget_accounts`, `reservations` |
| serving | Candidate read model, eligibility, ranking, the serve orchestration | none (reads `campaigns` + `ads`) |
| tracking | Token signing and verification, impression publishing, click settlement | none (click writes via the ledger) |
| analytics | Idempotent daily counters, CTR and spend reporting | `processed_events`, `campaign_daily_stats` |
| events | Versioned wire format of tracking messages; outbox relay and retention | `outbox` |
| ops | Health (UP, DEGRADED, DOWN) and Micrometer metrics | none |

---

## 5. Deployment view

```mermaid
flowchart LR
  LB[Load balancer / ingress<br/>TLS termination] --> A1 & A2 & A3
  subgraph K8S[Application tier, stateless]
    A1[adserve #1]
    A2[adserve #2]
    A3[adserve #N]
  end
  A1 & A2 & A3 --> PGP[(PostgreSQL primary)]
  PGP -. streaming replication .-> PGR[(standby)]
  A1 & A2 & A3 --> RDS[(Redis)]
  A1 & A2 & A3 --> KC[[Kafka cluster<br/>tracking.v1 x6 partitions<br/>tracking.v1.dlt]]
  PROM[Prometheus] -. scrape .-> A1 & A2 & A3
```

- **Stateless replicas.** Every scheduled job (expiry sweep, outbox relay, retention purge) is safe to run on every
  replica at once (`FOR UPDATE SKIP LOCKED`), so no leader election is needed.
- **Kafka consumer group** `adserve-analytics`: partitions are shared across replicas; the key is `reservationId`, so a
  serve's impression and click land on the same partition.
- **Probes:** liveness `/actuator/health/liveness`; readiness `/actuator/health/readiness` includes the database only.
  A Redis or Kafka outage leaves the instance *ready* but `DEGRADED` (HTTP 200); a PostgreSQL outage makes it
  `DOWN` (HTTP 503) and not ready.
- **Local development:** `docker compose up -d` starts PostgreSQL 16, Redis 7 and Kafka (KRaft); or run with the
  `memory` profile and no external services at all.

---

## 6. Key flows

### 6.1 Serve an ad (UC-08), the hot path

```mermaid
sequenceDiagram
  autonumber
  participant P as Publisher
  participant API as AdServeController
  participant UC as ServeAdUseCase
  participant C as RedisCandidateCache
  participant DB as PostgreSQL
  participant L as PostgresBudgetLedger
  P->>API: POST /api/v1/ads/serve (X-Publisher-Key)
  API->>UC: AdRequest
  UC->>C: candidates(format, region)
  alt cache hit
    C-->>UC: List<ServableCampaign>
  else miss or Redis down (breaker)
    C->>DB: candidate query (single-flight, <=10 concurrent, 200 ms)
    C-->>UC: candidates (and refill Redis, TTL 30 s)
  end
  UC->>UC: rank: score = bid x relevance, eligibility filters
  loop top K=3 until reserved
    UC->>L: reserve(bid, ad snapshot)
    L->>DB: tx: gate UPDATE (funds + ACTIVE + schedule), INSERT reservation
    L-->>UC: Reserved / Rejected / Duplicate
  end
  UC-->>API: Filled(ad, signed token) or NoFill(reason)
  API-->>P: 200
```

Serving writes only one thing, the reservation. It never publishes to Kafka and never writes to `campaigns`.

### 6.2 Impression (UC-09)

Verify the token signature and expiry, then publish `IMPRESSION` straight to Kafka (`acks=all`, idempotent producer,
300 ms bound). If Kafka is unavailable, the response is `503 EVENT_BUS_UNAVAILABLE` and the client retries. The event
id `{reservationId}:IMP` is deterministic, so retries collapse in the consumer.

### 6.3 Click and billing (UC-10, UC-14)

```mermaid
sequenceDiagram
  autonumber
  participant B as Browser
  participant API as TrackingController
  participant L as PostgresBudgetLedger
  participant DB as PostgreSQL
  participant R as OutboxRelay (every 200 ms)
  participant K as Kafka tracking.v1
  participant CON as Analytics listener
  B->>API: POST /api/v1/events/clicks {token}
  API->>L: settle(reservationId, now)
  L->>DB: tx: RESERVED->SETTLED, reserved->spent, INSERT outbox
  L-->>API: Settled / AlreadySettled / NotBillable
  API-->>B: 200 SETTLED or DUPLICATE, 410, 404
  R->>DB: SELECT pending FOR UPDATE SKIP LOCKED
  R->>K: send(key = reservationId)
  R->>DB: mark published_at
  K->>CON: record
  CON->>DB: tx: processed_events insert, then counters upsert (once)
```

### 6.4 Expiry (UC-13)

Every 30 s each replica releases up to 1,000 expired reservations per batch, looping until a batch comes back short.
A click and the sweeper race on the same `status = 'RESERVED'` guard, so exactly one wins.

### 6.5 Campaign change and cache eviction

Campaign writes run in one transaction (campaign row, ads and budget account together). After commit, an in-process
listener unlinks every candidate key in Redis. Correctness never depends on this: if eviction fails, the 30 s TTL
bounds staleness, and the reservation gate still rejects paused, ended or unfunded campaigns.

---

## 7. Data architecture

| Store | Data | Durability role | Retention |
|---|---|---|---|
| PostgreSQL | campaigns, ads, budget accounts, reservations, outbox, processed events, daily stats | System of record. `CHECK` constraints enforce budget invariants as a backstop. | Reservations: per policy (partition by day, §15 of OOAD); outbox: 1 day after publish; processed events: 7 days |
| Redis | `adserve:cand:v1:{FORMAT}:{REGION}` JSON lists, key set `adserve:cand:keys` | Disposable hint. Losing it costs latency only. | TTL 30 s |
| Kafka | `tracking.v1` (6 partitions), `tracking.v1.dlt` | At-least-once transport for analytics | Broker retention (7 days default) |

Schema migrations are owned by Flyway (`db/migration`). Hibernate only validates the mapping (`ddl-auto=validate`).

---

## 8. Failure behaviour (OOAD §6.4)

| Dependency down | Serving | Impressions | Clicks / billing | Analytics | Health |
|---|---|---|---|---|---|
| Redis | Served from the DB (breaker opens, at most 10 concurrent loads) | unaffected | unaffected | unaffected | `DEGRADED` (HTTP 200) |
| Kafka | unaffected | `503`, client retries | Charged; outbox rows wait and are relayed later | Delayed, then catches up | `DEGRADED` (HTTP 200) |
| PostgreSQL | `NO_FILL / TEMPORARILY_UNAVAILABLE` | unaffected (publishes to Kafka) | `503 DEPENDENCY_UNAVAILABLE` | Consumer retries, then DLT | `DOWN` (HTTP 503) |
| Slow PostgreSQL | 200 ms statement timeout on candidate load and reserve, then no fill | — | — | — | — |
| Poison event | — | — | — | Retried 3 times with backoff, then sent to `tracking.v1.dlt`; the partition keeps flowing | metric `adserve.events.dead.letter` |

---

## 9. Non-functional requirements

| NFR | Target | How it is met |
|---|---|---|
| Serve latency | p95 < 100 ms (estimate 10–15 ms) | Redis hit, in-memory ranking, 2 SQL statements in 1 transaction, bounded attempts (K = 3), per-dependency timeouts |
| Never overspend | 0 overspend under concurrency | Conditional `UPDATE` re-evaluated under the row lock; `CHECK` constraints; BUD-11 runs 200 parallel reservations on PostgreSQL |
| Charge once per click | Exactly once | Settle guard `status = 'RESERVED'`; deterministic event id; BUD-06, TRK-04 |
| Analytics correctness | Each event counted once | `processed_events` dedupe, commutative counters, offsets committed after the DB transaction |
| Availability | Serving survives a Redis or Kafka outage | Circuit breaker, DB fallback, serving has no Kafka dependency |
| Scalability | Horizontal; per-campaign row lock limits one hot campaign to a few hundred serves/s | Stateless replicas; documented evolution: budget leasing (OOAD §15) |
| Security | No forged clicks, no cross-advertiser access | HMAC-SHA256 tokens with key rotation (`kid`), JWT for advertisers, ownership check that reports foreign campaigns as not found |
| Observability | Health and RED metrics | Actuator health groups, Prometheus registry, metrics listed in LLD §9 |
| Testability | Domain tests need no infrastructure | Ports and in-memory adapters; one ledger contract suite run on both implementations |

---

## 10. Technology stack

| Concern | Choice |
|---|---|
| Language, runtime | Java 21 (builds and tests also pass on newer JDKs) |
| Framework | Spring Boot 3.3 (Web MVC, Actuator, JDBC, Data JPA, Data Redis with Lettuce, Kafka) |
| Persistence | PostgreSQL 16, Flyway, Hibernate 6.5 for `Campaign`/`Ad` only, `JdbcTemplate` everywhere else |
| Cache | Redis 7 |
| Messaging | Apache Kafka 3.7 (KRaft), Spring Kafka `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` |
| Security | Nimbus JOSE + JWT (advertisers); HMAC-SHA256 (tracking tokens) |
| Metrics | Micrometer + Prometheus registry |
| Tests | JUnit 5, AssertJ, Awaitility, ArchUnit. In-process servers, so no Docker: PostgreSQL 16 (zonky embedded-postgres), Redis protocol (jedis-mock), Kafka KRaft (spring-kafka-test). k6 for load. Testcontainers stays on the test classpath for teams that prefer real containers in CI |

---

## 11. Evolution path

Unchanged from OOAD §15. Main triggers: a hot single campaign (introduce budget leasing), `reservations` growth
(day partitions), large candidate lists (in-process L1 cache), and product changes to the attribution window or
billing model.
