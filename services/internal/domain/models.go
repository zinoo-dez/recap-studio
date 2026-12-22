package domain

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"
)

var (
	ErrUnauthorized        = errors.New("unauthorized")
	ErrForbidden           = errors.New("forbidden")
	ErrNotFound            = errors.New("not found")
	ErrInsufficientCredits = errors.New("insufficient credits")
	ErrConflict            = errors.New("conflict")
	ErrInvalidInput        = errors.New("invalid input")
)

type Role string

const (
	RoleOwner  Role = "owner"
	RoleEditor Role = "editor"
	RoleViewer Role = "viewer"
)

type IngestMode string

const (
	IngestModeSRTAudio    IngestMode = "srt_audio"
	IngestModeVisualProxy IngestMode = "visual_proxy"
)

type JobStatus string

const (
	JobStatusQueued       JobStatus = "queued"
	JobStatusAnalyzing    JobStatus = "analyzing"
	JobStatusSynthesizing JobStatus = "synthesizing"
	JobStatusCompleted    JobStatus = "completed"
	JobStatusFailed       JobStatus = "failed"
)

type LedgerEntryType string

const (
	LedgerPlanGrant   LedgerEntryType = "plan_grant"
	LedgerTopUp       LedgerEntryType = "topup"
	LedgerJobReserve  LedgerEntryType = "job_reserve"
	LedgerJobSettle   LedgerEntryType = "job_settle"
	LedgerJobRefund   LedgerEntryType = "job_refund"
	LedgerAdminAdjust LedgerEntryType = "admin_adjust"
)

type Principal struct {
	UserID          uuid.UUID
	TenantID        uuid.UUID
	Role            Role
	IsPlatformAdmin bool
}

type UserAccount struct {
	ID              uuid.UUID
	EmailEnc        []byte
	EmailBidx       []byte
	PasswordHash    string
	DisplayName     string
	Locale          string
	IsPlatformAdmin bool
	DefaultTenantID uuid.UUID
	DefaultRole     Role
}

type UserSession struct {
	ID               uuid.UUID
	UserID           uuid.UUID
	TenantID         uuid.UUID
	DeviceID         string
	Platform         string
	RefreshTokenHash []byte
	ExpiresAt        time.Time
}

type AuthTokens struct {
	AccessToken  string    `json:"access_token"`
	RefreshToken string    `json:"refresh_token"`
	ExpiresInSec int       `json:"expires_in_seconds"`
	UserID       uuid.UUID `json:"user_id"`
	TenantID     uuid.UUID `json:"tenant_id"`
	Role         Role      `json:"role"`
}

type RecapProject struct {
	ID                 uuid.UUID `json:"id"`
	TenantID           uuid.UUID `json:"tenant_id"`
	CreatedByUserID    uuid.UUID `json:"created_by_user_id"`
	Title              string    `json:"title"`
	SourceFilenameHash string    `json:"source_filename_hash"`
	SourceDurationMS   int64     `json:"source_duration_ms"`
	SourceWidth        int       `json:"source_width"`
	SourceHeight       int       `json:"source_height"`
	TargetAspectRatio  string    `json:"target_aspect_ratio"`
	Language           string    `json:"language"`
	StylePreset        string    `json:"style_preset"`
	CopyrightMaxClipMS int       `json:"copyright_max_clip_ms"`
	CreatedAt          time.Time `json:"created_at"`
	UpdatedAt          time.Time `json:"updated_at"`
}

type RecapSegment struct {
	ID            uuid.UUID `json:"id"`
	TenantID      uuid.UUID `json:"tenant_id"`
	JobID         uuid.UUID `json:"job_id"`
	SequenceIndex uint32    `json:"sequence_index"`
	SourceStartMS int64     `json:"source_start_ms"`
	SourceEndMS   int64     `json:"source_end_ms"`
	NarrationText string    `json:"narration_text"`
	EmotionTone   string    `json:"emotion_tone"`
	TTSAudioKey   string    `json:"tts_audio_key"`
	TTSDurationMS int64     `json:"tts_duration_ms"`
	Version       int       `json:"version"`
}

type CreditWallet struct {
	TenantID        uuid.UUID `json:"tenant_id"`
	BalanceCredits  int64     `json:"balance_credits"`
	ReservedCredits int64     `json:"reserved_credits"`
	Version         int64     `json:"version"`
	UpdatedAt       time.Time `json:"updated_at"`
}

type CreditLedgerEntry struct {
	ID             int64           `json:"id"`
	TenantID       uuid.UUID       `json:"tenant_id"`
	EntryType      LedgerEntryType `json:"entry_type"`
	DeltaCredits   int64           `json:"delta_credits"`
	BalanceAfter   int64           `json:"balance_after"`
	ReferenceType  string          `json:"reference_type"`
	ReferenceID    uuid.UUID       `json:"reference_id"`
	IdempotencyKey string          `json:"idempotency_key"`
	CreatedBy      *uuid.UUID      `json:"created_by,omitempty"`
	CreatedAt      time.Time       `json:"created_at"`
}

type RecapJob struct {
	ID               uuid.UUID  `json:"id"`
	TenantID         uuid.UUID  `json:"tenant_id"`
	ProjectID        uuid.UUID  `json:"project_id"`
	CreatedByUserID  uuid.UUID  `json:"created_by_user_id"`
	IngestMode       IngestMode `json:"ingest_mode"`
	ProxyObjectKey   string     `json:"proxy_object_key"`
	BundleObjectKey  string     `json:"bundle_object_key,omitempty"`
	Language         string     `json:"language"`
	StylePreset      string     `json:"style_preset"`
	SourceDurationMS int64      `json:"source_duration_ms"`
	Status           JobStatus  `json:"status"`
	ProgressPct      int        `json:"progress_pct"`
	EstimatedCredits int64      `json:"estimated_credits"`
	SettledCredits   *int64     `json:"settled_credits,omitempty"`
	GeminiInputToks  int64      `json:"gemini_input_tokens"`
	GeminiOutputToks int64      `json:"gemini_output_tokens"`
	TTSCharacters    int64      `json:"tts_characters"`
	ErrorCode        string     `json:"error_code,omitempty"`
	ErrorMessage     string     `json:"error_message,omitempty"`
	MediaPurgedAt    *time.Time `json:"media_purged_at,omitempty"`
	CreatedAt        time.Time  `json:"created_at"`
	UpdatedAt        time.Time  `json:"updated_at"`
}

type GeminiEdlDocument struct {
	SchemaVersion         string             `json:"schema_version"`
	Language              string             `json:"language"`
	Title                 string             `json:"title"`
	TotalSourceDurationMS int64              `json:"total_source_duration_ms"`
	Segments              []GeminiEdlSegment `json:"segments"`
}

type GeminiEdlSegment struct {
	SequenceIndex uint32 `json:"sequence_index"`
	SourceStartMS int64  `json:"source_start_ms"`
	SourceEndMS   int64  `json:"source_end_ms"`
	NarrationText string `json:"narration_text"`
	EmotionTone   string `json:"emotion_tone"`
	SceneSummary  string `json:"scene_summary"`
}

type TTSSegmentResult struct {
	SequenceIndex uint32 `json:"sequence_index"`
	AudioKey      string `json:"audio_key"`
	DurationMS    int64  `json:"tts_duration_ms"`
	CharCount     int64  `json:"char_count"`
}

type PaymentSubmission struct {
	ID             uuid.UUID  `json:"id"`
	TenantID       uuid.UUID  `json:"tenant_id"`
	SubscriptionID uuid.UUID  `json:"subscription_id"`
	SubmittedBy    uuid.UUID  `json:"submitted_by_user_id"`
	PaymentMethod  string     `json:"payment_method"`
	AmountMinor    int64      `json:"amount_minor"`
	Currency       string     `json:"currency"`
	SlipObjectKey  string     `json:"slip_object_key"`
	GrantCredits   int64      `json:"grant_credits"`
	Status         string     `json:"status"`
	ReviewedBy     *uuid.UUID `json:"reviewed_by_user_id,omitempty"`
	ReviewNote     string     `json:"review_note,omitempty"`
	CreatedAt      time.Time  `json:"created_at"`
	UpdatedAt      time.Time  `json:"updated_at"`
}

type AuditLog struct {
	TenantID    uuid.UUID
	ActorUserID uuid.UUID
	Action      string
	TargetType  string
	TargetID    uuid.UUID
	Reason      string
	RequestID   string
	CreatedAt   time.Time
}

type JobProgressEvent struct {
	JobID           uuid.UUID `json:"job_id"`
	TenantID        uuid.UUID `json:"tenant_id"`
	Status          JobStatus `json:"status"`
	ProgressPct     int       `json:"progress_pct"`
	BundleURL       string    `json:"bundle_url,omitempty"`
	CreditsRefunded bool      `json:"credits_refunded,omitempty"`
	ErrorMessage    string    `json:"error_message,omitempty"`
	Timestamp       time.Time `json:"timestamp"`
}

// EstimateCredits computes deterministic credit reservation based on PRD Unit Economics:
//   - SRT+Audio Fast-Path: 1 credit / 5 mins (minimum 5 credits)
//   - Visual Proxy Path:   1 credit / 2 mins (minimum 10 credits)
func EstimateCredits(mode IngestMode, sourceDurationMS int64) (int64, error) {
	if sourceDurationMS <= 0 {
		return 0, ErrInvalidInput
	}
	mins := (sourceDurationMS + 59_999) / 60_000
	switch mode {
	case IngestModeSRTAudio:
		credits := (mins + 4) / 5
		if credits < 5 {
			credits = 5
		}
		return credits, nil
	case IngestModeVisualProxy:
		credits := (mins + 1) / 2
		if credits < 10 {
			credits = 10
		}
		return credits, nil
	default:
		return 0, ErrInvalidInput
	}
}

// Store defines the atomic persistence boundary implemented by PostgreSQL (and in-memory for race tests).
type Store interface {
	Ping(ctx context.Context) error
	GetWallet(ctx context.Context, tenantID uuid.UUID) (CreditWallet, []CreditLedgerEntry, error)
	ReserveCreditsAndCreateJob(ctx context.Context, job RecapJob, idempotencyKey string) (RecapJob, bool, error)
	GetJob(ctx context.Context, tenantID, jobID uuid.UUID) (RecapJob, error)
	UpdateJobProgress(ctx context.Context, tenantID, jobID uuid.UUID, status JobStatus, pct int) error
	CompleteJobAndSettleCredits(ctx context.Context, tenantID, jobID uuid.UUID, bundleKey string, actualCredits, inToks, outToks, ttsChars int64) (RecapJob, error)
	FailJobAndRefundCredits(ctx context.Context, tenantID, jobID uuid.UUID, errCode, errMsg string) (RecapJob, error)
	SubmitLocalPayment(ctx context.Context, sub PaymentSubmission, idempotencyKey string) (PaymentSubmission, bool, error)
	ListPendingLocalPayments(ctx context.Context, limit int) ([]PaymentSubmission, error)
	DecideLocalPayment(ctx context.Context, paymentID uuid.UUID, actorID uuid.UUID, approve bool, note, requestID string) (PaymentSubmission, error)

	// Auth & Sessions (FR-001)
	CreateUserWithWorkspace(ctx context.Context, user UserAccount, workspaceName string, freeTrialCredits int64) (UserAccount, error)
	FindUserByEmailBlindIndex(ctx context.Context, emailBidx []byte) (UserAccount, error)
	CreateSession(ctx context.Context, session UserSession) error
	RotateRefreshSession(ctx context.Context, oldHash, newHash []byte, newExpiresAt time.Time) (Principal, error)

	// Projects & Single-Segment Regeneration (FR-003..FR-006)
	CreateProject(ctx context.Context, proj RecapProject) (RecapProject, error)
	ListProjects(ctx context.Context, tenantID uuid.UUID, limit int) ([]RecapProject, error)
	ChargeSegmentRegeneration(ctx context.Context, tenantID, jobID, segmentID, actorID uuid.UUID, costCredits int64, narrationText, audioKey string, durationMS int64, idempotencyKey string) (RecapSegment, error)

	// Stripe & 24h Ephemeral Media Purge (FR-002, FR-008)
	ApplyStripeCreditGrant(ctx context.Context, tenantID uuid.UUID, eventID string, grantCredits int64) (int64, bool, error)
	MarkExpiredMediaPurged(ctx context.Context, olderThan time.Time) (int64, error)
}

type ProxySigner interface {
	PresignPut(ctx context.Context, objectKey string, contentType string, ttl time.Duration) (string, error)
	PresignGet(ctx context.Context, objectKey string, ttl time.Duration) (string, error)
}

type GeminiClient interface {
	GenerateEDL(ctx context.Context, proxyURL string, mode IngestMode, language, stylePreset string, sourceDurationMS int64) (GeminiEdlDocument, int64, int64, error)
}

type TTSClient interface {
	SynthesizeSegments(ctx context.Context, tenantID, jobID uuid.UUID, language string, segments []GeminiEdlSegment) ([]TTSSegmentResult, error)
}

type EventBroker interface {
	Publish(event JobProgressEvent)
	Subscribe(tenantID, jobID uuid.UUID) (<-chan JobProgressEvent, func())
}
