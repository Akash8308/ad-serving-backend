-- Support the hourly retention purge (design section 12 notes) without full scans.
CREATE INDEX ix_outbox_published ON outbox (published_at) WHERE published_at IS NOT NULL;
CREATE INDEX ix_processed_events_at ON processed_events (processed_at);
