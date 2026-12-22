# System Architecture Blueprint — RecapStudio

> **Upstream Source:** [PRD.md](./PRD.md) (`FR-001`..`FR-008`, `STORY-001`..`STORY-008`)  
> **Database Schema Companion:** [DB_SCHEMA.md](./DB_SCHEMA.md)  
> **Topology:** Modular Monolith Cloud Backend (Go API + Asynq Worker) + Shared Rust Core (`recap-core`) + Native Mobile (Android/iOS) & Tauri v2 Desktop Clients  

---

## 1. Architectural Drivers & Requirement Traceability Matrix

| Requirement ID | User Story | Architectural Component(s) | Primary Storage / External Service |
| :--- | :--- | :--- | :--- |
| **FR-001** | **STORY-001** | Go Auth Module (JWT 15m + Refresh Rotation + Device Binding), Workspace RBAC Middleware | `users`, `user_sessions`, `tenants`, `tenant_members` |
| **FR-002** | **STORY-002** | Go Billing & Ledger Service (`SELECT ... FOR UPDATE`), Stripe Webhook + Admin QR Slip Verifier | `plans`, `subscriptions`, `payment_submissions`, `credit_wallets`, `credit_ledger`, `idempotency_keys` |
| **FR-003** | **STORY-003** | Native Hardware Proxy Extractor (`Media3`/`AVFoundation`/FFmpeg) + Rust Resumable Multipart Uploader | Cloudflare R2 (24h Lifecycle TTL), `recap_projects`, `recap_jobs` |
| **FR-004** | **STORY-004** | Go Asynq AI Worker (Gemini Structured JSON + Burmese/English TTS) + Transactional Outbox + SSE Stream | `recap_jobs`, `recap_segments`, `outbox_events`, Gemini API, TTS API |
| **FR-005** | **STORY-005** | Rust `crates/recap-core` (EDL Aligner, Copyright-Safe Micro-Cut Splitter, Deterministic Clamping) | Local `.recap` project bundle + UniFFI / Tauri bridge |
| **FR-006** | **STORY-006** | Mobile/Desktop Interactive Script & Timeline UI + Single-Segment TTS Regeneration API | `recap_segments`, `credit_ledger`, SSE |
| **FR-007** | **STORY-007** | Local 4K Hardware Renderer (`Media3`/`AVFoundation`/Hardware FFmpeg) + Rust SRT/ASS Myanmar Unicode Builder | Local Device Storage (zero 8GB upload) |
| **FR-008** | **STORY-008** | R2 24h Auto-Purge Lifecycle + Purge Reconciler Cron + Immutable Admin Audit Log | `audit_logs`, `recap_jobs.media_purged_at` |

---

## 2. Architecture Decision Records (ADRs)

### ADR-001: Hybrid On-Device Proxy + Local 4K Rendering (Zero 8GB Cloud Upload)
- **Context:** Users work with 2–5h 4K files (7–12GB) on mobile phones over variable cellular/broadband connections. Cloud-side 4K rendering causes 30–60m uploads, massive R2/GPU bills, and DMCA/piracy hosting liability.
- **Decision:** Extract lightweight audio + 360p/0.5–1fps proxy (`~20–80MB`) on-device using native hardware decoders; send only the proxy to Cloud/Gemini; download compact EDL JSON + TTS audio (`~5–15MB`); cut and render the final 4K/1080p video locally from the user's original file.
- **Trade-offs:** Requires maintaining native video pipelines per platform (Kotlin `Media3`, Swift `AVFoundation`, Desktop `FFmpeg`), mitigated by sharing all timeline/EDL/subtitle/copyright-cut logic in Rust (`recap-core`).

### ADR-002: Shared Rust Core (`recap-core`) + Native Mobile + Tauri v2 Desktop
- **Context:** Timeline alignment, copyright-safe clip splitting (3–5s cap), and Myanmar Unicode subtitle generation must behave identically on Android, iOS, macOS, and Windows without memory bugs.
- **Decision:** Author all deterministic media-planning logic in Rust (`crates/recap-core`), expose to Kotlin/Swift via **Mozilla UniFFI**, and call natively from **Tauri v2** on Desktop.
- **Trade-offs:** Slightly higher initial build-chain setup (Cargo + UniFFI + Gradle/Xcode), paid back immediately by eliminating 3x duplicated business logic and zero runtime GC pauses.

### ADR-003: Modular Monolith in Go (`services/api` + `services/worker`)
- **Context:** Need high concurrency for SSE progress streams, multipart R2 coordination, and durable AI job orchestration with low RAM footprint and strict type safety.
- **Decision:** Deploy a single Go codebase compiled into two binaries (`api` for HTTP/SSE, `worker` for Redis/Asynq Gemini+TTS execution) sharing `internal/domain` and PostgreSQL via `pgx`/`sqlc`.
- **Trade-offs:** Avoids premature microservice operational overhead while still allowing `worker` pods to scale independently from `api` pods.

### ADR-004: Atomic Reserve-Settle-Refund Credit Ledger
- **Context:** Long 5-hour movies consume significant Gemini + TTS API tokens; concurrent job submissions or mid-job failures must never cause negative balances or double-charging.
- **Decision:** Reserve estimated credits atomically (`SELECT ... FOR UPDATE` on `credit_wallets`) inside the same DB transaction that inserts `recap_jobs` and `outbox_events`. On completion, settle exact cost (refunding unused reserve); on permanent failure, auto-refund 100% via an idempotent compensating ledger row.
- **Trade-offs:** Adds slight lock contention per workspace during job creation (microseconds), completely eliminating financial drift and negative gross margins.

---

## 3. System Diagrams (Mermaid)

### 3.1 Hybrid Proxy End-to-End Data Flow

```mermaid
flowchart LR
    Local4K["Local 4K Movie (7-12GB)"] --> ProxyExt["On-Device Hardware Proxy Extractor"]
    ProxyExt -->|"Audio + 360p Proxy (30-80MB)"| R2["Cloudflare R2 (24h TTL)"]
    ClientUI["Mobile Native / Tauri Desktop"] -->|"1. Create Job + Idempotency-Key"| GoAPI["Go API Server"]
    GoAPI -->|"Atomic Reserve + Outbox"| PG["PostgreSQL 16 (Ledger & Jobs)"]
    GoAPI -->|"Enqueue Task"| Redis["Redis + Asynq"]
    Redis --> GoWorker["Go AI Worker"]
    GoWorker -->|"Fetch Proxy"| R2
    GoWorker -->|"Structured EDL Prompt"| Gemini["Gemini API"]
    GoWorker -->|"Narration Segments"| TTS["Burmese/English TTS"]
    GoWorker -->|"Upload Bundle (5-15MB)"| R2
    GoWorker -->|"Settle Credits + SSE Event"| PG
    GoAPI -->|"SSE Live Progress"| ClientUI
    R2 -->|"Download EDL + TTS"| RustCore["Rust recap-core (Align + Copyright Cut)"]
    RustCore --> LocalRender["Local Hardware 4K Renderer"]
    Local4K --> LocalRender
    LocalRender --> Output["Final 16:9 / 9:16 Recap Video"]
```

### 3.2 Critical Concurrent Flow: Credit Reserve, AI Processing & Refund/Settle

```mermaid
sequenceDiagram
    participant C as Client (Mobile/Desktop)
    participant A as Go API
    participant DB as PostgreSQL
    participant Q as Redis/Asynq Worker
    participant G as Gemini + TTS APIs

    C->>A: POST /v1/jobs (Idempotency-Key, proxy_key, duration_sec)
    A->>DB: BEGIN TX -> Check idempotency_keys
    A->>DB: SELECT balance_credits FROM credit_wallets WHERE tenant_id=$1 FOR UPDATE
    alt Insufficient Credits
        A-->>C: 402 Payment Required (INSUFFICIENT_CREDITS)
    else Sufficient Credits
        A->>DB: UPDATE credit_wallets SET balance = balance - est, reserved = reserved + est
        A->>DB: INSERT credit_ledger (reserve), recap_jobs (queued), outbox_events
        A->>DB: COMMIT
        A-->>C: 202 Accepted (job_id, sse_url)
    end
    Q->>DB: Claim queued job (idempotent)
    Q->>G: Generate Structured EDL JSON + TTS Audio
    alt AI Pipeline Succeeds
        Q->>DB: BEGIN TX -> Settle exact credits, refund delta, status='completed' -> COMMIT
        Q-->>C: SSE event: job_completed (bundle_download_url)
    else Permanent Failure after Retries
        Q->>DB: BEGIN TX -> Refund 100% reserved credits, status='failed' -> COMMIT
        Q-->>C: SSE event: job_failed (credits_refunded=true)
    end
```

---

## 4. Monorepo Directory Structure

```text
recap-studio/
├── docs/
│   ├── PRD.md
│   ├── ARCHITECTURE.md
│   └── DB_SCHEMA.md
├── crates/
│   └── recap-core/                 # Shared Rust Engine (UniFFI + Tauri)
│       ├── src/
│       │   ├── edl/                # EDL parser, validator, TTS duration aligner
│       │   ├── copyright/          # 3-5s micro-cut splitter & transform planner
│       │   ├── subtitle/           # Myanmar Unicode safe SRT/VTT/ASS builder
│       │   ├── uploader/           # Resumable R2 multipart uploader
│       │   └── ffi/                # UniFFI bindings for Kotlin & Swift
│       └── Cargo.toml
├── services/
│   ├── api/                        # Go HTTP/SSE API binary
│   ├── worker/                     # Go Asynq AI/TTS + R2 Purge worker binary
│   └── shared/                     # Shared Go domain, sqlc queries, migrations
│       ├── internal/domain/
│       ├── internal/usecase/
│       ├── internal/infra/
│       └── migrations/
├── apps/
│   ├── desktop/                    # Tauri v2 (Rust + Strict TS/React + Hardware FFmpeg)
│   ├── android/                    # Kotlin + Jetpack Compose + Media3 Transformer
│   └── ios/                        # Swift + SwiftUI + AVFoundation / VideoToolbox
└── .github/workflows/              # CI/CD (Rust, Go, Desktop, Mobile)
```

---

## 5. Contract-First API & Gemini Structured Output

### 5.1 REST & SSE Endpoints (`v1`)
All authenticated routes enforce JWT validation, `tenant_id` (`workspace_id`) scoping, `X-Request-ID` tracing, and structured JSON errors (`{ "code", "message", "request_id" }`).

| Method | Path | RBAC Scope | Idempotency / Rate Limit | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `POST` | `/v1/auth/login`, `/v1/auth/refresh` | Public | 10 req/min/IP | JWT (15m) + rotating refresh token (`FR-001`) |
| `GET` | `/v1/workspaces/current/wallet` | Member+ | 60 req/min | Balance, reserved credits, paginated ledger (`FR-002`) |
| `POST` | `/v1/billing/local-payments` | Owner | `Idempotency-Key` required | Submit Local Bank/KBZPay/WavePay QR slip (`FR-002`) |
| `POST` | `/v1/admin/payments/:id/decision` | Platform Admin | `Idempotency-Key` required | Approve/Reject slip + atomic credit grant + audit (`FR-002`, `FR-008`) |
| `POST` | `/v1/uploads/multipart/init` | Member+ | 20 req/min | Issue R2 pre-signed multipart upload URLs (`FR-003`) |
| `POST` | `/v1/jobs` | Member+ | `Idempotency-Key` required | Reserve credits & enqueue Gemini+TTS recap job (`FR-004`) |
| `GET` | `/v1/jobs/:id/stream` | Member+ (tenant) | SSE (Heartbeat 15s) | Real-time progress stages & bundle download URL (`FR-004`) |
| `POST` | `/v1/jobs/:id/segments/:seg_id/regenerate` | Member+ (tenant) | `Idempotency-Key` required | Regenerate single segment TTS with micro-credit (`FR-006`) |
| `POST` | `/v1/telemetry/events` | Member+ | 60 req/min | PII-free `object_action` analytics (`video_export_completed`) |

### 5.2 Gemini Structured JSON Output Contract (`recap_edl_v1`)
```json
{
  "schema_version": "1.0",
  "language": "my",
  "title": "Suggested Recap Title",
  "total_source_duration_ms": 7420000,
  "segments": [
    {
      "sequence_index": 1,
      "source_start_ms": 124500,
      "source_end_ms": 139200,
      "narration_text": "ဇာတ်လမ်းအစမှာပဲ အဓိကဇာတ်ကောင်ဟာ...",
      "emotion_tone": "suspense",
      "scene_summary": "Protagonist enters abandoned warehouse"
    }
  ]
}
```
*Invariant:* Go worker validates `0 <= source_start_ms < source_end_ms <= total_source_duration_ms` and passes the bundle to `recap-core`, which splits any segment exceeding `max_clip_ms` (default `4000ms`) into copyright-safe micro-cuts.

---

## 6. Concurrency, Resilience & Zero-Downtime Migrations

### 6.1 Concurrency & Locking Matrix
| Resource / Operation | Concurrency Strategy | Protection Against |
| :--- | :--- | :--- |
| **Credit Reserve / Settle / Refund** | `SELECT ... FOR UPDATE` on `credit_wallets` + `CHECK (balance_credits >= 0)` | Double-spend race conditions, negative balances |
| **Payment Slip Approval** | Optimistic lock (`WHERE id=$1 AND status='pending_verification'`) + `idempotency_keys` | Double-crediting same QR slip by two admins |
| **Asynq Job Execution** | Distributed Redis lock + DB `status` state-machine guard (`queued -> processing -> completed/failed`) | Duplicate Gemini API billing on worker retries |
| **Local 4K Export** | Checkpointed segment cache on device storage + thermal state listener | Crash/overheat losing 100% render progress |

### 6.2 Caching, Circuit Breakers & Observability
- **Redis Cache Keys:** `entitlement:{tenant_id}` (TTL `60s`, invalidated immediately on subscription/plan mutation), `ratelimit:{ip}:{route}` (sliding window).
- **External API Circuit Breakers:** Gemini API & TTS clients enforce `30s–120s` timeouts, exponential backoff with jitter (max 3 retries on `429`/`5xx`), and dead-letter queue (`asynq:dead`) triggering automatic credit refund.
- **Health & Logging:** `/health/live` (process alive) vs `/health/ready` (PG + Redis ping). Structured JSON logs with `request_id`, `tenant_id`, `job_id` — zero raw email/phone/script text/API keys.

### 6.3 Zero-Downtime Migration Strategy (Expand-and-Contract)
1. **Expand:** Add nullable columns/tables and `CREATE INDEX CONCURRENTLY` (never lock hot tables).
2. **Dual-Write & Chunked Backfill:** Write to both old and new columns in batches of `1,000` rows with `50ms` sleep.
3. **Read Cutover:** Switch Go repository queries to new columns behind a feature flag.
4. **Contract:** Drop deprecated columns/constraints only after 72h clean telemetry; keep reversible down-migration scripts for every release.
