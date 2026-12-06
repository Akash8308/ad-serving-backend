# AdServe

Contextual ad-serving backend. Design: [`docs/AD_SERVE_OOAD.md`](docs/AD_SERVE_OOAD.md); review that shaped it:
[`docs/AD_SERVE_DESIGN_REVIEW.md`](docs/AD_SERVE_DESIGN_REVIEW.md).

## Status

| Area | State |
|---|---|
| Domain, ledger rules, ranking, `ServeAdUseCase` | done, unit-tested |
| Tracking (impression/click), analytics, reservation-expiry sweeper | done, tested end to end in memory |
| **REST controllers, error catalog, DTO mapping** | **done** (see below) |
| In-memory adapters (`memory` profile) | done: the whole API runs with no external services |
| Dev authentication stub | done, **development only** |
| PostgreSQL ledger, JPA mapping, Flyway DDL | next (design sections 7 and 12) |
| Redis candidate cache, Kafka + outbox relay | next |
| Real JWT verification for advertisers | next |

## REST API

Base path `/api/v1`. Errors are RFC 7807 `application/problem+json` with a stable `code` (design section 10.2).

| Method | Path | Auth | Success |
|---|---|---|---|
| POST | `/campaigns` | advertiser | 201 + `Location` |
| GET | `/campaigns/{id}` | advertiser | 200 |
| PUT | `/campaigns/{id}` | advertiser | 200 |
| POST | `/campaigns/{id}/activate` \| `pause` \| `resume` \| `complete` | advertiser | 200 |
| GET | `/campaigns/{id}/analytics?from=&to=` | advertiser | 200 |
| POST | `/ads/serve` | publisher key | 200 (`FILLED` or `NO_FILL`) |
| POST | `/events/impressions` | signed token | 202 |
| POST | `/events/clicks` | signed token | 200 (`SETTLED` or `DUPLICATE`) |

Authentication in the `dev` profile (never use outside a developer machine):

- Advertiser: `Authorization: Bearer <advertiser UUID>`, for example `Bearer 00000000-0000-0000-0000-0000000000a1`.
  The token *is* the identity, so anyone can act as any advertiser. Without `advertiser-auth=dev-token` every
  advertiser request returns 401.
- Publisher: `X-Publisher-Key: dev-publisher-key-101` for publisher `pub-101` (the body's `publisherId` must match).

A Postman collection and environment are in `postman/`.

## Run the API now (no Docker needed)

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=dev,memory
```

In IntelliJ add VM option `-Dspring.profiles.active=dev,memory`. The `memory` profile keeps campaigns, budget and
statistics in process memory: everything is lost on restart and nothing is shared between instances.

With real PostgreSQL, Redis and Kafka (`docker compose up -d`, profile `dev` only) the app will not start until the
persistence adapters exist; use `memory` for now.

## Configuration

`src/main/resources/application.properties` holds the base settings. Hosts and secrets come from environment
variables (`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `KAFKA_BOOTSTRAP_SERVERS`, `ADSERVE_TOKEN_KEY_K1`).
`application-dev.properties` gives local credentials and the dev authentication settings;
`application-memory.properties` switches off the database, Redis and Kafka auto-configuration.

Read by code today: `adserve.budget.reservation-ttl`, `adserve.budget.expiry-sweep-interval`,
`adserve.budget.expiry-sweep-batch-size`, `adserve.serving.max-reservation-attempts`, `adserve.tracking.*`,
`adserve.security.*`. The remaining `adserve.*` keys (timeouts, outbox and consumer settings) are bound when the
PostgreSQL, Redis and Kafka adapters are added.

## Run the tests

```bash
mvn test
```

No Docker needed. Test classes by kind:

- Unit and contract tests (`campaign`, `budget`, `serving`, `tracking`): domain rules, the shared `BudgetLedgerContract`.
- `EndToEndFlowTest` / `ApiLayerTest`: request mapping, error catalog, authentication, and the full serve, impression,
  click and analytics flow on the in-memory adapters.
- `ApiIntegrationTest`: the same flows over HTTP with MockMvc (loads Spring with profiles `dev,memory`).
- `ArchitectureTest`: ArchUnit rules for the layering.

## Layout

```
com.adserve.shared      value objects shared by every context
com.adserve.campaign    domain / application / api   (config + lifecycle; no money counters)
com.adserve.budget      domain / application         (BudgetLedger port, BudgetAccount rules, expiry sweep)
com.adserve.serving     domain / application / api   (read model, ranking, ServeAdUseCase)
com.adserve.tracking    domain / application / api / infrastructure   (signed token, impression and click)
com.adserve.analytics   domain / application / api   (idempotent counters, CTR)
com.adserve.api         error catalog, exception handler, authentication stubs
com.adserve.memory      in-memory adapters for the "memory" profile and tests
com.adserve.config      Spring wiring and configuration properties
```

`src/test/.../testsupport` holds the remaining test doubles. `BudgetLedgerContract` defines the behavior every
ledger must have; the PostgreSQL ledger will extend that same class.

## Known difference from the design document

The document lists BUD-11 and BUD-12 (parallel reservation, settle-versus-sweeper race) as PostgreSQL-only. They are
implemented in the shared contract so they also run against the in-memory ledger; the PostgreSQL run is the one
that proves the SQL.
