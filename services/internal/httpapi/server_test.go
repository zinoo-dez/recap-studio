package httpapi

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/domain"
	"github.com/recap-studio/backend/internal/infra/r2"
	"github.com/recap-studio/backend/internal/infra/tts"
	"github.com/recap-studio/backend/internal/security"
	"github.com/recap-studio/backend/internal/usecase"
)

type memStore struct {
	mu           sync.Mutex
	wallets      map[uuid.UUID]domain.CreditWallet
	ledger       map[uuid.UUID][]domain.CreditLedgerEntry
	jobs         map[uuid.UUID]domain.RecapJob
	idemJobs     map[string]domain.RecapJob
	payments     map[uuid.UUID]domain.PaymentSubmission
	idemPay      map[string]domain.PaymentSubmission
	audits       []domain.AuditLog
	usersByBidx  map[string]domain.UserAccount
	sessions     map[string]domain.UserSession
	projects     map[uuid.UUID][]domain.RecapProject
	segments     map[uuid.UUID]domain.RecapSegment
	stripeEvents map[string]int64
}

func newMemStore() *memStore {
	return &memStore{
		wallets:      make(map[uuid.UUID]domain.CreditWallet),
		ledger:       make(map[uuid.UUID][]domain.CreditLedgerEntry),
		jobs:         make(map[uuid.UUID]domain.RecapJob),
		idemJobs:     make(map[string]domain.RecapJob),
		payments:     make(map[uuid.UUID]domain.PaymentSubmission),
		idemPay:      make(map[string]domain.PaymentSubmission),
		usersByBidx:  make(map[string]domain.UserAccount),
		sessions:     make(map[string]domain.UserSession),
		projects:     make(map[uuid.UUID][]domain.RecapProject),
		segments:     make(map[uuid.UUID]domain.RecapSegment),
		stripeEvents: make(map[string]int64),
	}
}

func (m *memStore) seedWallet(tenantID uuid.UUID, balance int64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.wallets[tenantID] = domain.CreditWallet{
		TenantID:       tenantID,
		BalanceCredits: balance,
		Version:        1,
		UpdatedAt:      time.Now().UTC(),
	}
}

func (m *memStore) Ping(context.Context) error { return nil }

func (m *memStore) GetWallet(_ context.Context, tenantID uuid.UUID) (domain.CreditWallet, []domain.CreditLedgerEntry, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	w, ok := m.wallets[tenantID]
	if !ok {
		return domain.CreditWallet{}, nil, domain.ErrNotFound
	}
	return w, append([]domain.CreditLedgerEntry(nil), m.ledger[tenantID]...), nil
}

func (m *memStore) ReserveCreditsAndCreateJob(_ context.Context, job domain.RecapJob, idemKey string) (domain.RecapJob, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	k := job.TenantID.String() + ":" + idemKey
	if existing, ok := m.idemJobs[k]; ok {
		return existing, true, nil
	}
	w, ok := m.wallets[job.TenantID]
	if !ok {
		return domain.RecapJob{}, false, domain.ErrNotFound
	}
	if w.BalanceCredits < job.EstimatedCredits {
		return domain.RecapJob{}, false, domain.ErrInsufficientCredits
	}
	w.BalanceCredits -= job.EstimatedCredits
	w.ReservedCredits += job.EstimatedCredits
	w.Version++
	m.wallets[job.TenantID] = w
	m.ledger[job.TenantID] = append(m.ledger[job.TenantID], domain.CreditLedgerEntry{
		TenantID:       job.TenantID,
		EntryType:      domain.LedgerJobReserve,
		DeltaCredits:   -job.EstimatedCredits,
		BalanceAfter:   w.BalanceCredits,
		ReferenceType:  "recap_job",
		ReferenceID:    job.ID,
		IdempotencyKey: "reserve:" + idemKey,
	})
	m.jobs[job.ID] = job
	m.idemJobs[k] = job
	return job, false, nil
}

func (m *memStore) GetJob(_ context.Context, tenantID, jobID uuid.UUID) (domain.RecapJob, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	j, ok := m.jobs[jobID]
	if !ok || j.TenantID != tenantID {
		return domain.RecapJob{}, domain.ErrNotFound
	}
	return j, nil
}

func (m *memStore) UpdateJobProgress(_ context.Context, tenantID, jobID uuid.UUID, status domain.JobStatus, pct int) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	j, ok := m.jobs[jobID]
	if !ok || j.TenantID != tenantID {
		return domain.ErrNotFound
	}
	j.Status = status
	j.ProgressPct = pct
	m.jobs[jobID] = j
	return nil
}

func (m *memStore) CompleteJobAndSettleCredits(_ context.Context, tenantID, jobID uuid.UUID, bundleKey string, actualCredits, inToks, outToks, ttsChars int64) (domain.RecapJob, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	j, ok := m.jobs[jobID]
	if !ok || j.TenantID != tenantID {
		return domain.RecapJob{}, domain.ErrNotFound
	}
	w := m.wallets[tenantID]
	refundDelta := max(0, j.EstimatedCredits-actualCredits)
	w.BalanceCredits += refundDelta
	w.ReservedCredits = max(0, w.ReservedCredits-j.EstimatedCredits)
	m.wallets[tenantID] = w
	j.Status = domain.JobStatusCompleted
	j.ProgressPct = 100
	j.BundleObjectKey = bundleKey
	j.SettledCredits = &actualCredits
	j.GeminiInputToks = inToks
	j.GeminiOutputToks = outToks
	j.TTSCharacters = ttsChars
	m.jobs[jobID] = j
	return j, nil
}

func (m *memStore) FailJobAndRefundCredits(_ context.Context, tenantID, jobID uuid.UUID, errCode, errMsg string) (domain.RecapJob, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	j, ok := m.jobs[jobID]
	if !ok || j.TenantID != tenantID {
		return domain.RecapJob{}, domain.ErrNotFound
	}
	w := m.wallets[tenantID]
	w.BalanceCredits += j.EstimatedCredits
	w.ReservedCredits = max(0, w.ReservedCredits-j.EstimatedCredits)
	m.wallets[tenantID] = w
	m.ledger[tenantID] = append(m.ledger[tenantID], domain.CreditLedgerEntry{
		TenantID:       tenantID,
		EntryType:      domain.LedgerJobRefund,
		DeltaCredits:   j.EstimatedCredits,
		BalanceAfter:   w.BalanceCredits,
		ReferenceType:  "recap_job",
		ReferenceID:    jobID,
		IdempotencyKey: "refund:" + jobID.String(),
	})
	zero := int64(0)
	j.Status = domain.JobStatusFailed
	j.SettledCredits = &zero
	j.ErrorCode = errCode
	j.ErrorMessage = errMsg
	m.jobs[jobID] = j
	return j, nil
}

func (m *memStore) SubmitLocalPayment(_ context.Context, sub domain.PaymentSubmission, idemKey string) (domain.PaymentSubmission, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	k := sub.TenantID.String() + ":" + idemKey
	if existing, ok := m.idemPay[k]; ok {
		return existing, true, nil
	}
	m.payments[sub.ID] = sub
	m.idemPay[k] = sub
	return sub, false, nil
}

func (m *memStore) ListPendingLocalPayments(_ context.Context, _ int) ([]domain.PaymentSubmission, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []domain.PaymentSubmission
	for _, p := range m.payments {
		if p.Status == "pending_verification" {
			out = append(out, p)
		}
	}
	return out, nil
}

func (m *memStore) DecideLocalPayment(_ context.Context, paymentID, actorID uuid.UUID, approve bool, note, requestID string) (domain.PaymentSubmission, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	sub, ok := m.payments[paymentID]
	if !ok || sub.Status != "pending_verification" {
		return domain.PaymentSubmission{}, domain.ErrConflict
	}
	if approve {
		sub.Status = "approved"
		w := m.wallets[sub.TenantID]
		w.BalanceCredits += sub.GrantCredits
		m.wallets[sub.TenantID] = w
	} else {
		sub.Status = "rejected"
	}
	sub.ReviewedBy = &actorID
	sub.ReviewNote = note
	m.payments[paymentID] = sub
	m.audits = append(m.audits, domain.AuditLog{
		TenantID:    sub.TenantID,
		ActorUserID: actorID,
		Action:      "payment." + sub.Status,
		TargetType:  "payment_submission",
		TargetID:    sub.ID,
		Reason:      note,
		RequestID:   requestID,
	})
	return sub, nil
}

func (m *memStore) CreateUserWithWorkspace(_ context.Context, user domain.UserAccount, _ string, freeTrialCredits int64) (domain.UserAccount, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	k := hex.EncodeToString(user.EmailBidx)
	if _, exists := m.usersByBidx[k]; exists {
		return domain.UserAccount{}, domain.ErrConflict
	}
	m.usersByBidx[k] = user
	m.wallets[user.DefaultTenantID] = domain.CreditWallet{
		TenantID:       user.DefaultTenantID,
		BalanceCredits: freeTrialCredits,
		Version:        1,
		UpdatedAt:      time.Now().UTC(),
	}
	return user, nil
}

func (m *memStore) FindUserByEmailBlindIndex(_ context.Context, emailBidx []byte) (domain.UserAccount, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	u, ok := m.usersByBidx[hex.EncodeToString(emailBidx)]
	if !ok {
		return domain.UserAccount{}, domain.ErrNotFound
	}
	return u, nil
}

func (m *memStore) CreateSession(_ context.Context, session domain.UserSession) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.sessions[hex.EncodeToString(session.RefreshTokenHash)] = session
	return nil
}

func (m *memStore) RotateRefreshSession(_ context.Context, oldHash, newHash []byte, newExpiresAt time.Time) (domain.Principal, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	oldK := hex.EncodeToString(oldHash)
	sess, ok := m.sessions[oldK]
	if !ok || time.Now().UTC().After(sess.ExpiresAt) {
		return domain.Principal{}, domain.ErrUnauthorized
	}
	delete(m.sessions, oldK)
	sess.RefreshTokenHash = newHash
	sess.ExpiresAt = newExpiresAt
	m.sessions[hex.EncodeToString(newHash)] = sess
	return domain.Principal{
		UserID:   sess.UserID,
		TenantID: sess.TenantID,
		Role:     domain.RoleOwner,
	}, nil
}

func (m *memStore) CreateProject(_ context.Context, proj domain.RecapProject) (domain.RecapProject, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.projects[proj.TenantID] = append(m.projects[proj.TenantID], proj)
	return proj, nil
}

func (m *memStore) ListProjects(_ context.Context, tenantID uuid.UUID, _ int) ([]domain.RecapProject, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return append([]domain.RecapProject(nil), m.projects[tenantID]...), nil
}

func (m *memStore) ChargeSegmentRegeneration(_ context.Context, tenantID, jobID, segmentID, _ uuid.UUID, costCredits int64, narrationText, audioKey string, durationMS int64, _ string) (domain.RecapSegment, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	w := m.wallets[tenantID]
	if w.BalanceCredits < costCredits {
		return domain.RecapSegment{}, domain.ErrInsufficientCredits
	}
	w.BalanceCredits -= costCredits
	m.wallets[tenantID] = w
	seg := domain.RecapSegment{
		ID:            segmentID,
		TenantID:      tenantID,
		JobID:         jobID,
		SequenceIndex: 1,
		NarrationText: narrationText,
		TTSAudioKey:   audioKey,
		TTSDurationMS: durationMS,
		Version:       2,
	}
	m.segments[segmentID] = seg
	return seg, nil
}

func (m *memStore) ApplyStripeCreditGrant(_ context.Context, tenantID uuid.UUID, eventID string, grantCredits int64) (int64, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if bal, ok := m.stripeEvents[eventID]; ok {
		return bal, true, nil
	}
	w := m.wallets[tenantID]
	w.BalanceCredits += grantCredits
	m.wallets[tenantID] = w
	m.stripeEvents[eventID] = w.BalanceCredits
	return w.BalanceCredits, false, nil
}

func (m *memStore) MarkExpiredMediaPurged(_ context.Context, olderThan time.Time) (int64, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var count int64
	now := time.Now().UTC()
	for id, j := range m.jobs {
		if j.MediaPurgedAt == nil && j.CreatedAt.Before(olderThan) {
			j.MediaPurgedAt = &now
			m.jobs[id] = j
			count++
		}
	}
	return count, nil
}

type fakeGemini struct {
	fail bool
}

func (f *fakeGemini) GenerateEDL(_ context.Context, _ string, _ domain.IngestMode, lang, _ string, durMS int64) (domain.GeminiEdlDocument, int64, int64, error) {
	if f.fail {
		return domain.GeminiEdlDocument{}, 0, 0, errors.New("simulated gemini outage")
	}
	return domain.GeminiEdlDocument{
		SchemaVersion:         "1.0",
		Language:              lang,
		Title:                 "Test Recap",
		TotalSourceDurationMS: durMS,
		Segments: []domain.GeminiEdlSegment{
			{SequenceIndex: 1, SourceStartMS: 1000, SourceEndMS: 9000, NarrationText: "ဇာတ်လမ်းအစမှာပဲ စိတ်ဝင်စားစရာဖြစ်လာပါတယ်။"},
		},
	}, 12000, 1800, nil
}

func newTestEnv(t *testing.T, geminiFail bool) (*Server, *usecase.RecapService, *memStore, *security.JWTManager) {
	t.Helper()
	store := newMemStore()
	jwtMgr, err := security.NewJWTManager(bytes.Repeat([]byte("k"), 32), 15*time.Minute)
	if err != nil {
		t.Fatalf("jwt init: %v", err)
	}
	signer, err := r2.NewSigner("https://example.r2.cloudflarestorage.com", "recap-ephemeral", "ak", "sk")
	if err != nil {
		t.Fatalf("r2 init: %v", err)
	}
	pii, err := security.NewPIICrypto(bytes.Repeat([]byte{0x11}, 32), bytes.Repeat([]byte{0x22}, 32))
	if err != nil {
		t.Fatalf("pii init: %v", err)
	}
	svc := usecase.NewRecapService(store, signer, &fakeGemini{fail: geminiFail}, tts.NewClient("", "", signer), tts.NewMemoryBroker()).
		WithAuth(pii, jwtMgr)
	return NewServer(svc, jwtMgr).WithStripeWebhookSecret("whsec_test_secret"), svc, store, jwtMgr
}

func TestConcurrentDoubleSpendProtectionAndIdempotency(t *testing.T) {
	srv, _, store, jwtMgr := newTestEnv(t, false)
	tenantA := uuid.New()
	store.seedWallet(tenantA, 30)

	tok, _ := jwtMgr.Sign(domain.Principal{UserID: uuid.New(), TenantID: tenantA, Role: domain.RoleOwner})
	projID := uuid.New()

	// 10 concurrent goroutines each requesting a 24-credit job against a 30-credit wallet
	var succeeded atomic.Int32
	var rejected402 atomic.Int32
	var wg sync.WaitGroup

	for i := 0; i < 10; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			body := fmt.Sprintf(`{"project_id":%q,"ingest_mode":"srt_audio","proxy_object_key":"tenants/%s/proxies/p.aac","language":"my","source_duration_ms":7200000}`, projID, tenantA)
			req := httptest.NewRequest(http.MethodPost, "/v1/jobs", bytes.NewBufferString(body))
			req.Header.Set("Authorization", "Bearer "+tok)
			req.Header.Set("Idempotency-Key", fmt.Sprintf("race-key-%d", idx))
			rec := httptest.NewRecorder()
			srv.ServeHTTP(rec, req)
			switch rec.Code {
			case http.StatusAccepted:
				succeeded.Add(1)
			case http.StatusPaymentRequired:
				rejected402.Add(1)
			default:
				t.Errorf("unexpected status %d: %s", rec.Code, rec.Body.String())
			}
		}(i)
	}
	wg.Wait()

	if succeeded.Load() != 1 || rejected402.Load() != 9 {
		t.Fatalf("double-spend guard failed: succeeded=%d rejected402=%d", succeeded.Load(), rejected402.Load())
	}

	w, _, _ := store.GetWallet(context.Background(), tenantA)
	if w.BalanceCredits != 6 || w.ReservedCredits != 24 {
		t.Fatalf("unexpected wallet after race: balance=%d reserved=%d", w.BalanceCredits, w.ReservedCredits)
	}

	// Idempotency replay with same key must NOT double-charge
	body := fmt.Sprintf(`{"project_id":%q,"ingest_mode":"srt_audio","proxy_object_key":"tenants/%s/proxies/p.aac","language":"my","source_duration_ms":7200000}`, projID, tenantA)
	req := httptest.NewRequest(http.MethodPost, "/v1/jobs", bytes.NewBufferString(body))
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set("Idempotency-Key", "race-key-0")
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, req)
	if rec.Code != http.StatusAccepted && rec.Code != http.StatusPaymentRequired {
		t.Fatalf("unexpected replay status: %d", rec.Code)
	}
}

func TestIDORAndRBACSecurityGuards(t *testing.T) {
	srv, _, store, jwtMgr := newTestEnv(t, false)
	tenantA := uuid.New()
	tenantB := uuid.New()
	store.seedWallet(tenantA, 100)
	store.seedWallet(tenantB, 100)

	tokA, _ := jwtMgr.Sign(domain.Principal{UserID: uuid.New(), TenantID: tenantA, Role: domain.RoleOwner})
	tokB, _ := jwtMgr.Sign(domain.Principal{UserID: uuid.New(), TenantID: tenantB, Role: domain.RoleOwner})
	tokViewer, _ := jwtMgr.Sign(domain.Principal{UserID: uuid.New(), TenantID: tenantA, Role: domain.RoleViewer})

	// Tenant A creates a job
	bodyA := fmt.Sprintf(`{"project_id":%q,"ingest_mode":"srt_audio","proxy_object_key":"tenants/%s/proxies/a.aac","language":"my","source_duration_ms":1800000}`, uuid.New(), tenantA)
	req := httptest.NewRequest(http.MethodPost, "/v1/jobs", bytes.NewBufferString(bodyA))
	req.Header.Set("Authorization", "Bearer "+tokA)
	req.Header.Set("Idempotency-Key", "job-a-1")
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, req)
	if rec.Code != http.StatusAccepted {
		t.Fatalf("expected 202, got %d: %s", rec.Code, rec.Body.String())
	}
	var created struct {
		Job domain.RecapJob `json:"job"`
	}
	_ = json.Unmarshal(rec.Body.Bytes(), &created)

	// 1. Cross-tenant IDOR read attempt (Tenant B reads Tenant A's job) -> 404
	reqIDOR := httptest.NewRequest(http.MethodGet, "/v1/jobs/"+created.Job.ID.String(), nil)
	reqIDOR.Header.Set("Authorization", "Bearer "+tokB)
	recIDOR := httptest.NewRecorder()
	srv.ServeHTTP(recIDOR, reqIDOR)
	if recIDOR.Code != http.StatusNotFound {
		t.Fatalf("IDOR read must return 404, got %d", recIDOR.Code)
	}

	// 2. Cross-tenant proxy key injection (Tenant B references Tenant A's proxy key) -> 403
	reqKey := httptest.NewRequest(http.MethodPost, "/v1/jobs", bytes.NewBufferString(bodyA))
	reqKey.Header.Set("Authorization", "Bearer "+tokB)
	reqKey.Header.Set("Idempotency-Key", "idor-key")
	recKey := httptest.NewRecorder()
	srv.ServeHTTP(recKey, reqKey)
	if recKey.Code != http.StatusForbidden {
		t.Fatalf("cross-tenant proxy_object_key must return 403, got %d", recKey.Code)
	}

	// 3. Viewer role cannot create jobs -> 403
	reqViewer := httptest.NewRequest(http.MethodPost, "/v1/jobs", bytes.NewBufferString(bodyA))
	reqViewer.Header.Set("Authorization", "Bearer "+tokViewer)
	reqViewer.Header.Set("Idempotency-Key", "viewer-key")
	recViewer := httptest.NewRecorder()
	srv.ServeHTTP(recViewer, reqViewer)
	if recViewer.Code != http.StatusForbidden {
		t.Fatalf("viewer job creation must return 403, got %d", recViewer.Code)
	}
}

func TestWorkerAutoRefundOnGeminiFailureAndAdminPaymentApproval(t *testing.T) {
	srv, svc, store, jwtMgr := newTestEnv(t, true)
	tenantID := uuid.New()
	store.seedWallet(tenantID, 50)

	owner := domain.Principal{UserID: uuid.New(), TenantID: tenantID, Role: domain.RoleOwner}
	admin := domain.Principal{UserID: uuid.New(), TenantID: tenantID, Role: domain.RoleOwner, IsPlatformAdmin: true}

	// Create job (reserves 10 credits -> balance=40, reserved=10)
	job, _, err := svc.CreateRecapJob(context.Background(), owner, usecase.CreateJobInput{
		ProjectID:        uuid.New(),
		IngestMode:       domain.IngestModeVisualProxy,
		ProxyObjectKey:   fmt.Sprintf("tenants/%s/proxies/fail.mp4", tenantID),
		Language:         "my",
		SourceDurationMS: 600_000,
		IdempotencyKey:   "refund-test-1",
	})
	if err != nil {
		t.Fatalf("CreateRecapJob: %v", err)
	}

	// Process fails because fakeGemini.fail == true -> 100% auto-refund!
	failedJob, err := svc.ProcessRecapJob(context.Background(), tenantID, job.ID)
	if err != nil {
		t.Fatalf("ProcessRecapJob: %v", err)
	}
	if failedJob.Status != domain.JobStatusFailed {
		t.Fatalf("expected failed status, got %s", failedJob.Status)
	}
	w, _, _ := store.GetWallet(context.Background(), tenantID)
	if w.BalanceCredits != 50 || w.ReservedCredits != 0 {
		t.Fatalf("expected 100%% refund (balance=50, reserved=0), got balance=%d reserved=%d", w.BalanceCredits, w.ReservedCredits)
	}

	// Local QR Payment approval grants credits + writes audit log
	sub, _, err := svc.SubmitLocalPayment(context.Background(), owner, domain.PaymentSubmission{
		SubscriptionID: uuid.New(),
		PaymentMethod:  "kbzpay",
		AmountMinor:    65000,
		Currency:       "MMK",
		SlipObjectKey:  "slips/kbz.jpg",
		GrantCredits:   450,
	}, "pay-1")
	if err != nil {
		t.Fatalf("SubmitLocalPayment: %v", err)
	}

	// Non-admin listing pending payments must fail with 403
	ownerTok, _ := jwtMgr.Sign(owner)
	reqListDeny := httptest.NewRequest(http.MethodGet, "/v1/admin/payments", nil)
	reqListDeny.Header.Set("Authorization", "Bearer "+ownerTok)
	recListDeny := httptest.NewRecorder()
	srv.ServeHTTP(recListDeny, reqListDeny)
	if recListDeny.Code != http.StatusForbidden {
		t.Fatalf("non-admin payment list must return 403, got %d", recListDeny.Code)
	}

	// Non-admin approval must fail with 403
	reqDeny := httptest.NewRequest(http.MethodPost, "/v1/admin/payments/"+sub.ID.String()+"/decision", bytes.NewBufferString(`{"approve":true,"note":"hack"}`))
	reqDeny.Header.Set("Authorization", "Bearer "+ownerTok)
	recDeny := httptest.NewRecorder()
	srv.ServeHTTP(recDeny, reqDeny)
	if recDeny.Code != http.StatusForbidden {
		t.Fatalf("non-admin payment approval must return 403, got %d", recDeny.Code)
	}

	// Admin lists pending payments -> sees 1 pending slip
	adminTok, _ := jwtMgr.Sign(admin)
	reqListOK := httptest.NewRequest(http.MethodGet, "/v1/admin/payments", nil)
	reqListOK.Header.Set("Authorization", "Bearer "+adminTok)
	recListOK := httptest.NewRecorder()
	srv.ServeHTTP(recListOK, reqListOK)
	if recListOK.Code != http.StatusOK {
		t.Fatalf("admin list pending payments failed: %d %s", recListOK.Code, recListOK.Body.String())
	}

	// Admin approves -> balance increases by 450 -> 500
	reqApprove := httptest.NewRequest(http.MethodPost, "/v1/admin/payments/"+sub.ID.String()+"/decision", bytes.NewBufferString(`{"approve":true,"note":"KBZPay verified"}`))
	reqApprove.Header.Set("Authorization", "Bearer "+adminTok)
	recApprove := httptest.NewRecorder()
	srv.ServeHTTP(recApprove, reqApprove)
	if recApprove.Code != http.StatusOK {
		t.Fatalf("admin approval failed: %d %s", recApprove.Code, recApprove.Body.String())
	}

	w, _, _ = store.GetWallet(context.Background(), tenantID)
	if w.BalanceCredits != 500 {
		t.Fatalf("expected balance=500 after approval, got %d", w.BalanceCredits)
	}
}

func TestAuthRegisterLoginRefreshAndProjectsAndStripeWebhook(t *testing.T) {
	srv, _, store, _ := newTestEnv(t, false)

	// 1. Register creates user + workspace + 30 Free Trial credits
	regBody := `{"email":"creator@recap.studio","password":"Password123!","display_name":"Aung","locale":"my","device_id":"mac-1","platform":"macos"}`
	req := httptest.NewRequest(http.MethodPost, "/v1/auth/register", bytes.NewBufferString(regBody))
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, req)
	if rec.Code != http.StatusCreated {
		t.Fatalf("register failed: %d %s", rec.Code, rec.Body.String())
	}
	var auth domain.AuthTokens
	_ = json.Unmarshal(rec.Body.Bytes(), &auth)
	if auth.AccessToken == "" || auth.RefreshToken == "" {
		t.Fatal("expected access & refresh tokens")
	}

	// 2. Refresh rotates token; reusing old refresh token must fail (401)
	refReq := httptest.NewRequest(http.MethodPost, "/v1/auth/refresh", bytes.NewBufferString(fmt.Sprintf(`{"refresh_token":%q}`, auth.RefreshToken)))
	refRec := httptest.NewRecorder()
	srv.ServeHTTP(refRec, refReq)
	if refRec.Code != http.StatusOK {
		t.Fatalf("refresh failed: %d %s", refRec.Code, refRec.Body.String())
	}
	reuseReq := httptest.NewRequest(http.MethodPost, "/v1/auth/refresh", bytes.NewBufferString(fmt.Sprintf(`{"refresh_token":%q}`, auth.RefreshToken)))
	reuseRec := httptest.NewRecorder()
	srv.ServeHTTP(reuseRec, reuseReq)
	if reuseRec.Code != http.StatusUnauthorized {
		t.Fatalf("reused refresh token must fail with 401, got %d", reuseRec.Code)
	}

	// 3. Create & list project
	projBody := `{"title":"4K Action Recap","source_duration_ms":10800000,"source_width":3840,"source_height":2160,"target_aspect_ratio":"9:16","language":"my"}`
	pReq := httptest.NewRequest(http.MethodPost, "/v1/projects", bytes.NewBufferString(projBody))
	pReq.Header.Set("Authorization", "Bearer "+auth.AccessToken)
	pRec := httptest.NewRecorder()
	srv.ServeHTTP(pRec, pReq)
	if pRec.Code != http.StatusCreated {
		t.Fatalf("create project failed: %d %s", pRec.Code, pRec.Body.String())
	}

	// 4. Signed Stripe webhook grants 450 credits once (idempotent on replay)
	stripePayload := []byte(fmt.Sprintf(`{"id":"evt_stripe_1","type":"invoice.paid","data":{"object":{"metadata":{"tenant_id":%q,"grant_credits":"450"}}}}`, auth.TenantID))
	ts := time.Now().UTC().Unix()
	mac := hmac.New(sha256.New, []byte("whsec_test_secret"))
	mac.Write([]byte(fmt.Sprintf("%d.", ts)))
	mac.Write(stripePayload)
	sig := fmt.Sprintf("t=%d,v1=%s", ts, hex.EncodeToString(mac.Sum(nil)))

	for i := 0; i < 2; i++ {
		wReq := httptest.NewRequest(http.MethodPost, "/v1/webhooks/stripe", bytes.NewReader(stripePayload))
		wReq.Header.Set("Stripe-Signature", sig)
		wRec := httptest.NewRecorder()
		srv.ServeHTTP(wRec, wReq)
		if wRec.Code != http.StatusOK {
			t.Fatalf("stripe webhook attempt %d failed: %d %s", i, wRec.Code, wRec.Body.String())
		}
	}

	wallet, _, _ := store.GetWallet(context.Background(), auth.TenantID)
	// 30 Free Trial + 450 Stripe (credited exactly ONCE despite 2 webhook deliveries) = 480
	if wallet.BalanceCredits != 480 {
		t.Fatalf("expected 480 credits after idempotent stripe webhook, got %d", wallet.BalanceCredits)
	}
}

func TestAuthPrivacyUnauthenticated401AndInvalidStripeSignature(t *testing.T) {
	srv, _, store, jwtMgr := newTestEnv(t, false)

	// 1. Unauthenticated requests to protected routes MUST return 401
	protected := []struct {
		method string
		path   string
	}{
		{http.MethodGet, "/v1/workspaces/current/wallet"},
		{http.MethodGet, "/v1/projects"},
		{http.MethodPost, "/v1/jobs"},
		{http.MethodGet, "/v1/admin/payments"},
	}
	for _, tc := range protected {
		req := httptest.NewRequest(tc.method, tc.path, nil)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s without token must return 401, got %d", tc.method, tc.path, rec.Code)
		}
	}

	// 2. Data Privacy: Register response must NEVER leak password_hash, password, or encrypted PII
	regBody := `{"email":"privacy@recap.studio","password":"StrongPassword!99","display_name":"Hla","locale":"my","device_id":"mac-2","platform":"macos"}`
	regReq := httptest.NewRequest(http.MethodPost, "/v1/auth/register", bytes.NewBufferString(regBody))
	regRec := httptest.NewRecorder()
	srv.ServeHTTP(regRec, regReq)
	if regRec.Code != http.StatusCreated {
		t.Fatalf("register failed: %d %s", regRec.Code, regRec.Body.String())
	}
	rawResp := regRec.Body.String()
	for _, forbidden := range []string{"StrongPassword!99", "password_hash", "email_ciphertext", "email_bidx"} {
		if bytes.Contains([]byte(rawResp), []byte(forbidden)) {
			t.Fatalf("data privacy violation: response leaked %q", forbidden)
		}
	}

	// 3. Invalid Stripe HMAC signature MUST be rejected and grant 0 credits
	tenantID := uuid.New()
	store.seedWallet(tenantID, 10)
	badPayload := []byte(fmt.Sprintf(`{"id":"evt_forged_1","type":"invoice.paid","data":{"object":{"metadata":{"tenant_id":%q,"grant_credits":"9999"}}}}`, tenantID))
	wReq := httptest.NewRequest(http.MethodPost, "/v1/webhooks/stripe", bytes.NewReader(badPayload))
	wReq.Header.Set("Stripe-Signature", "t=1700000000,v1=deadbeef")
	wRec := httptest.NewRecorder()
	srv.ServeHTTP(wRec, wReq)
	if wRec.Code == http.StatusOK {
		t.Fatalf("forged stripe signature must be rejected, got 200")
	}
	w, _, _ := store.GetWallet(context.Background(), tenantID)
	if w.BalanceCredits != 10 {
		t.Fatalf("forged webhook mutated balance: expected 10, got %d", w.BalanceCredits)
	}

	// 4. Malformed JSON & invalid source_duration_ms rejected with 400 and 0 credit deduction
	tok, _ := jwtMgr.Sign(domain.Principal{UserID: uuid.New(), TenantID: tenantID, Role: domain.RoleOwner})
	badJobReq := httptest.NewRequest(http.MethodPost, "/v1/jobs", bytes.NewBufferString(`{"project_id":`))
	badJobReq.Header.Set("Authorization", "Bearer "+tok)
	badJobReq.Header.Set("Idempotency-Key", "bad-json-1")
	badJobRec := httptest.NewRecorder()
	srv.ServeHTTP(badJobRec, badJobReq)
	if badJobRec.Code != http.StatusBadRequest {
		t.Fatalf("malformed JSON must return 400, got %d", badJobRec.Code)
	}
	w, _, _ = store.GetWallet(context.Background(), tenantID)
	if w.BalanceCredits != 10 {
		t.Fatalf("malformed request mutated balance: expected 10, got %d", w.BalanceCredits)
	}
}

func TestRateLimiterEnforces429AndStrictCORSAllowlist(t *testing.T) {
	srv, _, _, _ := newTestEnv(t, false)
	srv.WithRateLimit(0.01, 2) // allow burst of 2, 3rd must return 429

	// 1. Strict CORS allowlist: trusted Tauri origin gets headers + 204 preflight
	optReq := httptest.NewRequest(http.MethodOptions, "/v1/jobs", nil)
	optReq.Header.Set("Origin", "tauri://localhost")
	optRec := httptest.NewRecorder()
	srv.ServeHTTP(optRec, optReq)
	if optRec.Code != http.StatusNoContent {
		t.Fatalf("expected 204 for CORS preflight, got %d", optRec.Code)
	}
	if got := optRec.Header().Get("Access-Control-Allow-Origin"); got != "tauri://localhost" {
		t.Fatalf("expected allowed origin header, got %q", got)
	}

	// Untrusted origin MUST NOT receive Access-Control-Allow-Origin
	evilReq := httptest.NewRequest(http.MethodOptions, "/v1/jobs", nil)
	evilReq.Header.Set("Origin", "https://evil.example")
	evilRec := httptest.NewRecorder()
	srv.ServeHTTP(evilRec, evilReq)
	if got := evilRec.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("untrusted origin must not be allowed, got %q", got)
	}

	// 2. Per-IP Rate Limiter blocks 3rd rapid login attempt with 429 + Retry-After
	for i := 1; i <= 3; i++ {
		req := httptest.NewRequest(http.MethodPost, "/v1/auth/login", bytes.NewBufferString(`{"email":"a@b.com","password":"x"}`))
		req.RemoteAddr = "198.51.100.10:12345"
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if i <= 2 && rec.Code == http.StatusTooManyRequests {
			t.Fatalf("attempt %d should not be rate-limited yet", i)
		}
		if i == 3 {
			if rec.Code != http.StatusTooManyRequests {
				t.Fatalf("attempt 3 must return 429, got %d", rec.Code)
			}
			if rec.Header().Get("Retry-After") == "" {
				t.Fatal("429 response must include Retry-After header")
			}
		}
	}

	// 3. Trusted loopback proxy (127.0.0.1) X-Forwarded-For uses distinct client IP bucket
	reqB := httptest.NewRequest(http.MethodPost, "/v1/auth/login", bytes.NewBufferString(`{"email":"a@b.com","password":"x"}`))
	reqB.RemoteAddr = "127.0.0.1:54321"
	reqB.Header.Set("X-Forwarded-For", "203.0.113.55, 10.0.0.1")
	recB := httptest.NewRecorder()
	srv.ServeHTTP(recB, reqB)
	if recB.Code == http.StatusTooManyRequests {
		t.Fatal("distinct client IP via trusted loopback proxy must have an independent rate-limit bucket")
	}
	if recB.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Fatal("missing X-Content-Type-Options: nosniff security header")
	}
	if recB.Header().Get("X-Request-ID") == "" {
		t.Fatal("missing X-Request-ID correlation header")
	}

	// 4. Phase 15 Audit Fix #4: Untrusted direct client spoofing X-Forwarded-For MUST still be rate-limited (429)
	spoofReq := httptest.NewRequest(http.MethodPost, "/v1/auth/login", bytes.NewBufferString(`{"email":"a@b.com","password":"x"}`))
	spoofReq.RemoteAddr = "198.51.100.10:12345" // already exhausted above
	spoofReq.Header.Set("X-Forwarded-For", "198.51.100.99")
	spoofRec := httptest.NewRecorder()
	srv.ServeHTTP(spoofRec, spoofReq)
	if spoofRec.Code != http.StatusTooManyRequests {
		t.Fatalf("spoofed X-Forwarded-For from untrusted remote addr must still return 429, got %d", spoofRec.Code)
	}
}

func TestAdminPaymentRejectionAndDoubleDecisionConflict(t *testing.T) {
	srv, svc, store, jwtMgr := newTestEnv(t, false)
	tenantID := uuid.New()
	store.seedWallet(tenantID, 25)
	owner := domain.Principal{UserID: uuid.New(), TenantID: tenantID, Role: domain.RoleOwner}
	admin := domain.Principal{UserID: uuid.New(), TenantID: tenantID, Role: domain.RoleOwner, IsPlatformAdmin: true}
	adminTok, _ := jwtMgr.Sign(admin)

	sub, _, err := svc.SubmitLocalPayment(context.Background(), owner, domain.PaymentSubmission{
		SubscriptionID: uuid.New(),
		PaymentMethod:  "wavepay",
		AmountMinor:    65000,
		Currency:       "MMK",
		SlipObjectKey:  "slips/fake.jpg",
		GrantCredits:   450,
	}, "pay-reject-1")
	if err != nil {
		t.Fatalf("SubmitLocalPayment: %v", err)
	}

	// 1. Admin rejects fraudulent slip -> balance MUST remain 25
	rejReq := httptest.NewRequest(http.MethodPost, "/v1/admin/payments/"+sub.ID.String()+"/decision", bytes.NewBufferString(`{"approve":false,"note":"unmatched slip"}`))
	rejReq.Header.Set("Authorization", "Bearer "+adminTok)
	rejRec := httptest.NewRecorder()
	srv.ServeHTTP(rejRec, rejReq)
	if rejRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on rejection, got %d: %s", rejRec.Code, rejRec.Body.String())
	}
	w, _, _ := store.GetWallet(context.Background(), tenantID)
	if w.BalanceCredits != 25 {
		t.Fatalf("rejected payment must grant 0 credits; got %d", w.BalanceCredits)
	}

	// 2. Attempting to approve an already-decided slip MUST fail with 409 Conflict
	dupReq := httptest.NewRequest(http.MethodPost, "/v1/admin/payments/"+sub.ID.String()+"/decision", bytes.NewBufferString(`{"approve":true,"note":"retry"}`))
	dupReq.Header.Set("Authorization", "Bearer "+adminTok)
	dupRec := httptest.NewRecorder()
	srv.ServeHTTP(dupRec, dupReq)
	if dupRec.Code != http.StatusConflict {
		t.Fatalf("re-deciding payment must return 409 Conflict, got %d", dupRec.Code)
	}
}

func TestMetricsEndpointAndRedisRateLimiterFallback(t *testing.T) {
	srv, _, _, _ := newTestEnv(t, false)
	srv.WithMetricsToken("secret-metrics-tok")
	// Unreachable Redis port falls back cleanly to local limiter without crashing
	srv.WithRateLimitBackend(NewRedisRateLimiter("redis://127.0.0.1:1", 2, time.Minute))

	// 1. /metrics without token -> 401
	reqUnauth := httptest.NewRequest(http.MethodGet, "/metrics", nil)
	recUnauth := httptest.NewRecorder()
	srv.ServeHTTP(recUnauth, reqUnauth)
	if recUnauth.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 on protected /metrics, got %d", recUnauth.Code)
	}

	// 2. /metrics with valid bearer token -> 200 Prometheus text format
	reqAuth := httptest.NewRequest(http.MethodGet, "/metrics", nil)
	reqAuth.Header.Set("Authorization", "Bearer secret-metrics-tok")
	recAuth := httptest.NewRecorder()
	srv.ServeHTTP(recAuth, reqAuth)
	if recAuth.Code != http.StatusOK {
		t.Fatalf("expected 200 on /metrics, got %d", recAuth.Code)
	}
	body := recAuth.Body.String()
	for _, metric := range []string{"recap_http_requests_total", "recap_http_rate_limited_total", "recap_jobs_created_total"} {
		if !bytes.Contains([]byte(body), []byte(metric)) {
			t.Fatalf("missing Prometheus metric %q in /metrics output", metric)
		}
	}

	// 3. RedisRateLimiter gracefully enforces local fallback when Redis is down
	rl := NewRedisRateLimiter("redis://127.0.0.1:1", 2, time.Minute)
	if !rl.Allow("ip-fallback") || !rl.Allow("ip-fallback") {
		t.Fatal("first 2 requests must pass local fallback")
	}
	if rl.Allow("ip-fallback") {
		t.Fatal("3rd request must be rejected by local fallback")
	}
}
