package postgres

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/recap-studio/backend/internal/domain"
)

type Store struct {
	pool *pgxpool.Pool
}

func NewStore(pool *pgxpool.Pool) *Store {
	return &Store{pool: pool}
}

func (s *Store) Ping(ctx context.Context) error {
	return s.pool.Ping(ctx)
}

func setTenantScope(ctx context.Context, tx pgx.Tx, tenantID uuid.UUID) error {
	_, err := tx.Exec(ctx, "SELECT set_config('app.current_tenant_id', $1, true)", tenantID.String())
	return err
}

func (s *Store) GetWallet(ctx context.Context, tenantID uuid.UUID) (domain.CreditWallet, []domain.CreditLedgerEntry, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.CreditWallet{}, nil, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := setTenantScope(ctx, tx, tenantID); err != nil {
		return domain.CreditWallet{}, nil, err
	}

	var w domain.CreditWallet
	err = tx.QueryRow(ctx, `
		SELECT tenant_id, balance_credits, reserved_credits, version, updated_at
		FROM credit_wallets
		WHERE tenant_id = $1`, tenantID).
		Scan(&w.TenantID, &w.BalanceCredits, &w.ReservedCredits, &w.Version, &w.UpdatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.CreditWallet{}, nil, domain.ErrNotFound
	}
	if err != nil {
		return domain.CreditWallet{}, nil, err
	}

	rows, err := tx.Query(ctx, `
		SELECT id, tenant_id, entry_type, delta_credits, balance_after,
		       reference_type, reference_id, idempotency_key, created_by, created_at
		FROM credit_ledger
		WHERE tenant_id = $1
		ORDER BY created_at DESC, id DESC
		LIMIT 50`, tenantID)
	if err != nil {
		return domain.CreditWallet{}, nil, err
	}
	defer rows.Close()

	var ledger []domain.CreditLedgerEntry
	for rows.Next() {
		var e domain.CreditLedgerEntry
		if err := rows.Scan(
			&e.ID, &e.TenantID, &e.EntryType, &e.DeltaCredits, &e.BalanceAfter,
			&e.ReferenceType, &e.ReferenceID, &e.IdempotencyKey, &e.CreatedBy, &e.CreatedAt,
		); err != nil {
			return domain.CreditWallet{}, nil, err
		}
		ledger = append(ledger, e)
	}
	return w, ledger, rows.Err()
}

func (s *Store) ReserveCreditsAndCreateJob(ctx context.Context, job domain.RecapJob, idempotencyKey string) (domain.RecapJob, bool, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.RecapJob{}, false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := setTenantScope(ctx, tx, job.TenantID); err != nil {
		return domain.RecapJob{}, false, err
	}

	// Idempotency replay guard
	var existingBody []byte
	err = tx.QueryRow(ctx, `
		SELECT response_body FROM idempotency_keys
		WHERE tenant_id = $1 AND key = $2 AND expires_at > NOW()`,
		job.TenantID, idempotencyKey).Scan(&existingBody)
	if err == nil && len(existingBody) > 0 {
		var replay domain.RecapJob
		if uErr := json.Unmarshal(existingBody, &replay); uErr == nil {
			return replay, true, nil
		}
	}

	// Row-level lock on tenant wallet to prevent concurrent double-spend
	var balance, reserved int64
	err = tx.QueryRow(ctx, `
		SELECT balance_credits, reserved_credits
		FROM credit_wallets
		WHERE tenant_id = $1
		FOR UPDATE`, job.TenantID).Scan(&balance, &reserved)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.RecapJob{}, false, domain.ErrNotFound
	}
	if err != nil {
		return domain.RecapJob{}, false, err
	}
	if balance < job.EstimatedCredits {
		return domain.RecapJob{}, false, domain.ErrInsufficientCredits
	}

	newBalance := balance - job.EstimatedCredits
	newReserved := reserved + job.EstimatedCredits

	if _, err := tx.Exec(ctx, `
		UPDATE credit_wallets
		SET balance_credits = $2, reserved_credits = $3, version = version + 1, updated_at = NOW()
		WHERE tenant_id = $1`, job.TenantID, newBalance, newReserved); err != nil {
		return domain.RecapJob{}, false, err
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO credit_ledger (
			tenant_id, entry_type, delta_credits, balance_after,
			reference_type, reference_id, idempotency_key, created_by
		) VALUES ($1, 'job_reserve', $2, $3, 'recap_job', $4, $5, $6)`,
		job.TenantID, -job.EstimatedCredits, newBalance, job.ID, "reserve:"+idempotencyKey, job.CreatedByUserID); err != nil {
		return domain.RecapJob{}, false, err
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO recap_jobs (
			id, tenant_id, project_id, created_by_user_id, ingest_mode,
			proxy_object_key, status, progress_pct, estimated_credits
		) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)`,
		job.ID, job.TenantID, job.ProjectID, job.CreatedByUserID, string(job.IngestMode),
		job.ProxyObjectKey, string(job.Status), job.ProgressPct, job.EstimatedCredits); err != nil {
		return domain.RecapJob{}, false, err
	}

	payload, _ := json.Marshal(map[string]any{
		"job_id":    job.ID.String(),
		"tenant_id": job.TenantID.String(),
	})
	if _, err := tx.Exec(ctx, `
		INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
		VALUES ($1, 'recap_job', $2, 'recap_job.queued', $3)`,
		job.TenantID, job.ID, payload); err != nil {
		return domain.RecapJob{}, false, err
	}

	body, _ := json.Marshal(job)
	if _, err := tx.Exec(ctx, `
		INSERT INTO idempotency_keys (tenant_id, key, route, request_hash, response_status, response_body, expires_at)
		VALUES ($1, $2, 'POST /v1/jobs', $3, 202, $4, NOW() + INTERVAL '24 hours')`,
		job.TenantID, idempotencyKey, job.ID.String(), body); err != nil {
		return domain.RecapJob{}, false, err
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.RecapJob{}, false, err
	}
	return job, false, nil
}

func (s *Store) GetJob(ctx context.Context, tenantID, jobID uuid.UUID) (domain.RecapJob, error) {
	var j domain.RecapJob
	var mode, status string
	err := s.pool.QueryRow(ctx, `
		SELECT id, tenant_id, project_id, created_by_user_id, ingest_mode, proxy_object_key,
		       COALESCE(bundle_object_key, ''), status, progress_pct, estimated_credits,
		       settled_credits, gemini_input_tokens, gemini_output_tokens, tts_characters,
		       COALESCE(error_code, ''), COALESCE(error_message, ''), media_purged_at, created_at, updated_at
		FROM recap_jobs
		WHERE tenant_id = $1 AND id = $2`, tenantID, jobID).
		Scan(&j.ID, &j.TenantID, &j.ProjectID, &j.CreatedByUserID, &mode, &j.ProxyObjectKey,
			&j.BundleObjectKey, &status, &j.ProgressPct, &j.EstimatedCredits,
			&j.SettledCredits, &j.GeminiInputToks, &j.GeminiOutputToks, &j.TTSCharacters,
			&j.ErrorCode, &j.ErrorMessage, &j.MediaPurgedAt, &j.CreatedAt, &j.UpdatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.RecapJob{}, domain.ErrNotFound
	}
	if err != nil {
		return domain.RecapJob{}, err
	}
	j.IngestMode = domain.IngestMode(mode)
	j.Status = domain.JobStatus(status)
	return j, nil
}

func (s *Store) UpdateJobProgress(ctx context.Context, tenantID, jobID uuid.UUID, status domain.JobStatus, pct int) error {
	_, err := s.pool.Exec(ctx, `
		UPDATE recap_jobs
		SET status = $3, progress_pct = $4, started_at = COALESCE(started_at, NOW()), updated_at = NOW()
		WHERE tenant_id = $1 AND id = $2`, tenantID, jobID, string(status), pct)
	return err
}

func (s *Store) CompleteJobAndSettleCredits(ctx context.Context, tenantID, jobID uuid.UUID, bundleKey string, actualCredits, inToks, outToks, ttsChars int64) (domain.RecapJob, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.RecapJob{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := setTenantScope(ctx, tx, tenantID); err != nil {
		return domain.RecapJob{}, err
	}

	var estCredits int64
	err = tx.QueryRow(ctx, `
		SELECT estimated_credits FROM recap_jobs
		WHERE tenant_id = $1 AND id = $2 AND status NOT IN ('completed', 'failed', 'canceled')
		FOR UPDATE`, tenantID, jobID).Scan(&estCredits)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.RecapJob{}, domain.ErrConflict
	}
	if err != nil {
		return domain.RecapJob{}, err
	}

	var balance, reserved int64
	if err := tx.QueryRow(ctx, `
		SELECT balance_credits, reserved_credits FROM credit_wallets
		WHERE tenant_id = $1 FOR UPDATE`, tenantID).Scan(&balance, &reserved); err != nil {
		return domain.RecapJob{}, err
	}

	refundDelta := max(0, estCredits-actualCredits)
	newBalance := balance + refundDelta
	newReserved := max(0, reserved-estCredits)

	if _, err := tx.Exec(ctx, `
		UPDATE credit_wallets
		SET balance_credits = $2, reserved_credits = $3, version = version + 1, updated_at = NOW()
		WHERE tenant_id = $1`, tenantID, newBalance, newReserved); err != nil {
		return domain.RecapJob{}, err
	}

	if refundDelta > 0 {
		if _, err := tx.Exec(ctx, `
			INSERT INTO credit_ledger (
				tenant_id, entry_type, delta_credits, balance_after,
				reference_type, reference_id, idempotency_key
			) VALUES ($1, 'job_settle', $2, $3, 'recap_job', $4, $5)`,
			tenantID, refundDelta, newBalance, jobID, "settle:"+jobID.String()); err != nil {
			return domain.RecapJob{}, err
		}
	}

	if _, err := tx.Exec(ctx, `
		UPDATE recap_jobs
		SET status = 'completed', progress_pct = 100, bundle_object_key = $3,
		    settled_credits = $4, gemini_input_tokens = $5, gemini_output_tokens = $6,
		    tts_characters = $7, completed_at = NOW(), updated_at = NOW()
		WHERE tenant_id = $1 AND id = $2`,
		tenantID, jobID, bundleKey, actualCredits, inToks, outToks, ttsChars); err != nil {
		return domain.RecapJob{}, err
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.RecapJob{}, err
	}
	return s.GetJob(ctx, tenantID, jobID)
}

func (s *Store) FailJobAndRefundCredits(ctx context.Context, tenantID, jobID uuid.UUID, errCode, errMsg string) (domain.RecapJob, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.RecapJob{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := setTenantScope(ctx, tx, tenantID); err != nil {
		return domain.RecapJob{}, err
	}

	var estCredits int64
	err = tx.QueryRow(ctx, `
		SELECT estimated_credits FROM recap_jobs
		WHERE tenant_id = $1 AND id = $2 AND status NOT IN ('completed', 'failed', 'canceled')
		FOR UPDATE`, tenantID, jobID).Scan(&estCredits)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.RecapJob{}, domain.ErrConflict
	}
	if err != nil {
		return domain.RecapJob{}, err
	}

	var balance, reserved int64
	if err := tx.QueryRow(ctx, `
		SELECT balance_credits, reserved_credits FROM credit_wallets
		WHERE tenant_id = $1 FOR UPDATE`, tenantID).Scan(&balance, &reserved); err != nil {
		return domain.RecapJob{}, err
	}

	newBalance := balance + estCredits
	newReserved := max(0, reserved-estCredits)

	if _, err := tx.Exec(ctx, `
		UPDATE credit_wallets
		SET balance_credits = $2, reserved_credits = $3, version = version + 1, updated_at = NOW()
		WHERE tenant_id = $1`, tenantID, newBalance, newReserved); err != nil {
		return domain.RecapJob{}, err
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO credit_ledger (
			tenant_id, entry_type, delta_credits, balance_after,
			reference_type, reference_id, idempotency_key
		) VALUES ($1, 'job_refund', $2, $3, 'recap_job', $4, $5)`,
		tenantID, estCredits, newBalance, jobID, "refund:"+jobID.String()); err != nil {
		return domain.RecapJob{}, err
	}

	if _, err := tx.Exec(ctx, `
		UPDATE recap_jobs
		SET status = 'failed', progress_pct = 100, settled_credits = 0,
		    error_code = $3, error_message = $4, completed_at = NOW(), updated_at = NOW()
		WHERE tenant_id = $1 AND id = $2`,
		tenantID, jobID, errCode, errMsg); err != nil {
		return domain.RecapJob{}, err
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.RecapJob{}, err
	}
	return s.GetJob(ctx, tenantID, jobID)
}

func (s *Store) SubmitLocalPayment(ctx context.Context, sub domain.PaymentSubmission, idempotencyKey string) (domain.PaymentSubmission, bool, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.PaymentSubmission{}, false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := setTenantScope(ctx, tx, sub.TenantID); err != nil {
		return domain.PaymentSubmission{}, false, err
	}

	var existing []byte
	if err := tx.QueryRow(ctx, `
		SELECT response_body FROM idempotency_keys
		WHERE tenant_id = $1 AND key = $2 AND expires_at > NOW()`,
		sub.TenantID, idempotencyKey).Scan(&existing); err == nil && len(existing) > 0 {
		var replay domain.PaymentSubmission
		if json.Unmarshal(existing, &replay) == nil {
			return replay, true, nil
		}
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO payment_submissions (
			id, tenant_id, subscription_id, submitted_by_user_id,
			payment_method, amount_minor, currency, slip_object_key, status
		) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, 'pending_verification')`,
		sub.ID, sub.TenantID, sub.SubscriptionID, sub.SubmittedBy,
		sub.PaymentMethod, sub.AmountMinor, sub.Currency, sub.SlipObjectKey); err != nil {
		return domain.PaymentSubmission{}, false, err
	}

	body, _ := json.Marshal(sub)
	if _, err := tx.Exec(ctx, `
		INSERT INTO idempotency_keys (tenant_id, key, route, request_hash, response_status, response_body, expires_at)
		VALUES ($1, $2, 'POST /v1/billing/local-payments', $3, 201, $4, NOW() + INTERVAL '24 hours')`,
		sub.TenantID, idempotencyKey, sub.ID.String(), body); err != nil {
		return domain.PaymentSubmission{}, false, err
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.PaymentSubmission{}, false, err
	}
	return sub, false, nil
}

func (s *Store) ListPendingLocalPayments(ctx context.Context, limit int) ([]domain.PaymentSubmission, error) {
	if limit <= 0 || limit > 100 {
		limit = 50
	}
	rows, err := s.pool.Query(ctx, `
		SELECT ps.id, ps.tenant_id, ps.subscription_id, ps.submitted_by_user_id,
		       ps.payment_method, ps.amount_minor, ps.currency, ps.slip_object_key,
		       p.monthly_credits, ps.status, ps.created_at, ps.updated_at
		FROM payment_submissions ps
		JOIN subscriptions s ON s.tenant_id = ps.tenant_id AND s.id = ps.subscription_id
		JOIN plans p ON p.id = s.plan_id
		WHERE ps.status = 'pending_verification'
		ORDER BY ps.created_at ASC
		LIMIT $1`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var list []domain.PaymentSubmission
	for rows.Next() {
		var sub domain.PaymentSubmission
		if err := rows.Scan(
			&sub.ID, &sub.TenantID, &sub.SubscriptionID, &sub.SubmittedBy,
			&sub.PaymentMethod, &sub.AmountMinor, &sub.Currency, &sub.SlipObjectKey,
			&sub.GrantCredits, &sub.Status, &sub.CreatedAt, &sub.UpdatedAt,
		); err != nil {
			return nil, err
		}
		list = append(list, sub)
	}
	return list, rows.Err()
}

func (s *Store) DecideLocalPayment(ctx context.Context, paymentID, actorID uuid.UUID, approve bool, note, requestID string) (domain.PaymentSubmission, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.PaymentSubmission{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var sub domain.PaymentSubmission
	err = tx.QueryRow(ctx, `
		SELECT ps.id, ps.tenant_id, ps.subscription_id, ps.submitted_by_user_id,
		       ps.payment_method, ps.amount_minor, ps.currency, ps.slip_object_key,
		       p.monthly_credits, ps.status
		FROM payment_submissions ps
		JOIN subscriptions s ON s.tenant_id = ps.tenant_id AND s.id = ps.subscription_id
		JOIN plans p ON p.id = s.plan_id
		WHERE ps.id = $1 AND ps.status = 'pending_verification'
		FOR UPDATE OF ps`, paymentID).
		Scan(&sub.ID, &sub.TenantID, &sub.SubscriptionID, &sub.SubmittedBy,
			&sub.PaymentMethod, &sub.AmountMinor, &sub.Currency, &sub.SlipObjectKey,
			&sub.GrantCredits, &sub.Status)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.PaymentSubmission{}, domain.ErrConflict
	}
	if err != nil {
		return domain.PaymentSubmission{}, err
	}

	newStatus := "rejected"
	action := "payment.rejected"
	if approve {
		newStatus = "approved"
		action = "payment.approved"

		var balance int64
		if err := tx.QueryRow(ctx, `
			SELECT balance_credits FROM credit_wallets WHERE tenant_id = $1 FOR UPDATE`, sub.TenantID).Scan(&balance); err != nil {
			return domain.PaymentSubmission{}, err
		}
		newBalance := balance + sub.GrantCredits
		if _, err := tx.Exec(ctx, `
			UPDATE credit_wallets SET balance_credits = $2, version = version + 1, updated_at = NOW()
			WHERE tenant_id = $1`, sub.TenantID, newBalance); err != nil {
			return domain.PaymentSubmission{}, err
		}
		if _, err := tx.Exec(ctx, `
			INSERT INTO credit_ledger (
				tenant_id, entry_type, delta_credits, balance_after,
				reference_type, reference_id, idempotency_key, created_by
			) VALUES ($1, 'plan_grant', $2, $3, 'payment_submission', $4, $5, $6)`,
			sub.TenantID, sub.GrantCredits, newBalance, sub.ID, "payment:"+sub.ID.String(), actorID); err != nil {
			return domain.PaymentSubmission{}, err
		}
		if _, err := tx.Exec(ctx, `
			UPDATE subscriptions SET status = 'active', updated_at = NOW()
			WHERE tenant_id = $1 AND id = $2`, sub.TenantID, sub.SubscriptionID); err != nil {
			return domain.PaymentSubmission{}, err
		}
	}

	now := time.Now().UTC()
	if _, err := tx.Exec(ctx, `
		UPDATE payment_submissions
		SET status = $2, reviewed_by_user_id = $3, review_note = $4, reviewed_at = $5, updated_at = $5
		WHERE id = $1`, sub.ID, newStatus, actorID, note, now); err != nil {
		return domain.PaymentSubmission{}, err
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO audit_logs (tenant_id, actor_user_id, action, target_type, target_id, reason, request_id)
		VALUES ($1, $2, $3, 'payment_submission', $4, $5, $6)`,
		sub.TenantID, actorID, action, sub.ID, note, requestID); err != nil {
		return domain.PaymentSubmission{}, err
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.PaymentSubmission{}, err
	}

	sub.Status = newStatus
	sub.ReviewedBy = &actorID
	sub.ReviewNote = note
	sub.UpdatedAt = now
	return sub, nil
}

func (s *Store) CreateUserWithWorkspace(ctx context.Context, user domain.UserAccount, workspaceName string, freeTrialCredits int64) (domain.UserAccount, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.UserAccount{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	if _, err := tx.Exec(ctx, `
		INSERT INTO users (id, email_enc, email_bidx, password_hash, display_name, locale, is_platform_admin)
		VALUES ($1, $2, $3, $4, $5, $6, $7)`,
		user.ID, user.EmailEnc, user.EmailBidx, user.PasswordHash, user.DisplayName, user.Locale, user.IsPlatformAdmin); err != nil {
		return domain.UserAccount{}, domain.ErrConflict
	}

	slug := "ws-" + user.DefaultTenantID.String()[:8]
	if _, err := tx.Exec(ctx, `
		INSERT INTO tenants (id, slug, name, timezone, status)
		VALUES ($1, $2, $3, 'Asia/Yangon', 'active')`,
		user.DefaultTenantID, slug, workspaceName); err != nil {
		return domain.UserAccount{}, err
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO tenant_members (tenant_id, user_id, role)
		VALUES ($1, $2, 'owner')`,
		user.DefaultTenantID, user.ID); err != nil {
		return domain.UserAccount{}, err
	}

	if _, err := tx.Exec(ctx, `
		INSERT INTO credit_wallets (tenant_id, balance_credits, reserved_credits)
		VALUES ($1, $2, 0)`,
		user.DefaultTenantID, freeTrialCredits); err != nil {
		return domain.UserAccount{}, err
	}

	if freeTrialCredits > 0 {
		if _, err := tx.Exec(ctx, `
			INSERT INTO credit_ledger (
				tenant_id, entry_type, delta_credits, balance_after,
				reference_type, reference_id, idempotency_key, created_by
			) VALUES ($1, 'plan_grant', $2, $2, 'tenant', $1, $3, $4)`,
			user.DefaultTenantID, freeTrialCredits, "trial:"+user.DefaultTenantID.String(), user.ID); err != nil {
			return domain.UserAccount{}, err
		}
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.UserAccount{}, err
	}
	return user, nil
}

func (s *Store) FindUserByEmailBlindIndex(ctx context.Context, emailBidx []byte) (domain.UserAccount, error) {
	var u domain.UserAccount
	var role string
	err := s.pool.QueryRow(ctx, `
		SELECT u.id, u.email_enc, u.email_bidx, COALESCE(u.password_hash, ''), u.display_name,
		       u.locale, u.is_platform_admin, tm.tenant_id, tm.role
		FROM users u
		JOIN tenant_members tm ON tm.user_id = u.id AND tm.deleted_at IS NULL
		WHERE u.email_bidx = $1 AND u.deleted_at IS NULL
		ORDER BY tm.created_at ASC
		LIMIT 1`, emailBidx).
		Scan(&u.ID, &u.EmailEnc, &u.EmailBidx, &u.PasswordHash, &u.DisplayName,
			&u.Locale, &u.IsPlatformAdmin, &u.DefaultTenantID, &role)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.UserAccount{}, domain.ErrNotFound
	}
	if err != nil {
		return domain.UserAccount{}, err
	}
	u.DefaultRole = domain.Role(role)
	return u, nil
}

func (s *Store) CreateSession(ctx context.Context, session domain.UserSession) error {
	_, err := s.pool.Exec(ctx, `
		INSERT INTO user_sessions (id, user_id, tenant_id, device_id, platform, refresh_token_hash, expires_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7)`,
		session.ID, session.UserID, session.TenantID, session.DeviceID, session.Platform, session.RefreshTokenHash, session.ExpiresAt)
	return err
}

func (s *Store) RotateRefreshSession(ctx context.Context, oldHash, newHash []byte, newExpiresAt time.Time) (domain.Principal, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.Principal{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var sessionID, userID, tenantID uuid.UUID
	var role string
	var isAdmin bool
	err = tx.QueryRow(ctx, `
		SELECT s.id, s.user_id, s.tenant_id, tm.role, u.is_platform_admin
		FROM user_sessions s
		JOIN users u ON u.id = s.user_id AND u.deleted_at IS NULL
		JOIN tenant_members tm ON tm.tenant_id = s.tenant_id AND tm.user_id = s.user_id AND tm.deleted_at IS NULL
		WHERE s.refresh_token_hash = $1 AND s.revoked_at IS NULL AND s.expires_at > NOW()
		FOR UPDATE OF s`, oldHash).
		Scan(&sessionID, &userID, &tenantID, &role, &isAdmin)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.Principal{}, domain.ErrUnauthorized
	}
	if err != nil {
		return domain.Principal{}, err
	}

	if _, err := tx.Exec(ctx, `
		UPDATE user_sessions SET refresh_token_hash = $2, expires_at = $3 WHERE id = $1`,
		sessionID, newHash, newExpiresAt); err != nil {
		return domain.Principal{}, err
	}

	if err := tx.Commit(ctx); err != nil {
		return domain.Principal{}, err
	}
	return domain.Principal{
		UserID:          userID,
		TenantID:        tenantID,
		Role:            domain.Role(role),
		IsPlatformAdmin: isAdmin,
	}, nil
}

func (s *Store) CreateProject(ctx context.Context, proj domain.RecapProject) (domain.RecapProject, error) {
	_, err := s.pool.Exec(ctx, `
		INSERT INTO recap_projects (
			id, tenant_id, created_by_user_id, title, source_filename_hash,
			source_duration_ms, source_width, source_height, target_aspect_ratio,
			language, style_preset, copyright_max_clip_ms
		) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)`,
		proj.ID, proj.TenantID, proj.CreatedByUserID, proj.Title, proj.SourceFilenameHash,
		proj.SourceDurationMS, proj.SourceWidth, proj.SourceHeight, proj.TargetAspectRatio,
		proj.Language, proj.StylePreset, proj.CopyrightMaxClipMS)
	if err != nil {
		return domain.RecapProject{}, err
	}
	return proj, nil
}

func (s *Store) ListProjects(ctx context.Context, tenantID uuid.UUID, limit int) ([]domain.RecapProject, error) {
	if limit <= 0 || limit > 100 {
		limit = 50
	}
	rows, err := s.pool.Query(ctx, `
		SELECT id, tenant_id, created_by_user_id, title, source_filename_hash,
		       source_duration_ms, source_width, source_height, target_aspect_ratio,
		       language, style_preset, copyright_max_clip_ms, created_at, updated_at
		FROM recap_projects
		WHERE tenant_id = $1 AND deleted_at IS NULL
		ORDER BY created_at DESC, id DESC
		LIMIT $2`, tenantID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var list []domain.RecapProject
	for rows.Next() {
		var p domain.RecapProject
		if err := rows.Scan(
			&p.ID, &p.TenantID, &p.CreatedByUserID, &p.Title, &p.SourceFilenameHash,
			&p.SourceDurationMS, &p.SourceWidth, &p.SourceHeight, &p.TargetAspectRatio,
			&p.Language, &p.StylePreset, &p.CopyrightMaxClipMS, &p.CreatedAt, &p.UpdatedAt,
		); err != nil {
			return nil, err
		}
		list = append(list, p)
	}
	return list, rows.Err()
}

func (s *Store) ChargeSegmentRegeneration(
	ctx context.Context,
	tenantID, jobID, segmentID, actorID uuid.UUID,
	costCredits int64,
	narrationText, audioKey string,
	durationMS int64,
	idempotencyKey string,
) (domain.RecapSegment, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return domain.RecapSegment{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if err := setTenantScope(ctx, tx, tenantID); err != nil {
		return domain.RecapSegment{}, err
	}

	var balance int64
	err = tx.QueryRow(ctx, `SELECT balance_credits FROM credit_wallets WHERE tenant_id = $1 FOR UPDATE`, tenantID).Scan(&balance)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.RecapSegment{}, domain.ErrNotFound
	}
	if err != nil {
		return domain.RecapSegment{}, err
	}
	if balance < costCredits {
		return domain.RecapSegment{}, domain.ErrInsufficientCredits
	}
	newBalance := balance - costCredits
	if _, err := tx.Exec(ctx, `
		UPDATE credit_wallets SET balance_credits = $2, version = version + 1, updated_at = NOW()
		WHERE tenant_id = $1`, tenantID, newBalance); err != nil {
		return domain.RecapSegment{}, err
	}
	if _, err := tx.Exec(ctx, `
		INSERT INTO credit_ledger (
			tenant_id, entry_type, delta_credits, balance_after,
			reference_type, reference_id, idempotency_key, created_by
		) VALUES ($1, 'job_settle', $2, $3, 'recap_segment', $4, $5, $6)`,
		tenantID, -costCredits, newBalance, segmentID, "regen:"+idempotencyKey, actorID); err != nil {
		return domain.RecapSegment{}, err
	}

	var seg domain.RecapSegment
	err = tx.QueryRow(ctx, `
		UPDATE recap_segments
		SET narration_text = $4, tts_audio_key = $5, tts_duration_ms = $6, version = version + 1, updated_at = NOW()
		WHERE tenant_id = $1 AND job_id = $2 AND id = $3
		RETURNING id, tenant_id, job_id, sequence_index, source_start_ms, source_end_ms,
		          narration_text, emotion_tone, tts_audio_key, tts_duration_ms, version`,
		tenantID, jobID, segmentID, narrationText, audioKey, durationMS).
		Scan(&seg.ID, &seg.TenantID, &seg.JobID, &seg.SequenceIndex, &seg.SourceStartMS, &seg.SourceEndMS,
			&seg.NarrationText, &seg.EmotionTone, &seg.TTSAudioKey, &seg.TTSDurationMS, &seg.Version)
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.RecapSegment{}, domain.ErrNotFound
	}
	if err != nil {
		return domain.RecapSegment{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return domain.RecapSegment{}, err
	}
	return seg, nil
}

func (s *Store) ApplyStripeCreditGrant(ctx context.Context, tenantID uuid.UUID, eventID string, grantCredits int64) (int64, bool, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return 0, false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	idemKey := "stripe:" + eventID
	var existingBalance int64
	err = tx.QueryRow(ctx, `SELECT balance_after FROM credit_ledger WHERE tenant_id = $1 AND idempotency_key = $2`,
		tenantID, idemKey).Scan(&existingBalance)
	if err == nil {
		return existingBalance, true, nil
	}

	var balance int64
	if err := tx.QueryRow(ctx, `SELECT balance_credits FROM credit_wallets WHERE tenant_id = $1 FOR UPDATE`, tenantID).Scan(&balance); err != nil {
		return 0, false, err
	}
	newBalance := balance + grantCredits
	if _, err := tx.Exec(ctx, `
		UPDATE credit_wallets SET balance_credits = $2, version = version + 1, updated_at = NOW()
		WHERE tenant_id = $1`, tenantID, newBalance); err != nil {
		return 0, false, err
	}
	if _, err := tx.Exec(ctx, `
		INSERT INTO credit_ledger (
			tenant_id, entry_type, delta_credits, balance_after,
			reference_type, reference_id, idempotency_key
		) VALUES ($1, 'plan_grant', $2, $3, 'stripe_event', $1, $4)`,
		tenantID, grantCredits, newBalance, idemKey); err != nil {
		return 0, false, err
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, false, err
	}
	return newBalance, false, nil
}

func (s *Store) MarkExpiredMediaPurged(ctx context.Context, olderThan time.Time) (int64, error) {
	tag, err := s.pool.Exec(ctx, `
		UPDATE recap_jobs
		SET media_purged_at = NOW(), updated_at = NOW()
		WHERE media_purged_at IS NULL AND created_at < $1`, olderThan)
	if err != nil {
		return 0, err
	}
	return tag.RowsAffected(), nil
}

// Compile-time assertion that postgres.Store satisfies domain.Store.
var _ domain.Store = (*Store)(nil)

func ConnectPool(ctx context.Context, dsn string) (*pgxpool.Pool, error) {
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return nil, fmt.Errorf("parse database url: %w", err)
	}
	cfg.MaxConns = 20
	cfg.MinConns = 2
	cfg.MaxConnLifetime = 30 * time.Minute
	return pgxpool.NewWithConfig(ctx, cfg)
}
