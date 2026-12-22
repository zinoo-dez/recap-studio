package tts

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/domain"
)

// Client synthesizes natural Burmese/English narration audio segments via HTTP TTS provider
// and uploads synthesized audio bytes directly to Cloudflare R2 when a ProxySigner is attached.
type Client struct {
	Endpoint   string
	APIKey     string
	Signer     domain.ProxySigner
	HTTPClient *http.Client
}

func NewClient(endpoint, apiKey string, signer domain.ProxySigner) *Client {
	return &Client{
		Endpoint: endpoint,
		APIKey:   apiKey,
		Signer:   signer,
		HTTPClient: &http.Client{
			Timeout: 45 * time.Second,
		},
	}
}

func defaultVoice(language string) string {
	if language == "en" {
		return "en-US-AndrewNeural"
	}
	return "my-MM-NilarNeural"
}

func (c *Client) SynthesizeSegments(
	ctx context.Context,
	tenantID, jobID uuid.UUID,
	language string,
	segments []domain.GeminiEdlSegment,
) ([]domain.TTSSegmentResult, error) {
	results := make([]domain.TTSSegmentResult, 0, len(segments))
	voice := defaultVoice(language)

	for _, seg := range segments {
		chars := int64(utf8.RuneCountInString(seg.NarrationText))
		durMS := max(1500, (chars*1000)/13)
		audioKey := fmt.Sprintf("tenants/%s/tts/%s/seg_%04d.aac", tenantID.String(), jobID.String(), seg.SequenceIndex)

		// Production HTTP synthesis + direct R2 upload when TTS endpoint is configured
		if c.Endpoint != "" {
			audioBytes, err := c.callProvider(ctx, voice, language, seg.NarrationText)
			if err != nil {
				return nil, err
			}
			if c.Signer != nil && len(audioBytes) > 0 {
				putURL, err := c.Signer.PresignPut(ctx, audioKey, "audio/aac", 15*time.Minute)
				if err != nil {
					return nil, fmt.Errorf("presign tts audio put: %w", err)
				}
				if err := c.uploadToR2(ctx, putURL, audioBytes); err != nil {
					return nil, err
				}
			}
		}

		results = append(results, domain.TTSSegmentResult{
			SequenceIndex: seg.SequenceIndex,
			AudioKey:      audioKey,
			DurationMS:    durMS,
			CharCount:     chars,
		})
	}
	return results, nil
}

func (c *Client) callProvider(ctx context.Context, voice, language, text string) ([]byte, error) {
	body, err := json.Marshal(map[string]string{
		"voice":    voice,
		"language": language,
		"format":   "aac",
		"text":     text,
	})
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.Endpoint, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if c.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+c.APIKey)
	}
	resp, err := c.HTTPClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("tts provider call: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode >= 400 {
		return nil, fmt.Errorf("tts provider status %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 10<<20))
}

func (c *Client) uploadToR2(ctx context.Context, putURL string, data []byte) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodPut, putURL, bytes.NewReader(data))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "audio/aac")
	resp, err := c.HTTPClient.Do(req)
	if err != nil {
		return fmt.Errorf("r2 upload tts audio: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode >= 400 {
		return fmt.Errorf("r2 put failed with status %d", resp.StatusCode)
	}
	return nil
}

// MemoryBroker provides a concurrency-safe fan-out SSE progress broker per (tenant, job).
type MemoryBroker struct {
	mu   sync.RWMutex
	subs map[string][]chan domain.JobProgressEvent
}

func NewMemoryBroker() *MemoryBroker {
	return &MemoryBroker{
		subs: make(map[string][]chan domain.JobProgressEvent),
	}
}

func brokerKey(tenantID, jobID uuid.UUID) string {
	return tenantID.String() + ":" + jobID.String()
}

func (b *MemoryBroker) Publish(event domain.JobProgressEvent) {
	b.mu.RLock()
	defer b.mu.RUnlock()
	for _, ch := range b.subs[brokerKey(event.TenantID, event.JobID)] {
		select {
		case ch <- event:
		default:
		}
	}
}

func (b *MemoryBroker) Subscribe(tenantID, jobID uuid.UUID) (<-chan domain.JobProgressEvent, func()) {
	key := brokerKey(tenantID, jobID)
	ch := make(chan domain.JobProgressEvent, 16)
	b.mu.Lock()
	b.subs[key] = append(b.subs[key], ch)
	b.mu.Unlock()

	cancel := func() {
		b.mu.Lock()
		defer b.mu.Unlock()
		list := b.subs[key]
		for i, sub := range list {
			if sub == ch {
				b.subs[key] = append(list[:i], list[i+1:]...)
				close(ch)
				break
			}
		}
		if len(b.subs[key]) == 0 {
			delete(b.subs, key)
		}
	}
	return ch, cancel
}
