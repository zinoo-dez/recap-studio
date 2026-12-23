package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/ai"
	"github.com/recap-studio/backend/internal/domain"
	"github.com/recap-studio/backend/internal/security"
	"github.com/recap-studio/backend/internal/usecase"
)

type ctxKey string

const (
	ctxKeyPrincipal ctxKey = "principal"
	ctxKeyRequestID ctxKey = "request_id"
)

type Server struct {
	svc            *usecase.RecapService
	jwt            *security.JWTManager
	aiRouter       *ai.Router
	stripeSecret   string
	metricsToken   string
	limiter        RateLimitBackend
	metrics        *Metrics
	allowedOrigins map[string]struct{}
	mux            *http.ServeMux
}

func NewServer(svc *usecase.RecapService, jwtMgr *security.JWTManager) *Server {
	s := &Server{
		svc:            svc,
		jwt:            jwtMgr,
		aiRouter:       ai.NewRouter(nil, nil),
		limiter:        NewRateLimiter(20, 40),
		metrics:        &Metrics{},
		allowedOrigins: defaultAllowedOrigins(),
		mux:            http.NewServeMux(),
	}
	s.routes()
	return s
}

func (s *Server) WithStripeWebhookSecret(secret string) *Server {
	s.stripeSecret = secret
	return s
}

func (s *Server) WithMetricsToken(token string) *Server {
	s.metricsToken = strings.TrimSpace(token)
	return s
}

func (s *Server) WithRateLimit(rps float64, burst int) *Server {
	s.limiter = NewRateLimiter(rps, burst)
	return s
}

func (s *Server) WithRateLimitBackend(backend RateLimitBackend) *Server {
	if backend != nil {
		s.limiter = backend
	}
	return s
}

func (s *Server) WithAllowedOrigins(origins []string) *Server {
	if len(origins) == 0 {
		return s
	}
	allow := make(map[string]struct{}, len(origins))
	for _, o := range origins {
		if trimmed := strings.TrimSpace(o); trimmed != "" {
			allow[trimmed] = struct{}{}
		}
	}
	s.allowedOrigins = allow
	return s
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	started := time.Now()
	s.metrics.RequestsTotal.Add(1)
	defer func() {
		s.metrics.RequestDurationMs.Add(time.Since(started).Milliseconds())
	}()

	reqID := strings.TrimSpace(r.Header.Get("X-Request-ID"))
	if reqID == "" {
		reqID = uuid.NewString()
	}
	w.Header().Set("X-Request-ID", reqID)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	ctx := context.WithValue(r.Context(), ctxKeyRequestID, reqID)

	// Strict CORS allowlist (never wildcard `*` with Authorization headers)
	if origin := strings.TrimSpace(r.Header.Get("Origin")); origin != "" {
		w.Header().Add("Vary", "Origin")
		if _, ok := s.allowedOrigins[origin]; ok {
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
			w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key, X-Request-ID")
			w.Header().Set("Access-Control-Max-Age", "600")
		}
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
	}

	// Per-IP token-bucket / Redis rate limiter on auth, uploads, payments, projects, assistant & mutating job endpoints
	if s.limiter != nil && r.Method == http.MethodPost && isRateLimitedPath(r.URL.Path) {
		if !s.limiter.Allow(clientIPKey(r) + ":" + r.URL.Path) {
			s.metrics.RateLimitedTotal.Add(1)
			w.Header().Set("Retry-After", "1")
			writeError(w, r.WithContext(ctx), http.StatusTooManyRequests, "RATE_LIMITED", "too many requests; please retry shortly")
			return
		}
	}

	if r.Method == http.MethodPost && r.URL.Path == "/v1/jobs" {
		s.metrics.JobsCreatedTotal.Add(1)
	} else if r.Method == http.MethodPost && r.URL.Path == "/v1/webhooks/stripe" {
		s.metrics.StripeWebhooksTotal.Add(1)
	}

	s.mux.ServeHTTP(w, r.WithContext(ctx))
}

func (s *Server) handleMetrics(w http.ResponseWriter, r *http.Request) {
	if s.metricsToken != "" {
		if r.Header.Get("Authorization") != "Bearer "+s.metricsToken {
			writeError(w, r, http.StatusUnauthorized, "UNAUTHORIZED", "invalid metrics bearer token")
			return
		}
	}
	s.metrics.WritePrometheus(w)
}

func (s *Server) routes() {
	s.mux.HandleFunc("GET /health/live", s.handleHealthLive)
	s.mux.HandleFunc("GET /health/ready", s.handleHealthReady)
	s.mux.HandleFunc("GET /metrics", s.handleMetrics)

	// Public Auth & Webhooks
	s.mux.HandleFunc("POST /v1/auth/register", s.handleRegister)
	s.mux.HandleFunc("POST /v1/auth/login", s.handleLogin)
	s.mux.HandleFunc("POST /v1/auth/refresh", s.handleRefresh)
	s.mux.HandleFunc("POST /v1/webhooks/stripe", s.handleStripeWebhook)

	// Authenticated Tenant Routes
	s.mux.Handle("GET /v1/workspaces/current/wallet", s.requireAuth(http.HandlerFunc(s.handleGetWallet)))
	s.mux.Handle("POST /v1/projects", s.requireAuth(http.HandlerFunc(s.handleCreateProject)))
	s.mux.Handle("GET /v1/projects", s.requireAuth(http.HandlerFunc(s.handleListProjects)))
	s.mux.Handle("POST /v1/uploads/multipart/init", s.requireAuth(http.HandlerFunc(s.handleInitUpload)))
	s.mux.Handle("POST /v1/jobs", s.requireAuth(http.HandlerFunc(s.handleCreateJob)))
	s.mux.Handle("GET /v1/jobs/{id}", s.requireAuth(http.HandlerFunc(s.handleGetJob)))
	s.mux.Handle("GET /v1/jobs/{id}/stream", s.requireAuth(http.HandlerFunc(s.handleJobStream)))
	s.mux.Handle("POST /v1/jobs/{id}/segments/{seg_id}/regenerate", s.requireAuth(http.HandlerFunc(s.handleRegenerateSegment)))
	s.mux.Handle("POST /v1/billing/local-payments", s.requireAuth(http.HandlerFunc(s.handleSubmitLocalPayment)))
	s.mux.Handle("POST /v1/assistant/chat", s.requireAuth(http.HandlerFunc(s.handleAssistantChat)))
	s.mux.Handle("GET /v1/admin/payments", s.requireAuth(http.HandlerFunc(s.handleListPendingPayments)))
	s.mux.Handle("POST /v1/admin/payments/{id}/decision", s.requireAuth(http.HandlerFunc(s.handleDecidePayment)))
}

func (s *Server) requireAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		auth := r.Header.Get("Authorization")
		if !strings.HasPrefix(auth, "Bearer ") {
			writeError(w, r, http.StatusUnauthorized, "UNAUTHORIZED", "missing bearer token")
			return
		}
		p, err := s.jwt.Verify(strings.TrimPrefix(auth, "Bearer "))
		if err != nil {
			writeError(w, r, http.StatusUnauthorized, "UNAUTHORIZED", "invalid or expired token")
			return
		}
		ctx := context.WithValue(r.Context(), ctxKeyPrincipal, p)
		next.ServeHTTP(w, r.WithContext(ctx))
	})
}

func principalFrom(ctx context.Context) domain.Principal {
	p, _ := ctx.Value(ctxKeyPrincipal).(domain.Principal)
	return p
}

func requestIDFrom(ctx context.Context) string {
	id, _ := ctx.Value(ctxKeyRequestID).(string)
	return id
}

func (s *Server) handleHealthLive(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "alive"})
}

func (s *Server) handleHealthReady(w http.ResponseWriter, r *http.Request) {
	if err := s.svc.HealthReady(r.Context()); err != nil {
		writeError(w, r, http.StatusServiceUnavailable, "NOT_READY", "dependency check failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ready"})
}

func (s *Server) handleGetWallet(w http.ResponseWriter, r *http.Request) {
	wallet, ledger, err := s.svc.GetWallet(r.Context(), principalFrom(r.Context()))
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"wallet": wallet,
		"ledger": ledger,
	})
}

func (s *Server) handleInitUpload(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Extension string `json:"extension"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	res, err := s.svc.InitProxyUpload(r.Context(), principalFrom(r.Context()), body.Extension)
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleCreateJob(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ProjectID        string            `json:"project_id"`
		IngestMode       domain.IngestMode `json:"ingest_mode"`
		ProxyObjectKey   string            `json:"proxy_object_key"`
		Language         string            `json:"language"`
		StylePreset      string            `json:"style_preset"`
		SourceDurationMS int64             `json:"source_duration_ms"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	projectID, err := uuid.Parse(body.ProjectID)
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_PROJECT_ID", "project_id must be a valid UUID")
		return
	}
	job, replayed, err := s.svc.CreateRecapJob(r.Context(), principalFrom(r.Context()), usecase.CreateJobInput{
		ProjectID:        projectID,
		IngestMode:       body.IngestMode,
		ProxyObjectKey:   body.ProxyObjectKey,
		Language:         body.Language,
		StylePreset:      body.StylePreset,
		SourceDurationMS: body.SourceDurationMS,
		IdempotencyKey:   r.Header.Get("Idempotency-Key"),
	})
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	if replayed {
		w.Header().Set("X-Idempotency-Replayed", "true")
	}
	writeJSON(w, http.StatusAccepted, map[string]any{
		"job":     job,
		"sse_url": fmt.Sprintf("/v1/jobs/%s/stream", job.ID.String()),
	})
}

func (s *Server) handleGetJob(w http.ResponseWriter, r *http.Request) {
	jobID, err := uuid.Parse(r.PathValue("id"))
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JOB_ID", "invalid job id")
		return
	}
	job, err := s.svc.GetJob(r.Context(), principalFrom(r.Context()), jobID)
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, job)
}

func (s *Server) handleJobStream(w http.ResponseWriter, r *http.Request) {
	jobID, err := uuid.Parse(r.PathValue("id"))
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JOB_ID", "invalid job id")
		return
	}
	p := principalFrom(r.Context())
	if _, err := s.svc.GetJob(r.Context(), p, jobID); err != nil {
		writeDomainError(w, r, err)
		return
	}

	flusher, ok := w.(http.Flusher)
	if !ok {
		writeError(w, r, http.StatusInternalServerError, "SSE_UNSUPPORTED", "streaming unsupported")
		return
	}

	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")
	flusher.Flush()

	ch, cancel := s.svc.SubscribeJob(p.TenantID, jobID)
	defer cancel()

	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-r.Context().Done():
			return
		case <-ticker.C:
			_, _ = fmt.Fprint(w, ": heartbeat\n\n")
			flusher.Flush()
		case ev, open := <-ch:
			if !open {
				return
			}
			b, _ := json.Marshal(ev)
			_, _ = fmt.Fprintf(w, "event: progress\ndata: %s\n\n", b)
			flusher.Flush()
			if ev.Status == domain.JobStatusCompleted || ev.Status == domain.JobStatusFailed {
				return
			}
		}
	}
}

func (s *Server) handleSubmitLocalPayment(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SubscriptionID string `json:"subscription_id"`
		PaymentMethod  string `json:"payment_method"`
		AmountMinor    int64  `json:"amount_minor"`
		Currency       string `json:"currency"`
		SlipObjectKey  string `json:"slip_object_key"`
		GrantCredits   int64  `json:"grant_credits"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	subID, err := uuid.Parse(body.SubscriptionID)
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_SUBSCRIPTION_ID", "invalid subscription_id")
		return
	}
	sub, replayed, err := s.svc.SubmitLocalPayment(r.Context(), principalFrom(r.Context()), domain.PaymentSubmission{
		SubscriptionID: subID,
		PaymentMethod:  body.PaymentMethod,
		AmountMinor:    body.AmountMinor,
		Currency:       body.Currency,
		SlipObjectKey:  body.SlipObjectKey,
		GrantCredits:   body.GrantCredits,
	}, r.Header.Get("Idempotency-Key"))
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	if replayed {
		w.Header().Set("X-Idempotency-Replayed", "true")
	}
	writeJSON(w, http.StatusCreated, sub)
}

func (s *Server) handleListPendingPayments(w http.ResponseWriter, r *http.Request) {
	list, err := s.svc.ListPendingLocalPayments(r.Context(), principalFrom(r.Context()))
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"payments": list})
}

func (s *Server) handleDecidePayment(w http.ResponseWriter, r *http.Request) {
	payID, err := uuid.Parse(r.PathValue("id"))
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_PAYMENT_ID", "invalid payment id")
		return
	}
	var body struct {
		Approve bool   `json:"approve"`
		Note    string `json:"note"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	sub, err := s.svc.DecideLocalPayment(r.Context(), principalFrom(r.Context()), payID, body.Approve, body.Note, requestIDFrom(r.Context()))
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, sub)
}

func (s *Server) handleRegister(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Email         string `json:"email"`
		Password      string `json:"password"`
		DisplayName   string `json:"display_name"`
		WorkspaceName string `json:"workspace_name"`
		Locale        string `json:"locale"`
		DeviceID      string `json:"device_id"`
		Platform      string `json:"platform"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	tokens, err := s.svc.Register(r.Context(), usecase.RegisterInput{
		Email:         body.Email,
		Password:      body.Password,
		DisplayName:   body.DisplayName,
		WorkspaceName: body.WorkspaceName,
		Locale:        body.Locale,
		DeviceID:      body.DeviceID,
		Platform:      body.Platform,
	})
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusCreated, tokens)
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Email    string `json:"email"`
		Password string `json:"password"`
		DeviceID string `json:"device_id"`
		Platform string `json:"platform"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	tokens, err := s.svc.Login(r.Context(), usecase.LoginInput{
		Email:    body.Email,
		Password: body.Password,
		DeviceID: body.DeviceID,
		Platform: body.Platform,
	})
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, tokens)
}

func (s *Server) handleRefresh(w http.ResponseWriter, r *http.Request) {
	var body struct {
		RefreshToken string `json:"refresh_token"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	tokens, err := s.svc.RefreshSession(r.Context(), body.RefreshToken)
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, tokens)
}

func (s *Server) handleCreateProject(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Title              string `json:"title"`
		SourceFilenameHash string `json:"source_filename_hash"`
		SourceDurationMS   int64  `json:"source_duration_ms"`
		SourceWidth        int    `json:"source_width"`
		SourceHeight       int    `json:"source_height"`
		TargetAspectRatio  string `json:"target_aspect_ratio"`
		Language           string `json:"language"`
		StylePreset        string `json:"style_preset"`
		CopyrightMaxClipMS int    `json:"copyright_max_clip_ms"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	proj, err := s.svc.CreateProject(r.Context(), principalFrom(r.Context()), domain.RecapProject{
		Title:              body.Title,
		SourceFilenameHash: body.SourceFilenameHash,
		SourceDurationMS:   body.SourceDurationMS,
		SourceWidth:        body.SourceWidth,
		SourceHeight:       body.SourceHeight,
		TargetAspectRatio:  body.TargetAspectRatio,
		Language:           body.Language,
		StylePreset:        body.StylePreset,
		CopyrightMaxClipMS: body.CopyrightMaxClipMS,
	})
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusCreated, proj)
}

func (s *Server) handleListProjects(w http.ResponseWriter, r *http.Request) {
	list, err := s.svc.ListProjects(r.Context(), principalFrom(r.Context()))
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"projects": list})
}

func (s *Server) handleRegenerateSegment(w http.ResponseWriter, r *http.Request) {
	jobID, err := uuid.Parse(r.PathValue("id"))
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JOB_ID", "invalid job id")
		return
	}
	segID, err := uuid.Parse(r.PathValue("seg_id"))
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_SEGMENT_ID", "invalid segment id")
		return
	}
	var body struct {
		SequenceIndex uint32 `json:"sequence_index"`
		NarrationText string `json:"narration_text"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", err.Error())
		return
	}
	seg, audioURL, err := s.svc.RegenerateSegmentTTS(
		r.Context(), principalFrom(r.Context()), jobID, segID,
		body.SequenceIndex, body.NarrationText, r.Header.Get("Idempotency-Key"),
	)
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"segment":   seg,
		"audio_url": audioURL,
	})
}

func (s *Server) handleStripeWebhook(w http.ResponseWriter, r *http.Request) {
	payload, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "READ_ERROR", "failed to read webhook body")
		return
	}
	sig := r.Header.Get("Stripe-Signature")
	if !security.VerifyStripeSignature(payload, sig, s.stripeSecret, time.Now().UTC()) {
		writeError(w, r, http.StatusUnauthorized, "INVALID_SIGNATURE", "invalid stripe signature")
		return
	}
	var event struct {
		ID   string `json:"id"`
		Type string `json:"type"`
		Data struct {
			Object struct {
				Metadata struct {
					TenantID     string `json:"tenant_id"`
					GrantCredits int64  `json:"grant_credits,string"`
				} `json:"metadata"`
			} `json:"object"`
		} `json:"data"`
	}
	if err := json.Unmarshal(payload, &event); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", "malformed stripe event")
		return
	}
	if event.Type != "checkout.session.completed" && event.Type != "invoice.paid" {
		writeJSON(w, http.StatusOK, map[string]string{"status": "ignored"})
		return
	}
	tenantID, err := uuid.Parse(event.Data.Object.Metadata.TenantID)
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_TENANT_ID", "missing tenant_id metadata")
		return
	}
	newBalance, replayed, err := s.svc.ApplyStripeCreditGrant(r.Context(), tenantID, event.ID, event.Data.Object.Metadata.GrantCredits)
	if err != nil {
		writeDomainError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"status":          "credited",
		"replayed":        replayed,
		"balance_credits": newBalance,
	})
}

func decodeJSON(r *http.Request, dst any) error {
	dec := json.NewDecoder(http.MaxBytesReader(nil, r.Body, 1<<20))
	dec.DisallowUnknownFields()
	return dec.Decode(dst)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, r *http.Request, status int, code, msg string) {
	writeJSON(w, status, map[string]string{
		"code":       code,
		"message":    msg,
		"request_id": requestIDFrom(r.Context()),
	})
}

func writeDomainError(w http.ResponseWriter, r *http.Request, err error) {
	switch {
	case errors.Is(err, domain.ErrUnauthorized):
		writeError(w, r, http.StatusUnauthorized, "UNAUTHORIZED", err.Error())
	case errors.Is(err, domain.ErrForbidden):
		writeError(w, r, http.StatusForbidden, "FORBIDDEN", err.Error())
	case errors.Is(err, domain.ErrNotFound):
		writeError(w, r, http.StatusNotFound, "NOT_FOUND", err.Error())
	case errors.Is(err, domain.ErrInsufficientCredits):
		writeError(w, r, http.StatusPaymentRequired, "INSUFFICIENT_CREDITS", err.Error())
	case errors.Is(err, domain.ErrConflict):
		writeError(w, r, http.StatusConflict, "CONFLICT", err.Error())
	case errors.Is(err, domain.ErrInvalidInput):
		writeError(w, r, http.StatusBadRequest, "INVALID_INPUT", err.Error())
	default:
		writeError(w, r, http.StatusInternalServerError, "INTERNAL_ERROR", "internal server error")
	}
}

func (s *Server) WithAIRouter(router *ai.Router) *Server {
	if router != nil {
		s.aiRouter = router
	}
	return s
}

func isRateLimitedPath(path string) bool {
	return strings.HasPrefix(path, "/v1/auth/") ||
		path == "/v1/jobs" ||
		path == "/v1/uploads/multipart/init" ||
		path == "/v1/billing/local-payments" ||
		path == "/v1/projects" ||
		path == "/v1/assistant/chat" ||
		strings.HasSuffix(path, "/regenerate")
}

func (s *Server) handleAssistantChat(w http.ResponseWriter, r *http.Request) {
	p := principalFrom(r.Context())
	var body struct {
		Message string `json:"message"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&body); err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_JSON", "malformed request body")
		return
	}
	resp, err := s.aiRouter.Chat(r.Context(), p, body.Message)
	if err != nil {
		writeError(w, r, http.StatusBadRequest, "INVALID_INPUT", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, resp)
}
