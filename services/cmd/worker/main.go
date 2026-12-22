package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/infra/gemini"
	"github.com/recap-studio/backend/internal/infra/postgres"
	"github.com/recap-studio/backend/internal/infra/r2"
	"github.com/recap-studio/backend/internal/infra/tts"
	"github.com/recap-studio/backend/internal/usecase"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	slog.SetDefault(logger)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	pool, err := postgres.ConnectPool(ctx, os.Getenv("DATABASE_URL"))
	if err != nil {
		logger.Error("worker postgres connect failed", "err", err)
		os.Exit(1)
	}
	defer pool.Close()

	signer, err := r2.NewSigner(
		os.Getenv("R2_PUBLIC_ENDPOINT"),
		os.Getenv("R2_BUCKET_NAME"),
		os.Getenv("R2_ACCESS_KEY_ID"),
		os.Getenv("R2_SECRET_ACCESS_KEY"),
	)
	if err != nil {
		logger.Error("worker r2 signer init failed", "err", err)
		os.Exit(1)
	}

	svc := usecase.NewRecapService(
		postgres.NewStore(pool),
		signer,
		gemini.NewClient(os.Getenv("GEMINI_API_KEY"), os.Getenv("GEMINI_MODEL")),
		tts.NewClient(os.Getenv("TTS_PROVIDER_ENDPOINT"), os.Getenv("TTS_API_KEY"), signer),
		tts.NewPostgresBroker(ctx, pool),
	)

	logger.Info("recap-studio worker started (outbox consumer + 24h R2 purge reconciler)")
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	purgeTicker := time.NewTicker(15 * time.Minute)
	defer purgeTicker.Stop()

	for {
		select {
		case <-ctx.Done():
			logger.Info("recap-studio worker shutting down")
			return
		case <-purgeTicker.C:
			purged, err := svc.PurgeExpiredMedia(ctx)
			if err != nil {
				logger.Error("24h media purge reconciler failed", "err", err)
			} else if purged > 0 {
				logger.Info("marked expired 24h R2 media purged", "count", purged)
			}
		case <-ticker.C:
			// Multi-replica safe atomic lease claim via FOR UPDATE SKIP LOCKED (5-min visibility lease)
			tx, err := pool.Begin(ctx)
			if err != nil {
				logger.Error("begin outbox claim tx failed", "err", err)
				continue
			}
			rows, err := tx.Query(ctx, `
				SELECT id, tenant_id, aggregate_id, attempt_count, max_attempts
				FROM outbox_events
				WHERE published_at IS NULL
				  AND dead_lettered_at IS NULL
				  AND event_type = 'recap_job.queued'
				  AND (lease_until IS NULL OR lease_until < NOW())
				ORDER BY created_at ASC
				LIMIT 4
				FOR UPDATE SKIP LOCKED`)
			if err != nil {
				_ = tx.Rollback(ctx)
				logger.Error("poll outbox failed", "err", err)
				continue
			}

			type queuedTask struct {
				outboxID     int64
				tenantID     uuid.UUID
				jobID        uuid.UUID
				attemptCount int
				maxAttempts  int
			}
			var batch []queuedTask
			for rows.Next() {
				var t queuedTask
				if err := rows.Scan(&t.outboxID, &t.tenantID, &t.jobID, &t.attemptCount, &t.maxAttempts); err == nil {
					batch = append(batch, t)
				}
			}
			rows.Close()

			for _, task := range batch {
				if _, err := tx.Exec(ctx, `
					UPDATE outbox_events
					SET claimed_at = NOW(),
					    lease_until = NOW() + INTERVAL '5 minutes',
					    attempt_count = attempt_count + 1
					WHERE id = $1`, task.outboxID); err != nil {
					logger.Error("lease outbox row failed", "outbox_id", task.outboxID, "err", err)
				}
			}
			if err := tx.Commit(ctx); err != nil {
				logger.Error("commit outbox lease failed", "err", err)
				continue
			}

			for _, task := range batch {
				if _, err := svc.ProcessRecapJob(ctx, task.tenantID, task.jobID); err != nil {
					logger.Error("process job failed", "job_id", task.jobID, "attempt", task.attemptCount+1, "err", err)
					if task.attemptCount+1 >= task.maxAttempts {
						_, _ = pool.Exec(ctx, `
							UPDATE outbox_events
							SET dead_lettered_at = NOW(), lease_until = NULL, last_error = $2
							WHERE id = $1`, task.outboxID, err.Error())
					} else {
						_, _ = pool.Exec(ctx, `
							UPDATE outbox_events
							SET lease_until = NOW() + INTERVAL '15 seconds', last_error = $2
							WHERE id = $1`, task.outboxID, err.Error())
					}
					continue
				}
				_, _ = pool.Exec(ctx, `
					UPDATE outbox_events
					SET published_at = NOW(), lease_until = NULL
					WHERE id = $1`, task.outboxID)
			}
		}
	}
}
