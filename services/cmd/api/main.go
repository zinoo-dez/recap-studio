package main

import (
	"context"
	"encoding/hex"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/recap-studio/backend/internal/httpapi"
	"github.com/recap-studio/backend/internal/infra/gemini"
	"github.com/recap-studio/backend/internal/infra/postgres"
	"github.com/recap-studio/backend/internal/infra/r2"
	"github.com/recap-studio/backend/internal/infra/tts"
	"github.com/recap-studio/backend/internal/security"
	"github.com/recap-studio/backend/internal/usecase"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	slog.SetDefault(logger)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	pool, err := postgres.ConnectPool(ctx, os.Getenv("DATABASE_URL"))
	if err != nil {
		logger.Error("postgres connect failed", "err", err)
		os.Exit(1)
	}
	defer pool.Close()

	jwtMgr, err := security.NewJWTManager([]byte(os.Getenv("JWT_SIGNING_SECRET")), 15*time.Minute)
	if err != nil {
		logger.Error("jwt manager init failed", "err", err)
		os.Exit(1)
	}

	signer, err := r2.NewSigner(
		os.Getenv("R2_PUBLIC_ENDPOINT"),
		os.Getenv("R2_BUCKET_NAME"),
		os.Getenv("R2_ACCESS_KEY_ID"),
		os.Getenv("R2_SECRET_ACCESS_KEY"),
	)
	if err != nil {
		logger.Error("r2 signer init failed", "err", err)
		os.Exit(1)
	}

	aeadKey, err := hex.DecodeString(os.Getenv("PII_AEAD_KEY_HEX"))
	if err != nil {
		logger.Error("invalid PII_AEAD_KEY_HEX", "err", err)
		os.Exit(1)
	}
	hmacKey, err := hex.DecodeString(os.Getenv("PII_HMAC_KEY_HEX"))
	if err != nil {
		logger.Error("invalid PII_HMAC_KEY_HEX", "err", err)
		os.Exit(1)
	}
	piiCrypto, err := security.NewPIICrypto(aeadKey, hmacKey)
	if err != nil {
		logger.Error("pii crypto init failed", "err", err)
		os.Exit(1)
	}

	svc := usecase.NewRecapService(
		postgres.NewStore(pool),
		signer,
		gemini.NewClient(os.Getenv("GEMINI_API_KEY"), os.Getenv("GEMINI_MODEL")),
		tts.NewClient(os.Getenv("TTS_PROVIDER_ENDPOINT"), os.Getenv("TTS_API_KEY"), signer),
		tts.NewPostgresBroker(ctx, pool),
	).WithAuth(piiCrypto, jwtMgr)

	addr := os.Getenv("API_ADDR")
	if addr == "" {
		addr = ":8080"
	}
	apiHandler := httpapi.NewServer(svc, jwtMgr).
		WithStripeWebhookSecret(os.Getenv("STRIPE_WEBHOOK_SECRET")).
		WithMetricsToken(os.Getenv("METRICS_BEARER_TOKEN"))
	if redisURL := strings.TrimSpace(os.Getenv("REDIS_URL")); redisURL != "" {
		apiHandler = apiHandler.WithRateLimitBackend(httpapi.NewRedisRateLimiter(redisURL, 40, time.Minute))
	}
	if rawOrigins := strings.TrimSpace(os.Getenv("CORS_ALLOWED_ORIGINS")); rawOrigins != "" {
		apiHandler = apiHandler.WithAllowedOrigins(strings.Split(rawOrigins, ","))
	}
	srv := &http.Server{
		Addr:              addr,
		Handler:           apiHandler,
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		logger.Info("recap-studio api listening", "addr", addr)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Error("http server error", "err", err)
			stop()
		}
	}()

	<-ctx.Done()
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	_ = srv.Shutdown(shutdownCtx)
	logger.Info("recap-studio api shut down cleanly")
}
