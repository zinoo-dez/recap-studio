# Production Database Schema & Migrations — RecapStudio

> **Engine:** PostgreSQL 16+  
> **Upstream Requirements:** [PRD.md](./PRD.md) (`FR-001`..`FR-008`, `STORY-001`..`STORY-008`)  
> **Architecture Companion:** [ARCHITECTURE.md](./ARCHITECTURE.md)  

---

## 1. Data Classification & Privacy-by-Design Matrix

| Table | Sensitive Columns | Classification | Protection & Erasure Strategy |
| :--- | :--- | :--- | :--- |
| `users` | `email_enc`, `email_bidx`, `phone_enc`, `password_hash` | `Confidential PII` / `Restricted` | `AES-256-GCM` AEAD encryption (`*_enc`) + keyed `HMAC-SHA256` blind index (`*_bidx`) for exact lookup; Argon2id password hash; erasable on GDPR/PDPA request while preserving anonymized `user_id` in immutable financial ledgers. |
| `user_sessions` | `refresh_token_hash`, `device_id` | `Restricted` | Store SHA-256 hash only; revoke on rotation reuse detection. |
| `payment_submissions` | `slip_object_key`, `payer_reference_enc` | `Confidential PII` | Private R2 bucket (short-lived signed URL for Admin review only); encrypted reference. |
| `credit_ledger` | `delta_credits`, `amount_minor` | `Internal` (Financial) | Append-only immutable table (`BIGINT` only — zero `FLOAT`). Never hard-deleted. |
| `audit_logs` | `actor_id`, `before_state`, `after_state` | `Internal` (Compliance) | Append-only immutable compliance log; zero raw secrets/PII in JSONB payload. |

---

## 2. Entity-Relationship Diagram (Mermaid)

```mermaid
erDiagram
    TENANTS ||--o{ TENANT_MEMBERS : has
    USERS ||--o{ TENANT_MEMBERS : belongs_to
    USERS ||--o{ USER_SESSIONS : authenticates
    PLANS ||--o{ SUBSCRIPTIONS : defines
    TENANTS ||--o{ SUBSCRIPTIONS : subscribes
    TENANTS ||--|| CREDIT_WALLETS : owns
    TENANTS ||--o{ CREDIT_LEDGER : records
    TENANTS ||--o{ PAYMENT_SUBMISSIONS : submits
    TENANTS ||--o{ RECAP_PROJECTS : contains
    RECAP_PROJECTS ||--o{ RECAP_JOBS : runs
    RECAP_JOBS ||--o{ RECAP_SEGMENTS : produces
    TENANTS ||--o{ IDEMPOTENCY_KEYS : guards
    TENANTS ||--o{ OUTBOX_EVENTS : emits
    TENANTS ||--o{ AUDIT_LOGS : tracks
```

---

## 3. Production PostgreSQL DDL (`migrations/0001_init.sql`)

> **Database Invariants Enforced:**
> - Ordered `UUID` (`UUIDv7` generated in Go application layer) or `BIGINT GENERATED ALWAYS AS IDENTITY`.
> - `tenant_id` scoping + Composite Foreign Keys `(tenant_id, id)` on every tenant-owned table.
> - Strict `BIGINT` minor currency units & integer credits (zero `FLOAT`/`DOUBLE`).
> - Strict UTC `TIMESTAMPTZ` everywhere + IANA `timezone` on `tenants`.
> - Partial unique indexes (`WHERE deleted_at IS NULL`) on soft-deletable tables.
> - Every foreign key indexed + ESR (`Equality -> Sort -> Range`) composite indexes.

```sql
-- ============================================================================
-- 1. CORE IDENTITY & MULTI-TENANT WORKSPACES (FR-001 / STORY-001)
-- ============================================================================

CREATE TABLE users (
    id              UUID PRIMARY KEY, -- UUIDv7
    email_enc       BYTEA NOT NULL,   -- AES-256-GCM encrypted email
    email_bidx      BYTEA NOT NULL,   -- HMAC-SHA256 blind index
    phone_enc       BYTEA,            -- AES-256-GCM encrypted phone (optional)
    password_hash   TEXT,             -- Argon2id (nullable for OAuth-only users)
    display_name    TEXT NOT NULL,
    locale          VARCHAR(8) NOT NULL DEFAULT 'my' CHECK (locale IN ('my', 'en')),
    is_platform_admin BOOLEAN NOT NULL DEFAULT FALSE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);

CREATE UNIQUE INDEX uq_users_email_bidx_active
    ON users (email_bidx)
    WHERE deleted_at IS NULL;

CREATE TABLE user_sessions (
    id                  UUID PRIMARY KEY, -- UUIDv7
    user_id             UUID NOT NULL REFERENCES users(id),
    tenant_id           UUID NOT NULL REFERENCES tenants(id), -- Active workspace bound to session
    device_id           TEXT NOT NULL,
    platform            VARCHAR(16) NOT NULL CHECK (platform IN ('android', 'ios', 'macos', 'windows', 'linux')),
    refresh_token_hash  BYTEA NOT NULL UNIQUE,
    expires_at          TIMESTAMPTZ NOT NULL,
    revoked_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_user_sessions_user_id ON user_sessions (user_id, created_at DESC);
CREATE INDEX idx_user_sessions_tenant_id ON user_sessions (tenant_id, user_id);

CREATE TABLE tenants (
    id          UUID PRIMARY KEY, -- UUIDv7 (workspace_id)
    slug        TEXT NOT NULL,
    name        TEXT NOT NULL,
    timezone    TEXT NOT NULL DEFAULT 'Asia/Yangon',
    status      VARCHAR(24) NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'suspended')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at  TIMESTAMPTZ
);

CREATE UNIQUE INDEX uq_tenants_slug_active
    ON tenants (slug)
    WHERE deleted_at IS NULL;

CREATE TABLE tenant_members (
    tenant_id   UUID NOT NULL REFERENCES tenants(id),
    user_id     UUID NOT NULL REFERENCES users(id),
    role        VARCHAR(24) NOT NULL CHECK (role IN ('owner', 'editor', 'viewer')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at  TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, user_id)
);

CREATE INDEX idx_tenant_members_user_id ON tenant_members (user_id);

-- ============================================================================
-- 2. PLANS, SUBSCRIPTIONS, LOCAL QR PAYMENTS & ATOMIC LEDGER (FR-002 / STORY-002)
-- ============================================================================

CREATE TABLE plans (
    id                      UUID PRIMARY KEY, -- UUIDv7
    code                    VARCHAR(32) NOT NULL UNIQUE, -- 'free_trial', 'creator_pro', 'studio_team'
    name                    TEXT NOT NULL,
    price_minor             BIGINT NOT NULL CHECK (price_minor >= 0), -- e.g. 1900 = $19.00
    currency                CHAR(3) NOT NULL DEFAULT 'USD',
    monthly_credits         BIGINT NOT NULL CHECK (monthly_credits >= 0),
    max_concurrent_jobs     SMALLINT NOT NULL DEFAULT 1 CHECK (max_concurrent_jobs >= 1),
    max_export_resolution   VARCHAR(16) NOT NULL DEFAULT '720p' CHECK (max_export_resolution IN ('720p', '1080p', '4k')),
    watermark_enabled       BOOLEAN NOT NULL DEFAULT TRUE,
    is_active               BOOLEAN NOT NULL DEFAULT TRUE,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE subscriptions (
    id                      UUID PRIMARY KEY, -- UUIDv7
    tenant_id               UUID NOT NULL REFERENCES tenants(id),
    plan_id                 UUID NOT NULL REFERENCES plans(id),
    provider                VARCHAR(24) NOT NULL CHECK (provider IN ('free', 'stripe', 'local_qr')),
    provider_sub_id         TEXT,
    status                  VARCHAR(24) NOT NULL CHECK (
                                status IN ('pending_verification', 'active', 'past_due_grace', 'read_only_expired', 'canceled')
                            ),
    current_period_start    TIMESTAMPTZ NOT NULL,
    current_period_end      TIMESTAMPTZ NOT NULL,
    canceled_at             TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, id)
);

CREATE INDEX idx_subscriptions_tenant_status ON subscriptions (tenant_id, status, current_period_end DESC);
CREATE INDEX idx_subscriptions_plan_id ON subscriptions (plan_id);

CREATE TABLE payment_submissions (
    id                      UUID PRIMARY KEY, -- UUIDv7
    tenant_id               UUID NOT NULL REFERENCES tenants(id),
    subscription_id         UUID NOT NULL,
    submitted_by_user_id    UUID NOT NULL REFERENCES users(id),
    payment_method          VARCHAR(24) NOT NULL CHECK (payment_method IN ('kbzpay', 'wavepay', 'ayapay', 'bank_transfer', 'stripe')),
    amount_minor            BIGINT NOT NULL CHECK (amount_minor > 0),
    currency                CHAR(3) NOT NULL DEFAULT 'MMK',
    payer_reference_enc     BYTEA,            -- AES-256-GCM encrypted transfer ref
    slip_object_key         TEXT NOT NULL,    -- Private R2 key
    status                  VARCHAR(24) NOT NULL DEFAULT 'pending_verification' CHECK (
                                status IN ('pending_verification', 'approved', 'rejected')
                            ),
    reviewed_by_user_id     UUID REFERENCES users(id),
    review_note             TEXT,
    reviewed_at             TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    FOREIGN KEY (tenant_id, subscription_id) REFERENCES subscriptions(tenant_id, id)
);

CREATE INDEX idx_payment_submissions_tenant_status ON payment_submissions (tenant_id, status, created_at DESC);
CREATE INDEX idx_payment_submissions_tenant_sub ON payment_submissions (tenant_id, subscription_id);
CREATE INDEX idx_payment_submissions_admin_queue ON payment_submissions (status, created_at ASC) WHERE status = 'pending_verification';
CREATE INDEX idx_payment_submissions_sub_user ON payment_submissions (submitted_by_user_id);
CREATE INDEX idx_payment_submissions_rev_user ON payment_submissions (reviewed_by_user_id) WHERE reviewed_by_user_id IS NOT NULL;

CREATE TABLE credit_wallets (
    tenant_id           UUID PRIMARY KEY REFERENCES tenants(id),
    balance_credits     BIGINT NOT NULL DEFAULT 0 CHECK (balance_credits >= 0),
    reserved_credits    BIGINT NOT NULL DEFAULT 0 CHECK (reserved_credits >= 0),
    version             BIGINT NOT NULL DEFAULT 1,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE credit_ledger (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    entry_type      VARCHAR(24) NOT NULL CHECK (
                        entry_type IN ('plan_grant', 'topup', 'job_reserve', 'job_settle', 'job_refund', 'admin_adjust')
                    ),
    delta_credits   BIGINT NOT NULL, -- positive for credit, negative for debit
    balance_after   BIGINT NOT NULL CHECK (balance_after >= 0),
    reference_type  VARCHAR(32) NOT NULL, -- 'subscription', 'recap_job', 'recap_segment', 'payment_submission'
    reference_id    UUID NOT NULL,
    idempotency_key TEXT NOT NULL,
    created_by      UUID REFERENCES users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX idx_credit_ledger_tenant_created ON credit_ledger (tenant_id, created_at DESC, id DESC);
CREATE INDEX idx_credit_ledger_ref ON credit_ledger (tenant_id, reference_type, reference_id);
CREATE INDEX idx_credit_ledger_created_by ON credit_ledger (created_by) WHERE created_by IS NOT NULL;

-- ============================================================================
-- 3. PROJECTS, PROXY UPLOADS, AI RECAP JOBS & SEGMENTS (FR-003..FR-007)
-- ============================================================================

CREATE TABLE recap_projects (
    id                      UUID PRIMARY KEY, -- UUIDv7
    tenant_id               UUID NOT NULL REFERENCES tenants(id),
    created_by_user_id      UUID NOT NULL REFERENCES users(id),
    title                   TEXT NOT NULL,
    source_filename_hash    CHAR(64) NOT NULL, -- SHA-256 fingerprint for local relinking
    source_duration_ms      BIGINT NOT NULL CHECK (source_duration_ms > 0),
    source_width            INT NOT NULL CHECK (source_width > 0),
    source_height           INT NOT NULL CHECK (source_height > 0),
    target_aspect_ratio     VARCHAR(8) NOT NULL DEFAULT '16:9' CHECK (target_aspect_ratio IN ('16:9', '9:16')),
    language                VARCHAR(8) NOT NULL DEFAULT 'my' CHECK (language IN ('my', 'en')),
    style_preset            VARCHAR(32) NOT NULL DEFAULT 'dramatic_my',
    copyright_max_clip_ms   INT NOT NULL DEFAULT 4000 CHECK (copyright_max_clip_ms BETWEEN 1500 AND 10000),
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at              TIMESTAMPTZ,
    UNIQUE (tenant_id, id)
);

CREATE INDEX idx_recap_projects_tenant_created ON recap_projects (tenant_id, created_at DESC, id DESC) WHERE deleted_at IS NULL;
CREATE INDEX idx_recap_projects_creator ON recap_projects (created_by_user_id);

CREATE TABLE recap_jobs (
    id                      UUID PRIMARY KEY, -- UUIDv7
    tenant_id               UUID NOT NULL REFERENCES tenants(id),
    project_id              UUID NOT NULL,
    created_by_user_id      UUID NOT NULL REFERENCES users(id),
    ingest_mode             VARCHAR(16) NOT NULL CHECK (ingest_mode IN ('srt_audio', 'visual_proxy')),
    proxy_object_key        TEXT NOT NULL,    -- Ephemeral R2 key (24h TTL)
    bundle_object_key       TEXT,             -- Output EDL + TTS bundle R2 key (24h TTL)
    status                  VARCHAR(24) NOT NULL DEFAULT 'queued' CHECK (
                                status IN ('uploading', 'queued', 'analyzing', 'synthesizing', 'completed', 'failed', 'canceled')
                            ),
    progress_pct            SMALLINT NOT NULL DEFAULT 0 CHECK (progress_pct BETWEEN 0 AND 100),
    estimated_credits       BIGINT NOT NULL CHECK (estimated_credits >= 0),
    settled_credits         BIGINT CHECK (settled_credits >= 0),
    gemini_input_tokens     BIGINT NOT NULL DEFAULT 0,
    gemini_output_tokens    BIGINT NOT NULL DEFAULT 0,
    tts_characters          BIGINT NOT NULL DEFAULT 0,
    error_code              VARCHAR(64),
    error_message           TEXT,
    media_purged_at         TIMESTAMPTZ,      -- Set when 24h R2 lifecycle purge verified (FR-008)
    started_at              TIMESTAMPTZ,
    completed_at            TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, project_id) REFERENCES recap_projects(tenant_id, id)
);

CREATE INDEX idx_recap_jobs_tenant_status_created ON recap_jobs (tenant_id, status, created_at DESC, id DESC);
CREATE INDEX idx_recap_jobs_project_id ON recap_jobs (tenant_id, project_id);
CREATE INDEX idx_recap_jobs_creator ON recap_jobs (created_by_user_id);
CREATE INDEX idx_recap_jobs_purge_pending ON recap_jobs (created_at ASC) WHERE media_purged_at IS NULL;

CREATE TABLE recap_segments (
    id                  UUID PRIMARY KEY, -- UUIDv7
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    job_id              UUID NOT NULL,
    sequence_index      INT NOT NULL CHECK (sequence_index >= 0),
    source_start_ms     BIGINT NOT NULL CHECK (source_start_ms >= 0),
    source_end_ms       BIGINT NOT NULL,
    narration_text      TEXT NOT NULL,
    emotion_tone        VARCHAR(32) NOT NULL DEFAULT 'neutral',
    tts_audio_key       TEXT,             -- Ephemeral R2 segment key (FR-006 regeneration)
    tts_duration_ms     INT CHECK (tts_duration_ms > 0),
    version             INT NOT NULL DEFAULT 1,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CHECK (source_end_ms > source_start_ms),
    UNIQUE (tenant_id, job_id, sequence_index),
    FOREIGN KEY (tenant_id, job_id) REFERENCES recap_jobs(tenant_id, id)
);

CREATE INDEX idx_recap_segments_job_seq ON recap_segments (tenant_id, job_id, sequence_index ASC);

-- ============================================================================
-- 4. IDEMPOTENCY, TRANSACTIONAL OUTBOX & AUDIT LOGS (FR-002, FR-004, FR-008)
-- ============================================================================

CREATE TABLE idempotency_keys (
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    key             TEXT NOT NULL,
    route           TEXT NOT NULL,
    request_hash    CHAR(64) NOT NULL,
    response_status SMALLINT,
    response_body   JSONB,
    expires_at      TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, key)
);

CREATE INDEX idx_idempotency_expires ON idempotency_keys (expires_at ASC);

CREATE TABLE outbox_events (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    aggregate_type  VARCHAR(32) NOT NULL, -- 'recap_job', 'recap_segment', 'subscription'
    aggregate_id    UUID NOT NULL,
    event_type      VARCHAR(64) NOT NULL, -- 'recap_job.queued', 'segment.regenerate_requested'
    payload         JSONB NOT NULL,
    published_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_unpublished ON outbox_events (created_at ASC) WHERE published_at IS NULL;
CREATE INDEX idx_outbox_tenant ON outbox_events (tenant_id, created_at DESC);

CREATE TABLE audit_logs (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       UUID REFERENCES tenants(id),
    actor_user_id   UUID REFERENCES users(id),
    action          VARCHAR(64) NOT NULL, -- 'payment.approved', 'credit.admin_adjust', 'tenant.suspended'
    target_type     VARCHAR(32) NOT NULL,
    target_id       UUID NOT NULL,
    reason          TEXT,
    before_state    JSONB,
    after_state     JSONB,
    request_id      TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_audit_logs_tenant_created ON audit_logs (tenant_id, created_at DESC, id DESC);
CREATE INDEX idx_audit_logs_actor ON audit_logs (actor_user_id, created_at DESC) WHERE actor_user_id IS NOT NULL;
```

---

## 4. Row-Level Security (Defense-in-Depth)

Every tenant-scoped table (`subscriptions`, `payment_submissions`, `credit_wallets`, `credit_ledger`, `recap_projects`, `recap_jobs`, `recap_segments`, `idempotency_keys`, `outbox_events`) enforces PostgreSQL RLS using `SET LOCAL app.current_tenant_id = '<uuid>';` inside each Go DB transaction so cross-tenant BOLA/IDOR leaks are blocked at the database engine layer.
