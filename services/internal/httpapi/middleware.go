package httpapi

import (
	"bufio"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

// RateLimitBackend abstracts single-node and distributed (Redis) rate limiters.
type RateLimitBackend interface {
	Allow(key string) bool
}

type tokenBucket struct {
	tokens   float64
	lastSeen time.Time
}

// RateLimiter implements a concurrency-safe, memory-bounded per-key token bucket limiter.
type RateLimiter struct {
	mu      sync.Mutex
	rps     float64
	burst   float64
	buckets map[string]*tokenBucket
	lastGC  time.Time
}

// RedisRateLimiter provides multi-replica fixed-window rate limiting over stdlib TCP RESP
// with automatic graceful fallback to a local RateLimiter if Redis is unreachable.
type RedisRateLimiter struct {
	addr     string
	password string
	limit    int64
	window   time.Duration
	fallback *RateLimiter
}

func NewRedisRateLimiter(redisURL string, limit int64, window time.Duration) *RedisRateLimiter {
	addr := strings.TrimSpace(redisURL)
	password := ""
	if u, err := url.Parse(addr); err == nil && u.Host != "" {
		addr = u.Host
		if u.User != nil {
			password, _ = u.User.Password()
		}
	}
	if limit <= 0 {
		limit = 40
	}
	if window <= 0 {
		window = time.Minute
	}
	return &RedisRateLimiter{
		addr:     addr,
		password: password,
		limit:    limit,
		window:   window,
		fallback: NewRateLimiter(float64(limit)/window.Seconds(), int(limit)),
	}
}

func (r *RedisRateLimiter) Allow(key string) bool {
	if r.addr == "" {
		return r.fallback.Allow(key)
	}
	conn, err := net.DialTimeout("tcp", r.addr, 300*time.Millisecond)
	if err != nil {
		return r.fallback.Allow(key)
	}
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(400 * time.Millisecond))

	rw := bufio.NewReadWriter(bufio.NewReader(conn), bufio.NewWriter(conn))
	if r.password != "" {
		if _, err := fmt.Fprintf(rw, "*2\r\n$4\r\nAUTH\r\n$%d\r\n%s\r\n", len(r.password), r.password); err != nil {
			return r.fallback.Allow(key)
		}
		_ = rw.Flush()
		if _, err := rw.ReadString('\n'); err != nil {
			return r.fallback.Allow(key)
		}
	}

	redisKey := "rl:" + key
	if _, err := fmt.Fprintf(rw, "*2\r\n$4\r\nINCR\r\n$%d\r\n%s\r\n", len(redisKey), redisKey); err != nil {
		return r.fallback.Allow(key)
	}
	_ = rw.Flush()
	line, err := rw.ReadString('\n')
	if err != nil || !strings.HasPrefix(line, ":") {
		return r.fallback.Allow(key)
	}
	count, err := strconv.ParseInt(strings.TrimSpace(strings.TrimPrefix(line, ":")), 10, 64)
	if err != nil {
		return r.fallback.Allow(key)
	}
	if count == 1 {
		ms := strconv.FormatInt(r.window.Milliseconds(), 10)
		_, _ = fmt.Fprintf(rw, "*3\r\n$7\r\nPEXPIRE\r\n$%d\r\n%s\r\n$%d\r\n%s\r\n", len(redisKey), redisKey, len(ms), ms)
		_ = rw.Flush()
		_, _ = rw.ReadString('\n')
	}
	return count <= r.limit
}

func NewRateLimiter(rps float64, burst int) *RateLimiter {
	if rps <= 0 {
		rps = 10
	}
	if burst <= 0 {
		burst = 20
	}
	return &RateLimiter{
		rps:     rps,
		burst:   float64(burst),
		buckets: make(map[string]*tokenBucket),
		lastGC:  time.Now(),
	}
}

func (rl *RateLimiter) Allow(key string) bool {
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()

	// Evict stale buckets periodically to cap memory growth under IP-spray attacks.
	if now.Sub(rl.lastGC) > 2*time.Minute || len(rl.buckets) > 10_000 {
		for k, b := range rl.buckets {
			if now.Sub(b.lastSeen) > 5*time.Minute {
				delete(rl.buckets, k)
			}
		}
		rl.lastGC = now
	}

	b, ok := rl.buckets[key]
	if !ok {
		rl.buckets[key] = &tokenBucket{
			tokens:   rl.burst - 1,
			lastSeen: now,
		}
		return true
	}

	elapsed := now.Sub(b.lastSeen).Seconds()
	b.tokens = min(rl.burst, b.tokens+elapsed*rl.rps)
	b.lastSeen = now
	if b.tokens < 1.0 {
		return false
	}
	b.tokens -= 1.0
	return true
}

func isTrustedProxyAddr(remoteAddr string) bool {
	host, _, err := net.SplitHostPort(strings.TrimSpace(remoteAddr))
	if err != nil {
		host = strings.TrimSpace(remoteAddr)
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func clientIPKey(r *http.Request) string {
	if isTrustedProxyAddr(r.RemoteAddr) {
		if xff := strings.TrimSpace(r.Header.Get("X-Forwarded-For")); xff != "" {
			if first, _, ok := strings.Cut(xff, ","); ok {
				return strings.TrimSpace(first)
			}
			return xff
		}
	}
	host, _, err := net.SplitHostPort(strings.TrimSpace(r.RemoteAddr))
	if err == nil && host != "" {
		return host
	}
	return strings.TrimSpace(r.RemoteAddr)
}

func defaultAllowedOrigins() map[string]struct{} {
	return map[string]struct{}{
		"tauri://localhost":      {},
		"http://tauri.localhost": {},
		"http://127.0.0.1:1420":  {},
		"http://localhost:1420":  {},
	}
}
