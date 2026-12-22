package gemini

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"

	"github.com/recap-studio/backend/internal/domain"
)

type Client struct {
	apiKey     string
	model      string
	httpClient *http.Client
	baseURL    string
}

func NewClient(apiKey, model string) *Client {
	if model == "" {
		model = "gemini-3.5-flash-lite"
	}
	return &Client{
		apiKey: apiKey,
		model:  model,
		httpClient: &http.Client{
			Timeout: 90 * time.Second,
		},
		baseURL: "https://generativelanguage.googleapis.com/v1beta/models",
	}
}

type geminiRequest struct {
	Contents         []geminiContent        `json:"contents"`
	GenerationConfig geminiGenerationConfig `json:"generationConfig"`
}

type geminiContent struct {
	Parts []geminiPart `json:"parts"`
}

type geminiPart struct {
	Text string `json:"text"`
}

type geminiGenerationConfig struct {
	ResponseMimeType string  `json:"responseMimeType"`
	Temperature      float64 `json:"temperature"`
}

type geminiResponse struct {
	Candidates []struct {
		Content struct {
			Parts []struct {
				Text string `json:"text"`
			} `json:"parts"`
		} `json:"content"`
	} `json:"candidates"`
	UsageMetadata struct {
		PromptTokenCount     int64 `json:"promptTokenCount"`
		CandidatesTokenCount int64 `json:"candidatesTokenCount"`
	} `json:"usageMetadata"`
}

// GenerateEDL calls the Gemini API with Structured JSON output and exponential backoff retries.
func (c *Client) GenerateEDL(
	ctx context.Context,
	proxyURL string,
	mode domain.IngestMode,
	language, stylePreset string,
	sourceDurationMS int64,
) (domain.GeminiEdlDocument, int64, int64, error) {
	if c.apiKey == "" {
		return domain.GeminiEdlDocument{}, 0, 0, errors.New("GEMINI_API_KEY is not configured")
	}

	prompt := fmt.Sprintf(
		`Generate a movie recap EDL strictly matching JSON schema_version "1.0" in language "%s" with style "%s". `+
			`Total source duration is %d ms (ingest_mode: %s, proxy_ref: %s). `+
			`Return ONLY valid JSON with fields: schema_version, language, title, total_source_duration_ms, and segments[] `+
			`(sequence_index, source_start_ms, source_end_ms, narration_text, emotion_tone, scene_summary).`,
		language, stylePreset, sourceDurationMS, mode, proxyURL,
	)

	payload, err := json.Marshal(geminiRequest{
		Contents: []geminiContent{{Parts: []geminiPart{{Text: prompt}}}},
		GenerationConfig: geminiGenerationConfig{
			ResponseMimeType: "application/json",
			Temperature:      0.4,
		},
	})
	if err != nil {
		return domain.GeminiEdlDocument{}, 0, 0, err
	}

	endpoint := fmt.Sprintf("%s/%s:generateContent", c.baseURL, c.model)
	var lastErr error

	for attempt := 0; attempt < 3; attempt++ {
		if attempt > 0 {
			backoff := time.Duration(1<<attempt) * time.Second
			select {
			case <-ctx.Done():
				return domain.GeminiEdlDocument{}, 0, 0, ctx.Err()
			case <-time.After(backoff):
			}
		}

		req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
		if err != nil {
			return domain.GeminiEdlDocument{}, 0, 0, err
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("x-goog-api-key", c.apiKey)

		resp, err := c.httpClient.Do(req)
		if err != nil {
			lastErr = err
			continue
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
		_ = resp.Body.Close()
		if readErr != nil {
			lastErr = readErr
			continue
		}
		if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500 {
			lastErr = fmt.Errorf("gemini transient status %d", resp.StatusCode)
			continue
		}
		if resp.StatusCode >= 400 {
			return domain.GeminiEdlDocument{}, 0, 0, fmt.Errorf("gemini rejected request with status %d", resp.StatusCode)
		}

		var parsed geminiResponse
		if err := json.Unmarshal(body, &parsed); err != nil {
			return domain.GeminiEdlDocument{}, 0, 0, fmt.Errorf("parse gemini envelope: %w", err)
		}
		if len(parsed.Candidates) == 0 || len(parsed.Candidates[0].Content.Parts) == 0 {
			return domain.GeminiEdlDocument{}, 0, 0, errors.New("gemini returned empty candidate")
		}

		var edl domain.GeminiEdlDocument
		if err := json.Unmarshal([]byte(parsed.Candidates[0].Content.Parts[0].Text), &edl); err != nil {
			return domain.GeminiEdlDocument{}, 0, 0, fmt.Errorf("parse gemini structured edl: %w", err)
		}
		return edl, parsed.UsageMetadata.PromptTokenCount, parsed.UsageMetadata.CandidatesTokenCount, nil
	}

	return domain.GeminiEdlDocument{}, 0, 0, fmt.Errorf("gemini retries exhausted: %w", lastErr)
}
