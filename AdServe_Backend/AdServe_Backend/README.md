# AdServe

Contextual ad-serving backend: advertisers create budgeted CPC campaigns, publishers request an ad for a page, and
impressions and clicks are tracked into per-campaign analytics. A click charges the advertiser exactly once, and
spend can never pass the total or daily budget.

| Document | What it is |
|---|---|
| [`docs/AdServe_Project_Problem_Statement.md`](docs/AdServe_Project_Problem_Statement.md) | The brief: requirements and constraints |
| [`docs/AD_SERVE_OOAD.md`](docs/AD_SERVE_OOAD.md) | Object-oriented analysis and design, including the test catalog (SRV-, BUD-, TRK-, ... ids) |
| [`docs/AD_SERVE_DESIGN_REVIEW.md`](docs/AD_SERVE_DESIGN_REVIEW.md) | The review that shaped the design |
| [`docs/HLD.md`](docs/HLD.md) | High-level design: context, containers, main flows, failure modes, deployment |
| [`docs/LLD.md`](docs/LLD.md) | Low-level design: packages, schema, SQL, cache, outbox, consumer, configuration, tests |

## Status

Everything in the design is implemented and tested. The suite has 209 tests and needs no Docker.

| Area | Implementation |
|---|---|
| Campaigns | Domain rules, JPA mapping with optimistic locking, Flyway schema (`V1`, `V2`) |
| Budget ledger | PostgreSQL: atomic single-statement reserve, settle, release and expire; CHECK constraints as a backstop; lazy UTC day rollover |
| Serving | Targeting and ranking; Redis candidate cache with single-flight loading, eviction after commit, circuit breaker with a bounded database fallback |
| Tracking | HMAC-signed tokens. Impressions go straight to Kafka. Clicks settle and write an outbox row in one transaction |
| Events | Outbox relay (`FOR UPDATE SKIP LOCKED`). Idempotent consumer. Retries with backoff, then the dead-letter topic |
| Analytics | Idempotent per-day counters, CTR, date-range queries |
| Security | JWT for advertisers (HS256 secret or JWKS with RS256/ES256), API keys for publishers, a dev-only token stub |
| Operations | Health with DEGRADED status, liveness and readiness probes, Prometheus metrics, scheduled jobs, graceful shutdown |
| In-memory mode | Profile `memory` runs the whole API with no external services |

## Requirements

- JDK 21 or newer. Use the bundled Maven wrapper (`./mvnw`); no separate Maven install is needed.
- Docker, only to run against real PostgreSQL 16, Redis 7 and Kafka 3.7 (`docker-compose.yml`).
- [k6](https://k6.io), only for the load test.

## Run it

### Option 1: in memory, no services needed

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev,memory
```

In this mode campaigns, budgets and statistics live in process memory. Everything is lost on restart, and nothing is
shared between instances. In IntelliJ, set the VM option `-Dspring.profiles.active=dev,memory`.

### Option 2: full stack on PostgreSQL, Redis and Kafka

```bash
docker compose up -d
```

```bash
SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run
```

On startup, Flyway creates the schema and the app creates the topics `tracking.v1` and `tracking.v1.dlt`. The
background jobs then start: reservation expiry, outbox relay, purge and lag gauges. Stop the stack with
`docker compose down`; add `-v` to also drop the database volume.

### Option 3: a deployed environment

Build with `./mvnw -DskipTests package`, then run `java -jar target/adserve-0.1.0-SNAPSHOT.jar` with these
environment variables. None of them has a default.

| Variable | Purpose |
|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | PostgreSQL. The schema is migrated on startup |
| `REDIS_HOST`, `REDIS_PORT` | Candidate cache. The port defaults to 6379 |
| `KAFKA_BOOTSTRAP_SERVERS` | Tracking events. `KAFKA_REPLICATION_FACTOR` defaults to 1; use 3 in production |
| `ADSERVE_TOKEN_KEY_ID`, `ADSERVE_TOKEN_KEY_K1` | Signing key for tracking tokens: base64, at least 32 bytes. Add `adserve.tracking.keys.k2` and switch the id to rotate keys |
| `ADSERVE_ADVERTISER_AUTH=jwt` plus `ADSERVE_JWT_ISSUER`, `ADSERVE_JWT_AUDIENCE`, and either `ADSERVE_JWT_HMAC_SECRET` or `ADSERVE_JWT_JWK_SET_URI` | Advertiser authentication. Left unset, every advertiser request gets 401 |
| `adserve.security.publishers.<publisherId>=<key>` | One API key per publisher |

The build targets Java 21. On newer JDKs the tests and `spring-boot:run` pass `-Dnet.bytebuddy.experimental=true`
so Hibernate's bytecode library accepts the newer class-file version. Pass the same flag to `java -jar` if startup
fails with "not supported by the current version of Byte Buddy".

## Try the API

Base path `/api/v1`. Errors are RFC 7807 `application/problem+json` with a stable `code`, for example
`INVALID_STATE_TRANSITION` or `EVENT_BUS_UNAVAILABLE`.

| Method | Path | Auth | Success |
|---|---|---|---|
| POST | `/campaigns` | advertiser | 201 + `Location` |
| GET | `/campaigns/{id}` | advertiser | 200, including budget figures and serving state |
| PUT | `/campaigns/{id}` | advertiser | 200. Omit both budget fields to keep the budget |
| POST | `/campaigns/{id}/activate` \| `pause` \| `resume` \| `complete` | advertiser | 200 |
| GET | `/campaigns/{id}/analytics?from=&to=` | advertiser | 200. ISO dates, default the last 7 days |
| POST | `/ads/serve` | publisher key | 200 with `FILLED` or `NO_FILL` and a reason |
| POST | `/events/impressions` | signed token | 202. 503 `EVENT_BUS_UNAVAILABLE` if Kafka cannot take it: retry |
| POST | `/events/clicks` | signed token | 200 with `SETTLED` or `DUPLICATE` |

Dev-profile credentials. These are fixtures from `application-dev.properties`; never use them outside a developer
machine:

- Advertiser: `Authorization: Bearer <advertiser UUID>`, for example `Bearer 00000000-0000-0000-0000-0000000000a1`.
  The token *is* the identity, so anyone can act as any advertiser.
- Publisher: `X-Publisher-Key: dev-publisher-key-101` for publisher `pub-101`. The body's `publisherId` must match.

A walk-through with curl (start and end dates must bracket today):

```bash
curl -s -H 'Authorization: Bearer 00000000-0000-0000-0000-0000000000a1' -H 'Content-Type: application/json' \
  localhost:8080/api/v1/campaigns -d '{"name":"Shoes","bidMinor":1500,"currency":"INR",
  "totalBudgetMinor":100000,"dailyBudgetMinor":50000,"startAt":"2026-01-01T00:00:00Z","endAt":"2027-12-31T00:00:00Z",
  "targeting":{"keywords":["shoes"],"categories":[],"regions":["IN-KA"],"audienceSegments":[]},
  "ads":[{"format":"BANNER","headline":"Run fast","creativeUrl":"https://cdn.example.com/a.png",
  "destinationUrl":"https://example.com/p"}]}'
# then: POST /api/v1/campaigns/<id>/activate with the same Authorization header

curl -s -H 'X-Publisher-Key: dev-publisher-key-101' -H 'Content-Type: application/json' \
  localhost:8080/api/v1/ads/serve -d '{"publisherId":"pub-101","requestId":"r-1","pageUrl":"https://example.com/x",
  "keywords":["shoes"],"categories":[],"region":"IN-KA","adFormat":"BANNER","audienceSegments":[]}'
# then: POST /api/v1/events/impressions and /api/v1/events/clicks with {"token":"<tracking.token>"}
```

The Postman collection and environment in `postman/` cover the same flow.

## Health and metrics

| Endpoint | Meaning |
|---|---|
| `/actuator/health` | `UP`; `DEGRADED` (HTTP 200) when Redis or Kafka is unreachable, since serving falls back to the database and clicks queue in the outbox; `DOWN` (HTTP 503) when PostgreSQL is unreachable |
| `/actuator/health/liveness` | The process is alive: use as the restart probe |
| `/actuator/health/readiness` | Ready for traffic: includes the database, so an instance cut off from PostgreSQL leaves the load balancer |
| `/actuator/prometheus` | Scrape endpoint |

Metrics worth alerting on:

- `adserve_serve_latency_seconds`: histogram by outcome, with SLO buckets.
- `adserve_serve_requests_total{outcome,reason}`: gives the fill rate.
- `adserve_cache_requests_total{result}`, `adserve_cache_breaker_open`: the candidate cache and its circuit breaker.
- `adserve_ledger_reservations_total{result}`, `adserve_ledger_settlements_total{result}`, `adserve_ledger_expired_total`.
- `adserve_outbox_pending`, `adserve_outbox_lag_seconds`, `adserve_outbox_publish_failures_total`: click events not yet on Kafka.
- `adserve_events_consumed_total{type,result}`, `adserve_events_dead_letter_total`: the consumer and the dead-letter topic.

## Configuration

`src/main/resources/application.properties` holds the base settings and documents every `adserve.*` key. LLD
section 10 explains each one. The keys most often tuned:

| Key | Default | Effect |
|---|---|---|
| `adserve.budget.reservation-ttl` | `10m` | Attribution window. A click after it is rejected, and the reserved funds are released |
| `adserve.serving.candidate-cache-ttl` | `30s` | Upper bound on how stale serving can be if an eviction is lost |
| `adserve.serving.db-timeout`, `db-fallback-max-concurrency` | `200ms`, `10` | Protects PostgreSQL when Redis is down |
| `adserve.serving.breaker-failure-threshold`, `breaker-open-duration` | `5`, `5s` | Redis circuit breaker |
| `adserve.events.impression-publish-timeout` | `300ms` | Longest an impression waits for a Kafka acknowledgement |
| `adserve.events.outbox-poll-interval`, `outbox-batch-size` | `200ms`, `100` | Outbox relay pace |
| `adserve.events.consumer-max-retries`, `consumer-initial-backoff` | `3`, `200ms` | Retries before a record goes to the dead-letter topic |
| `adserve.scheduling.enabled` | `true` | Turns all background jobs off, for tests or a serving-only instance |

`application-dev.properties` holds the local hosts, credentials and dev authentication. `application-memory.properties`
switches off the database, Redis and Kafka auto-configuration.

## Run the tests

```bash
./mvnw test
```

The full suite takes about 20 seconds and needs no Docker. Real servers run inside the test JVM:

- PostgreSQL 16, through zonky embedded-postgres.
- A Redis-protocol server, through jedis-mock.
- A Kafka 3.7 KRaft broker, through spring-kafka-test.

| Tests | What they prove |
|---|---|
| `CampaignTest`, `BudgetAccountTest`, `ServableCampaignTest`, `BidTimesRelevancePolicyTest`, `ServeAdUseCaseTest`, `CampaignUseCasesTest` | Domain rules and use cases |
| `BudgetLedgerContract`, with `InMemoryBudgetLedgerContractTest` and `PostgresBudgetLedgerContractTest` | One ledger contract run against both ledgers, including concurrent reservations and races with the sweeper |
| `PostgresLedgerSafetyTest` | CHECK constraints as a backstop; settle and outbox commit or fail together |
| `JpaCampaignRepositoryTest`, `JdbcStatsRepositoryTest` | The mapping validates against the Flyway schema; optimistic locking; idempotent counters |
| `RedisCandidateCacheTest`, `CircuitBreakerTest`, `SingleFlightTest` | Cache hits and misses, a stampede of 100 loading once, eviction, Redis-down fallback, the breaker, saturation |
| `KafkaTrackingEventPublisherTest`, `OutboxRelayTest`, `TrackingMessageCodecTest` | Broker failures become 503s; the relay marks only acknowledged rows and re-sends after a crash; strict decoding |
| `JwtAdvertiserAuthenticatorTest`, `HmacTrackingTokenCodecTest`, `HealthIndicatorsTest` | Token verification, key rotation, DEGRADED health |
| `ApiLayerTest`, `EndToEndFlowTest`, `ApiIntegrationTest` | HTTP mapping, the error catalog and authentication, on the in-memory adapters |
| `FullStackIntegrationTest` | The production wiring end to end: serve → impression → click → outbox → Kafka → analytics, cache eviction, a poison message going to the dead-letter topic, health, Prometheus |
| `ArchitectureTest` | ArchUnit layering rules |

## Load test

With the full stack running (option 2):

```bash
k6 run perf/serve-load.js
```

The script creates campaigns, then drives `/ads/serve` at a constant arrival rate. The defaults are 300 requests
per second for 60 seconds. Override them with `-e RATE=500 -e DURATION=120s -e CAMPAIGNS=20`. It fails if p95
latency reaches 100 ms or more than 1% of requests fail (LLD section 12).

## Layout

```
com.adserve.shared       value objects shared by every context (ids, Money)
com.adserve.campaign     domain / application / api / infrastructure (JPA)
com.adserve.budget       domain / application / infrastructure (PostgreSQL ledger, expiry sweeper)
com.adserve.serving      domain / application / api / infrastructure (Redis cache, candidate query, breaker)
com.adserve.tracking     domain / application / api / infrastructure (token codec, Kafka publisher)
com.adserve.analytics    domain / application / api / infrastructure (JDBC stats, Kafka listener)
com.adserve.events       tracking message schema and codec; events.outbox holds the relay and maintenance
com.adserve.ops          health indicators, metrics, scheduling
com.adserve.api          error catalog, exception handler, authentication (JWT, publisher keys, dev stub)
com.adserve.memory       in-memory adapters for the "memory" profile
com.adserve.config       Spring wiring and typed configuration properties
```

## Differences from the design document

- The OOAD lists BUD-11 and BUD-12 (parallel reservations, and settle racing the sweeper) as PostgreSQL-only. They
  live in the shared ledger contract, so they run against both ledgers; the PostgreSQL run is the one that proves
  the SQL.
- Health status codes: any custom HTTP mapping replaces Spring Boot's defaults. The configuration therefore restates
  `DOWN=503` and `OUT_OF_SERVICE=503` next to `DEGRADED=200`. `FullStackIntegrationTest` checks all three.
