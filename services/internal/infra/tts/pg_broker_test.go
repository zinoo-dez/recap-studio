package tts

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/domain"
)

func TestPostgresBrokerNotificationFanOut(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	broker := NewPostgresBroker(ctx, nil)
	tenantID := uuid.New()
	jobID := uuid.New()

	ch, unsub := broker.Subscribe(tenantID, jobID)
	defer unsub()

	want := domain.JobProgressEvent{
		JobID:       jobID,
		TenantID:    tenantID,
		Status:      domain.JobStatusSynthesizing,
		ProgressPct: 65,
		Timestamp:   time.Now().UTC(),
	}
	payload, err := json.Marshal(want)
	if err != nil {
		t.Fatalf("marshal event: %v", err)
	}

	if err := broker.HandleNotificationPayload(string(payload)); err != nil {
		t.Fatalf("HandleNotificationPayload: %v", err)
	}

	select {
	case got := <-ch:
		if got.JobID != want.JobID || got.ProgressPct != 65 {
			t.Fatalf("unexpected event: %+v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for broker notification fan-out")
	}

	if err := broker.HandleNotificationPayload("{invalid-json"); err == nil {
		t.Fatal("expected error on malformed notification payload")
	}
}
