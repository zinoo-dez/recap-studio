package tts

import (
	"context"
	"encoding/json"
	"log/slog"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/recap-studio/backend/internal/domain"
)

const pgProgressChannel = "recap_job_progress"

// PostgresBroker bridges SSE job progress across separate API and Worker replicas
// using PostgreSQL LISTEN/NOTIFY backed by a local MemoryBroker fan-out.
type PostgresBroker struct {
	pool  *pgxpool.Pool
	local *MemoryBroker
}

// NewPostgresBroker creates a distributed progress broker and starts a resilient
// background LISTEN loop that stops cleanly when ctx is canceled.
func NewPostgresBroker(ctx context.Context, pool *pgxpool.Pool) *PostgresBroker {
	b := &PostgresBroker{
		pool:  pool,
		local: NewMemoryBroker(),
	}
	if pool != nil {
		go b.listenLoop(ctx)
	}
	return b
}

func (b *PostgresBroker) Publish(event domain.JobProgressEvent) {
	// Always publish locally for in-process subscribers; also broadcast via PG NOTIFY.
	b.local.Publish(event)
	if b.pool == nil {
		return
	}
	payload, err := json.Marshal(event)
	if err != nil {
		return
	}
	pubCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if _, err := b.pool.Exec(pubCtx, "SELECT pg_notify($1, $2)", pgProgressChannel, string(payload)); err != nil {
		slog.Warn("pg_notify job progress failed", "job_id", event.JobID, "err", err)
	}
}

func (b *PostgresBroker) Subscribe(tenantID, jobID uuid.UUID) (<-chan domain.JobProgressEvent, func()) {
	return b.local.Subscribe(tenantID, jobID)
}

func (b *PostgresBroker) HandleNotificationPayload(payload string) error {
	var event domain.JobProgressEvent
	if err := json.Unmarshal([]byte(payload), &event); err != nil {
		return err
	}
	b.local.Publish(event)
	return nil
}

func (b *PostgresBroker) listenLoop(ctx context.Context) {
	for {
		if ctx.Err() != nil {
			return
		}
		if err := b.listenOnce(ctx); err != nil && ctx.Err() == nil {
			slog.Warn("pg LISTEN loop disconnected, retrying", "err", err)
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
			}
		}
	}
}

func (b *PostgresBroker) listenOnce(ctx context.Context) error {
	conn, err := b.pool.Acquire(ctx)
	if err != nil {
		return err
	}
	defer conn.Release()

	if _, err := conn.Exec(ctx, "LISTEN "+pgProgressChannel); err != nil {
		return err
	}
	for {
		n, err := conn.Conn().WaitForNotification(ctx)
		if err != nil {
			return err
		}
		if n != nil && n.Payload != "" {
			_ = b.HandleNotificationPayload(n.Payload)
		}
	}
}
