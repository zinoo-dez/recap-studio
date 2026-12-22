-- RecapStudio Migration 0003: Outbox Crash-Safe Lease & Dead-Letter Queue (DLQ)
-- Expand-only zero-downtime migration adding visibility lease timeouts and retry/DLQ tracking.

ALTER TABLE outbox_events
    ADD COLUMN IF NOT EXISTS claimed_at       TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS lease_until      TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS attempt_count    INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS max_attempts     INT NOT NULL DEFAULT 3,
    ADD COLUMN IF NOT EXISTS dead_lettered_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS last_error       TEXT;

CREATE INDEX IF NOT EXISTS idx_outbox_claimable
    ON outbox_events (created_at ASC)
    WHERE published_at IS NULL AND dead_lettered_at IS NULL;
