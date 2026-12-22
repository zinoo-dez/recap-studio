# RecapStudio Production Launch Runbook

## 1. Generate Production Secrets (Never Commit `.env`)
Copy `.env.example` to `.env` on the production server and populate strong random keys:
```bash
cp .env.example .env
# Generate 32-byte hex keys:
openssl rand -hex 32   # JWT_SIGNING_SECRET
openssl rand -hex 32   # PII_AEAD_KEY_HEX
openssl rand -hex 32   # PII_HMAC_KEY_HEX
```
Set provider credentials: `GEMINI_API_KEY`, `TTS_PROVIDER_ENDPOINT`, `TTS_API_KEY`, `R2_*`, `STRIPE_WEBHOOK_SECRET`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `REDIS_PASSWORD`.

## 2. Configure Cloudflare R2 24-Hour Ephemeral Lifecycle Rule
In Cloudflare R2 Dashboard for bucket `recap-ephemeral-media`:
1. Add Lifecycle Rule: Prefix `tenants/` → **Delete objects after 1 day (24 hours)**.
2. Keep bucket **Private** (clients access strictly via SigV4 pre-signed URLs).

## 3. Start Production Stack (Loopback-Hardened)
```bash
cd deploy
docker compose -f docker-compose.prod.yml up -d --build
curl -fsS http://127.0.0.1:8080/health/ready
```

## 4. Configure Nginx + TLS
1. Install `deploy/nginx.conf` to `/etc/nginx/sites-available/recapstudio` and replace `api.recapstudio.example` with your domain.
2. Enable TLS with Certbot: `sudo certbot --nginx -d api.yourdomain.com`.
3. Verify hidden files return `404`: `curl -I https://api.yourdomain.com/.env`.

## 5. Desktop & Mobile Release Builds
- **Desktop (macOS/Windows):** `cd apps/desktop && npm ci && npm run build && cargo build --release --bin recap-desktop`
- **Mobile Rust Core:** `./scripts/build-mobile-core.sh`
- **Full Smoke Gate:** `./scripts/e2e-smoke.sh`
