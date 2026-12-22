-- RecapStudio Production SaaS Pricing Plans Seed (Idempotent)
-- Source of Truth: docs/PRD.md Section 3

BEGIN;

INSERT INTO plans (
    id, code, name, price_minor, currency, monthly_credits,
    max_concurrent_jobs, max_export_resolution, watermark_enabled, is_active
) VALUES
    (
        '01950000-0000-7000-8000-000000000001',
        'free_trial',
        'Free Trial',
        0,
        'USD',
        30,
        1,
        '720p',
        TRUE,
        TRUE
    ),
    (
        '01950000-0000-7000-8000-000000000002',
        'creator_pro',
        'Creator Pro',
        1900,
        'USD',
        450,
        2,
        '4k',
        FALSE,
        TRUE
    ),
    (
        '01950000-0000-7000-8000-000000000003',
        'studio_team',
        'Studio Team',
        5900,
        'USD',
        1800,
        5,
        '4k',
        FALSE,
        TRUE
    )
ON CONFLICT (code) DO NOTHING;

COMMIT;
