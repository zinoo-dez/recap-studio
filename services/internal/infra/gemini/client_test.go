package gemini

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/recap-studio/backend/internal/domain"
)

func TestGenerateEDLRejectsPlaceholderAPIKey(t *testing.T) {
	c := NewClient("YOUR_GEMINI_API_KEY_HERE", "")
	_, _, _, err := c.GenerateEDL(context.Background(), "https://r2.local/p.aac", domain.IngestModeSRTAudio, "my", "storyteller", 60000)
	if err == nil || !strings.Contains(err.Error(), "placeholder") {
		t.Fatalf("expected placeholder rejection, got %v", err)
	}
}

func TestGenerateEDLCascadesOn404AndWrapsMovieContextXML(t *testing.T) {
	var hits atomic.Int32
	var seenXML atomic.Bool

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		var parsed geminiRequest
		if json.Unmarshal(body, &parsed) == nil &&
			len(parsed.Contents) > 0 &&
			len(parsed.Contents[0].Parts) > 0 &&
			strings.Contains(parsed.Contents[0].Parts[0].Text, "<movie_context>") {
			seenXML.Store(true)
		}
		n := hits.Add(1)
		if n == 1 && strings.Contains(r.URL.Path, "gemini-3.5-flash-lite") {
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error":{"code":404,"message":"model deprecated"}}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"candidates":[{"content":{"parts":[{"text":"{\"schema_version\":\"1.0\",\"language\":\"my\",\"title\":\"Demo\",\"total_source_duration_ms\":60000,\"segments\":[]}"}]}}],
			"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":80}
		}`))
	}))
	defer srv.Close()

	c := NewClient("AIzaSyValidProductionTestKey123456789", "").WithBaseURL(srv.URL)
	edl, pt, ct, err := c.GenerateEDL(context.Background(), "https://r2.local/p.aac", domain.IngestModeSRTAudio, "my", "storyteller", 60000)
	if err != nil {
		t.Fatalf("expected cascade success, got err: %v", err)
	}
	if edl.Title != "Demo" || pt != 120 || ct != 80 {
		t.Fatalf("unexpected EDL or usage: %+v %d %d", edl, pt, ct)
	}
	if hits.Load() < 2 {
		t.Fatalf("expected fallback to second model after 404, hits=%d", hits.Load())
	}
	if !seenXML.Load() {
		t.Fatalf("expected <movie_context> XML prompt-injection delimiter in payload")
	}
}
