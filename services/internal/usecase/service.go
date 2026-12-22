package usecase

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/domain"
	"github.com/recap-studio/backend/internal/security"
)

const (
	freeTrialCredits     int64 = 30
	segmentRegenCredits  int64 = 1
	refreshSessionWindow       = 30 * 24 * time.Hour
)

type RecapService struct {
	store  domain.Store
	signer domain.ProxySigner
	gemini domain.GeminiClient
	tts    domain.TTSClient
	broker domain.EventBroker
	pii    *security.PIICrypto
	jwt    *security.JWTManager
}

func NewRecapService(
	store domain.Store,
	signer domain.ProxySigner,
	gemini domain.GeminiClient,
	tts domain.TTSClient,
	broker domain.EventBroker,
) *RecapService {
	return &RecapService{
		store:  store,
		signer: signer,
		gemini: gemini,
		tts:    tts,
		broker: broker,
	}
}

func (s *RecapService) WithAuth(pii *security.PIICrypto, jwtMgr *security.JWTManager) *RecapService {
	s.pii = pii
	s.jwt = jwtMgr
	return s
}

type RegisterInput struct {
	Email         string
	Password      string
	DisplayName   string
	WorkspaceName string
	Locale        string
	DeviceID      string
	Platform      string
}

func (s *RecapService) Register(ctx context.Context, in RegisterInput) (domain.AuthTokens, error) {
	if s.pii == nil || s.jwt == nil {
		return domain.AuthTokens{}, fmt.Errorf("%w: auth services not configured", domain.ErrUnauthorized)
	}
	email := strings.ToLower(strings.TrimSpace(in.Email))
	if !strings.Contains(email, "@") || strings.TrimSpace(in.DisplayName) == "" {
		return domain.AuthTokens{}, fmt.Errorf("%w: valid email and display_name required", domain.ErrInvalidInput)
	}
	passHash, err := security.HashPassword(in.Password)
	if err != nil {
		return domain.AuthTokens{}, err
	}
	emailEnc, err := s.pii.Encrypt(email)
	if err != nil {
		return domain.AuthTokens{}, err
	}
	emailBidx := s.pii.BlindIndex(email)

	locale := in.Locale
	if locale != "en" {
		locale = "my"
	}
	wsName := strings.TrimSpace(in.WorkspaceName)
	if wsName == "" {
		wsName = in.DisplayName + "'s Studio"
	}

	user := domain.UserAccount{
		ID:              uuid.New(),
		EmailEnc:        emailEnc,
		EmailBidx:       emailBidx,
		PasswordHash:    passHash,
		DisplayName:     strings.TrimSpace(in.DisplayName),
		Locale:          locale,
		DefaultTenantID: uuid.New(),
		DefaultRole:     domain.RoleOwner,
	}
	created, err := s.store.CreateUserWithWorkspace(ctx, user, wsName, freeTrialCredits)
	if err != nil {
		return domain.AuthTokens{}, err
	}
	return s.issueSessionTokens(ctx, domain.Principal{
		UserID:          created.ID,
		TenantID:        created.DefaultTenantID,
		Role:            created.DefaultRole,
		IsPlatformAdmin: created.IsPlatformAdmin,
	}, in.DeviceID, in.Platform)
}

type LoginInput struct {
	Email    string
	Password string
	DeviceID string
	Platform string
}

func (s *RecapService) Login(ctx context.Context, in LoginInput) (domain.AuthTokens, error) {
	if s.pii == nil || s.jwt == nil {
		return domain.AuthTokens{}, domain.ErrUnauthorized
	}
	bidx := s.pii.BlindIndex(in.Email)
	user, err := s.store.FindUserByEmailBlindIndex(ctx, bidx)
	if err != nil {
		return domain.AuthTokens{}, domain.ErrUnauthorized
	}
	if !security.VerifyPassword(in.Password, user.PasswordHash) {
		return domain.AuthTokens{}, domain.ErrUnauthorized
	}
	return s.issueSessionTokens(ctx, domain.Principal{
		UserID:          user.ID,
		TenantID:        user.DefaultTenantID,
		Role:            user.DefaultRole,
		IsPlatformAdmin: user.IsPlatformAdmin,
	}, in.DeviceID, in.Platform)
}

func (s *RecapService) RefreshSession(ctx context.Context, rawRefreshToken string) (domain.AuthTokens, error) {
	if s.jwt == nil || strings.TrimSpace(rawRefreshToken) == "" {
		return domain.AuthTokens{}, domain.ErrUnauthorized
	}
	oldHash := security.HashRefreshToken(rawRefreshToken)
	newRaw, newHash, err := security.GenerateRefreshToken()
	if err != nil {
		return domain.AuthTokens{}, err
	}
	principal, err := s.store.RotateRefreshSession(ctx, oldHash, newHash, time.Now().UTC().Add(refreshSessionWindow))
	if err != nil {
		return domain.AuthTokens{}, domain.ErrUnauthorized
	}
	access, err := s.jwt.Sign(principal)
	if err != nil {
		return domain.AuthTokens{}, err
	}
	return domain.AuthTokens{
		AccessToken:  access,
		RefreshToken: newRaw,
		ExpiresInSec: 900,
		UserID:       principal.UserID,
		TenantID:     principal.TenantID,
		Role:         principal.Role,
	}, nil
}

func (s *RecapService) issueSessionTokens(ctx context.Context, p domain.Principal, deviceID, platform string) (domain.AuthTokens, error) {
	access, err := s.jwt.Sign(p)
	if err != nil {
		return domain.AuthTokens{}, err
	}
	rawRefresh, refreshHash, err := security.GenerateRefreshToken()
	if err != nil {
		return domain.AuthTokens{}, err
	}
	if strings.TrimSpace(deviceID) == "" {
		deviceID = "unknown-device"
	}
	switch platform {
	case "android", "ios", "macos", "windows", "linux":
	default:
		platform = "macos"
	}
	if err := s.store.CreateSession(ctx, domain.UserSession{
		ID:               uuid.New(),
		UserID:           p.UserID,
		TenantID:         p.TenantID,
		DeviceID:         deviceID,
		Platform:         platform,
		RefreshTokenHash: refreshHash,
		ExpiresAt:        time.Now().UTC().Add(refreshSessionWindow),
	}); err != nil {
		return domain.AuthTokens{}, err
	}
	return domain.AuthTokens{
		AccessToken:  access,
		RefreshToken: rawRefresh,
		ExpiresInSec: 900,
		UserID:       p.UserID,
		TenantID:     p.TenantID,
		Role:         p.Role,
	}, nil
}

func (s *RecapService) CreateProject(ctx context.Context, p domain.Principal, proj domain.RecapProject) (domain.RecapProject, error) {
	if p.Role == domain.RoleViewer {
		return domain.RecapProject{}, domain.ErrForbidden
	}
	if strings.TrimSpace(proj.Title) == "" || proj.SourceDurationMS <= 0 || proj.SourceWidth <= 0 || proj.SourceHeight <= 0 {
		return domain.RecapProject{}, domain.ErrInvalidInput
	}
	if proj.TargetAspectRatio != "16:9" && proj.TargetAspectRatio != "9:16" {
		proj.TargetAspectRatio = "16:9"
	}
	if proj.Language != "en" {
		proj.Language = "my"
	}
	if proj.StylePreset == "" {
		proj.StylePreset = "dramatic_my"
	}
	if proj.CopyrightMaxClipMS < 1500 || proj.CopyrightMaxClipMS > 10000 {
		proj.CopyrightMaxClipMS = 4000
	}
	if len(proj.SourceFilenameHash) != 64 {
		proj.SourceFilenameHash = strings.Repeat("0", 64)
	}
	now := time.Now().UTC()
	proj.ID = uuid.New()
	proj.TenantID = p.TenantID
	proj.CreatedByUserID = p.UserID
	proj.CreatedAt = now
	proj.UpdatedAt = now
	return s.store.CreateProject(ctx, proj)
}

func (s *RecapService) ListProjects(ctx context.Context, p domain.Principal) ([]domain.RecapProject, error) {
	return s.store.ListProjects(ctx, p.TenantID, 50)
}

func (s *RecapService) RegenerateSegmentTTS(
	ctx context.Context,
	p domain.Principal,
	jobID, segmentID uuid.UUID,
	sequenceIndex uint32,
	narrationText, idempotencyKey string,
) (domain.RecapSegment, string, error) {
	if p.Role == domain.RoleViewer {
		return domain.RecapSegment{}, "", domain.ErrForbidden
	}
	if strings.TrimSpace(narrationText) == "" || strings.TrimSpace(idempotencyKey) == "" {
		return domain.RecapSegment{}, "", domain.ErrInvalidInput
	}
	job, err := s.store.GetJob(ctx, p.TenantID, jobID)
	if err != nil {
		return domain.RecapSegment{}, "", err
	}
	ttsRes, err := s.tts.SynthesizeSegments(ctx, p.TenantID, jobID, job.Language, []domain.GeminiEdlSegment{
		{SequenceIndex: sequenceIndex, NarrationText: narrationText},
	})
	if err != nil || len(ttsRes) == 0 {
		return domain.RecapSegment{}, "", fmt.Errorf("tts synthesis failed: %w", err)
	}
	seg, err := s.store.ChargeSegmentRegeneration(
		ctx, p.TenantID, jobID, segmentID, p.UserID,
		segmentRegenCredits, narrationText, ttsRes[0].AudioKey, ttsRes[0].DurationMS, idempotencyKey,
	)
	if err != nil {
		return domain.RecapSegment{}, "", err
	}
	audioURL, _ := s.signer.PresignGet(ctx, seg.TTSAudioKey, 60*time.Minute)
	return seg, audioURL, nil
}

func (s *RecapService) ApplyStripeCreditGrant(ctx context.Context, tenantID uuid.UUID, eventID string, grantCredits int64) (int64, bool, error) {
	if grantCredits <= 0 || strings.TrimSpace(eventID) == "" {
		return 0, false, domain.ErrInvalidInput
	}
	return s.store.ApplyStripeCreditGrant(ctx, tenantID, eventID, grantCredits)
}

func (s *RecapService) PurgeExpiredMedia(ctx context.Context) (int64, error) {
	return s.store.MarkExpiredMediaPurged(ctx, time.Now().UTC().Add(-24*time.Hour))
}

func (s *RecapService) HealthReady(ctx context.Context) error {
	return s.store.Ping(ctx)
}

func (s *RecapService) GetWallet(ctx context.Context, p domain.Principal) (domain.CreditWallet, []domain.CreditLedgerEntry, error) {
	return s.store.GetWallet(ctx, p.TenantID)
}

type InitUploadResult struct {
	ObjectKey string `json:"object_key"`
	PutURL    string `json:"put_url"`
	ExpiresIn int    `json:"expires_in_seconds"`
}

func (s *RecapService) InitProxyUpload(ctx context.Context, p domain.Principal, ext string) (InitUploadResult, error) {
	if p.Role == domain.RoleViewer {
		return InitUploadResult{}, domain.ErrForbidden
	}
	cleanExt := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(ext), "."))
	switch cleanExt {
	case "aac", "m4a", "mp4", "opus", "srt":
	default:
		return InitUploadResult{}, fmt.Errorf("%w: unsupported proxy extension", domain.ErrInvalidInput)
	}
	uploadID := uuid.New()
	key := fmt.Sprintf("tenants/%s/proxies/%s.%s", p.TenantID.String(), uploadID.String(), cleanExt)
	ttl := 15 * time.Minute
	url, err := s.signer.PresignPut(ctx, key, "application/octet-stream", ttl)
	if err != nil {
		return InitUploadResult{}, err
	}
	return InitUploadResult{
		ObjectKey: key,
		PutURL:    url,
		ExpiresIn: int(ttl.Seconds()),
	}, nil
}

type CreateJobInput struct {
	ProjectID        uuid.UUID
	IngestMode       domain.IngestMode
	ProxyObjectKey   string
	Language         string
	StylePreset      string
	SourceDurationMS int64
	IdempotencyKey   string
}

func (s *RecapService) CreateRecapJob(ctx context.Context, p domain.Principal, in CreateJobInput) (domain.RecapJob, bool, error) {
	if p.Role == domain.RoleViewer {
		return domain.RecapJob{}, false, domain.ErrForbidden
	}
	if strings.TrimSpace(in.IdempotencyKey) == "" {
		return domain.RecapJob{}, false, fmt.Errorf("%w: Idempotency-Key required", domain.ErrInvalidInput)
	}
	expectedPrefix := fmt.Sprintf("tenants/%s/proxies/", p.TenantID.String())
	if !strings.HasPrefix(in.ProxyObjectKey, expectedPrefix) || strings.Contains(in.ProxyObjectKey, "..") {
		return domain.RecapJob{}, false, fmt.Errorf("%w: invalid proxy_object_key scope", domain.ErrForbidden)
	}
	estCredits, err := domain.EstimateCredits(in.IngestMode, in.SourceDurationMS)
	if err != nil {
		return domain.RecapJob{}, false, err
	}
	if in.Language != "my" && in.Language != "en" {
		in.Language = "my"
	}
	if strings.TrimSpace(in.StylePreset) == "" {
		in.StylePreset = "dramatic_my"
	}
	now := time.Now().UTC()
	job := domain.RecapJob{
		ID:               uuid.New(),
		TenantID:         p.TenantID,
		ProjectID:        in.ProjectID,
		CreatedByUserID:  p.UserID,
		IngestMode:       in.IngestMode,
		ProxyObjectKey:   in.ProxyObjectKey,
		Language:         in.Language,
		StylePreset:      in.StylePreset,
		SourceDurationMS: in.SourceDurationMS,
		Status:           domain.JobStatusQueued,
		ProgressPct:      5,
		EstimatedCredits: estCredits,
		CreatedAt:        now,
		UpdatedAt:        now,
	}
	return s.store.ReserveCreditsAndCreateJob(ctx, job, in.IdempotencyKey)
}

func (s *RecapService) GetJob(ctx context.Context, p domain.Principal, jobID uuid.UUID) (domain.RecapJob, error) {
	return s.store.GetJob(ctx, p.TenantID, jobID)
}

// ProcessRecapJob executes the durable AI pipeline (Gemini EDL + TTS), settling exact credits on
// success or auto-refunding 100% of reserved credits on permanent failure.
func (s *RecapService) ProcessRecapJob(ctx context.Context, tenantID, jobID uuid.UUID) (domain.RecapJob, error) {
	job, err := s.store.GetJob(ctx, tenantID, jobID)
	if err != nil {
		return domain.RecapJob{}, err
	}

	s.emitProgress(tenantID, jobID, domain.JobStatusAnalyzing, 25, "", false, "")
	_ = s.store.UpdateJobProgress(ctx, tenantID, jobID, domain.JobStatusAnalyzing, 25)

	proxyURL, err := s.signer.PresignGet(ctx, job.ProxyObjectKey, 30*time.Minute)
	if err != nil {
		return s.failAndRefund(ctx, tenantID, jobID, "R2_SIGN_ERROR", err.Error())
	}

	edl, inToks, outToks, err := s.gemini.GenerateEDL(ctx, proxyURL, job.IngestMode, job.Language, job.StylePreset, job.SourceDurationMS)
	if err != nil {
		return s.failAndRefund(ctx, tenantID, jobID, "GEMINI_ERROR", err.Error())
	}
	if len(edl.Segments) == 0 {
		return s.failAndRefund(ctx, tenantID, jobID, "EMPTY_EDL", "gemini returned zero segments")
	}

	s.emitProgress(tenantID, jobID, domain.JobStatusSynthesizing, 65, "", false, "")
	_ = s.store.UpdateJobProgress(ctx, tenantID, jobID, domain.JobStatusSynthesizing, 65)

	ttsResults, err := s.tts.SynthesizeSegments(ctx, tenantID, jobID, job.Language, edl.Segments)
	if err != nil {
		return s.failAndRefund(ctx, tenantID, jobID, "TTS_ERROR", err.Error())
	}

	var totalChars int64
	for _, r := range ttsResults {
		totalChars += r.CharCount
	}
	actualCredits := job.EstimatedCredits
	if ttsCredits := (totalChars + 999) / 1000; ttsCredits > 0 && actualCredits > 1 {
		// Never exceed reserved credits on settlement; refund any unused delta.
		settled := min(job.EstimatedCredits, max(1, job.EstimatedCredits-1+min(1, ttsCredits)))
		actualCredits = settled
	}

	bundleKey := fmt.Sprintf("tenants/%s/bundles/%s.json", tenantID.String(), jobID.String())
	completed, err := s.store.CompleteJobAndSettleCredits(ctx, tenantID, jobID, bundleKey, actualCredits, inToks, outToks, totalChars)
	if err != nil {
		return domain.RecapJob{}, err
	}

	bundleURL, _ := s.signer.PresignGet(ctx, bundleKey, 60*time.Minute)
	s.emitProgress(tenantID, jobID, domain.JobStatusCompleted, 100, bundleURL, false, "")
	return completed, nil
}

func (s *RecapService) failAndRefund(ctx context.Context, tenantID, jobID uuid.UUID, code, msg string) (domain.RecapJob, error) {
	failed, err := s.store.FailJobAndRefundCredits(ctx, tenantID, jobID, code, msg)
	if err != nil {
		return domain.RecapJob{}, err
	}
	s.emitProgress(tenantID, jobID, domain.JobStatusFailed, 100, "", true, msg)
	return failed, nil
}

func (s *RecapService) SubmitLocalPayment(ctx context.Context, p domain.Principal, sub domain.PaymentSubmission, idempotencyKey string) (domain.PaymentSubmission, bool, error) {
	if p.Role != domain.RoleOwner {
		return domain.PaymentSubmission{}, false, domain.ErrForbidden
	}
	if strings.TrimSpace(idempotencyKey) == "" || sub.AmountMinor <= 0 || sub.GrantCredits <= 0 {
		return domain.PaymentSubmission{}, false, domain.ErrInvalidInput
	}
	sub.ID = uuid.New()
	sub.TenantID = p.TenantID
	sub.SubmittedBy = p.UserID
	sub.Status = "pending_verification"
	now := time.Now().UTC()
	sub.CreatedAt = now
	sub.UpdatedAt = now
	return s.store.SubmitLocalPayment(ctx, sub, idempotencyKey)
}

func (s *RecapService) ListPendingLocalPayments(ctx context.Context, p domain.Principal) ([]domain.PaymentSubmission, error) {
	if !p.IsPlatformAdmin {
		return nil, domain.ErrForbidden
	}
	return s.store.ListPendingLocalPayments(ctx, 50)
}

func (s *RecapService) DecideLocalPayment(ctx context.Context, p domain.Principal, paymentID uuid.UUID, approve bool, note, requestID string) (domain.PaymentSubmission, error) {
	if !p.IsPlatformAdmin {
		return domain.PaymentSubmission{}, domain.ErrForbidden
	}
	return s.store.DecideLocalPayment(ctx, paymentID, p.UserID, approve, note, requestID)
}

func (s *RecapService) SubscribeJob(tenantID, jobID uuid.UUID) (<-chan domain.JobProgressEvent, func()) {
	return s.broker.Subscribe(tenantID, jobID)
}

func (s *RecapService) emitProgress(tenantID, jobID uuid.UUID, status domain.JobStatus, pct int, bundleURL string, refunded bool, errMsg string) {
	if s.broker == nil {
		return
	}
	s.broker.Publish(domain.JobProgressEvent{
		JobID:           jobID,
		TenantID:        tenantID,
		Status:          status,
		ProgressPct:     pct,
		BundleURL:       bundleURL,
		CreditsRefunded: refunded,
		ErrorMessage:    errMsg,
		Timestamp:       time.Now().UTC(),
	})
}
