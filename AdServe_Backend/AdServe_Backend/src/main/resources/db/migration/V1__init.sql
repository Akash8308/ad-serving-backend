-- AdServe schema v1 (design section 12). PostgreSQL is the only authority for money and attribution.
-- Budget invariants are enforced by the ledger's conditional UPDATEs; the CHECK constraints are a backstop.

CREATE TABLE campaigns (
  id uuid PRIMARY KEY, advertiser_id uuid NOT NULL, name text NOT NULL,
  status text NOT NULL CHECK (status IN ('DRAFT','ACTIVE','PAUSED','COMPLETED')),
  bid_minor bigint NOT NULL CHECK (bid_minor > 0), currency char(3) NOT NULL,
  start_at timestamptz NOT NULL, end_at timestamptz NOT NULL CHECK (end_at > start_at),
  keywords text[] NOT NULL DEFAULT '{}', categories text[] NOT NULL DEFAULT '{}',
  regions text[] NOT NULL DEFAULT '{}', audience_segments text[] NOT NULL DEFAULT '{}',
  version bigint NOT NULL, created_at timestamptz NOT NULL, updated_at timestamptz NOT NULL);
CREATE INDEX ix_campaigns_serving ON campaigns (status, end_at);
CREATE INDEX ix_campaigns_advertiser ON campaigns (advertiser_id);

CREATE TABLE ads (
  id uuid PRIMARY KEY, campaign_id uuid NOT NULL REFERENCES campaigns(id),
  format text NOT NULL, headline text NOT NULL, creative_url text NOT NULL, destination_url text NOT NULL);
CREATE INDEX ix_ads_campaign ON ads (campaign_id, format);

CREATE TABLE budget_accounts (
  campaign_id uuid PRIMARY KEY REFERENCES campaigns(id),
  total_limit bigint NOT NULL CHECK (total_limit > 0),
  daily_limit bigint NOT NULL CHECK (daily_limit > 0 AND daily_limit <= total_limit),
  total_spent bigint NOT NULL DEFAULT 0, total_reserved bigint NOT NULL DEFAULT 0,
  daily_day date, daily_spent bigint NOT NULL DEFAULT 0, daily_reserved bigint NOT NULL DEFAULT 0,
  CHECK (total_spent >= 0 AND total_reserved >= 0 AND daily_spent >= 0 AND daily_reserved >= 0),
  CHECK (total_spent + total_reserved <= total_limit),
  CHECK (daily_spent + daily_reserved <= daily_limit));

-- No foreign keys on purpose: the reservation insert is on the serving hot path and must take no extra locks.
CREATE TABLE reservations (
  id uuid PRIMARY KEY, campaign_id uuid NOT NULL, ad_id uuid NOT NULL,
  publisher_id text NOT NULL, request_id text NOT NULL, amount bigint NOT NULL CHECK (amount > 0),
  day date NOT NULL, status text NOT NULL CHECK (status IN ('RESERVED','SETTLED','EXPIRED')),
  created_at timestamptz NOT NULL, expires_at timestamptz NOT NULL, settled_at timestamptz,
  ad_snapshot jsonb NOT NULL, UNIQUE (publisher_id, request_id));
CREATE INDEX ix_reservations_due ON reservations (expires_at) WHERE status = 'RESERVED';

CREATE TABLE outbox (
  id bigserial PRIMARY KEY, event_id text NOT NULL UNIQUE, topic text NOT NULL,
  event_key text NOT NULL, payload jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
  published_at timestamptz);
CREATE INDEX ix_outbox_pending ON outbox (id) WHERE published_at IS NULL;

CREATE TABLE processed_events (event_id text PRIMARY KEY, processed_at timestamptz NOT NULL);
CREATE TABLE campaign_daily_stats (
  campaign_id uuid NOT NULL, day date NOT NULL,
  impressions bigint NOT NULL DEFAULT 0, clicks bigint NOT NULL DEFAULT 0, PRIMARY KEY (campaign_id, day));
