package httpapi

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/domain"
	"github.com/recap-studio/backend/internal/security"
)

func TestAssistantChatAuthAndExpandedRateLimitCoverage(t *testing.T) {
	jwtMgr, err := security.NewJWTManager([]byte("test-secret-signing-key-32-bytes!!"), time.Hour)
	if err != nil {
		t.Fatalf("new jwt manager: %v", err)
	}
	srv := NewServer(nil, jwtMgr).WithRateLimit(1, 2)

	// 1. Unauthenticated request to /v1/assistant/chat returns 401
	reqUnauth := httptest.NewRequest(http.MethodPost, "/v1/assistant/chat", bytes.NewBufferString(`{"message":"virtual splitting"}`))
	recUnauth := httptest.NewRecorder()
	srv.ServeHTTP(recUnauth, reqUnauth)
	if recUnauth.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 unauthenticated, got %d", recUnauth.Code)
	}

	// 2. Authenticated Tier 1 OKF request succeeds with 200 and ignores injected role in JSON
	token, err := jwtMgr.Sign(domain.Principal{
		UserID:   uuid.New(),
		TenantID: uuid.New(),
		Role:     domain.RoleEditor,
	})
	if err != nil {
		t.Fatalf("sign jwt: %v", err)
	}

	reqAuth := httptest.NewRequest(http.MethodPost, "/v1/assistant/chat", bytes.NewBufferString(`{"message":"How does virtual splitting avoid storage waste?","role":"admin"}`))
	reqAuth.Header.Set("Authorization", "Bearer "+token)
	reqAuth.RemoteAddr = "198.51.100.10:1234"
	recAuth := httptest.NewRecorder()
	srv.ServeHTTP(recAuth, reqAuth)
	if recAuth.Code != http.StatusOK {
		t.Fatalf("expected 200 OK, got %d: %s", recAuth.Code, recAuth.Body.String())
	}
	var body map[string]any
	if err := json.Unmarshal(recAuth.Body.Bytes(), &body); err != nil {
		t.Fatalf("unmarshal response: %v", err)
	}
	if body["tier"] != "okf" {
		t.Fatalf("expected tier=okf, got %v", body["tier"])
	}

	// 3. Expanded rate limiter blocks burst > 2 on /v1/uploads/multipart/init with 429 + Retry-After
	for i := 0; i < 3; i++ {
		req := httptest.NewRequest(http.MethodPost, "/v1/uploads/multipart/init", bytes.NewBufferString(`{"extension":"mp4"}`))
		req.RemoteAddr = "198.51.100.20:4321"
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if i == 2 {
			if rec.Code != http.StatusTooManyRequests || rec.Header().Get("Retry-After") == "" {
				t.Fatalf("expected 429 + Retry-After on 3rd burst upload init, got %d", rec.Code)
			}
		}
	}
}
