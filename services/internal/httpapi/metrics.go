package httpapi

import (
	"fmt"
	"net/http"
	"sync/atomic"
)

// Metrics stores lock-free Prometheus counters for API SLO observability.
type Metrics struct {
	RequestsTotal       atomic.Int64
	RateLimitedTotal    atomic.Int64
	JobsCreatedTotal    atomic.Int64
	StripeWebhooksTotal atomic.Int64
	RequestDurationMs   atomic.Int64
}

func (m *Metrics) WritePrometheus(w http.ResponseWriter) {
	w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = fmt.Fprintf(w,
		"# HELP recap_http_requests_total Total HTTP API requests served.\n"+
			"# TYPE recap_http_requests_total counter\n"+
			"recap_http_requests_total %d\n"+
			"# HELP recap_http_rate_limited_total Total HTTP 429 rate-limited responses.\n"+
			"# TYPE recap_http_rate_limited_total counter\n"+
			"recap_http_rate_limited_total %d\n"+
			"# HELP recap_jobs_created_total Total recap jobs submitted.\n"+
			"# TYPE recap_jobs_created_total counter\n"+
			"recap_jobs_created_total %d\n"+
			"# HELP recap_stripe_webhooks_total Total Stripe webhooks processed.\n"+
			"# TYPE recap_stripe_webhooks_total counter\n"+
			"recap_stripe_webhooks_total %d\n"+
			"# HELP recap_http_request_duration_ms_sum Cumulative request latency in milliseconds.\n"+
			"# TYPE recap_http_request_duration_ms_sum counter\n"+
			"recap_http_request_duration_ms_sum %d\n",
		m.RequestsTotal.Load(),
		m.RateLimitedTotal.Load(),
		m.JobsCreatedTotal.Load(),
		m.StripeWebhooksTotal.Load(),
		m.RequestDurationMs.Load(),
	)
}
