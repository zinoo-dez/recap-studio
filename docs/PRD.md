# Product Requirements Document (PRD) — RecapStudio

> **Product:** RecapStudio (Native Mobile Android/iOS + Desktop macOS/Windows Movie Recap Engine)  
> **Stage:** Phase 1 — Production Architecture & Planning (`NOW` Scope)  
> **Author:** Principal Product Manager & Product Owner  

---

## 1. Problem Statement & Job-to-be-Done (JTBD)

### The Core Problem
YouTube, TikTok နဲ့ Facebook Movie Recap Creator တွေဟာ Gemini Free/ChatGPT နဲ့ Script ထုတ်နိုင်ပေမယ့် **2–5 နာရီရှည်တဲ့ 4K ဇာတ်ကားဖိုင်ကြီး (7GB–12GB)** တစ်ကားကို တကယ့် Recap ဗီဒီယိုဖြစ်အောင် ဖန်တီးဖို့:
1. ဇာတ်ကားထဲက အခန်းတွေကို CapCut/Premiere မှာ ၃–၆ နာရီကြာ ကိုယ်တိုင်လိုက်ဖြတ်ရခြင်း၊
2. Copyright ID Strike မထိအောင် Clip တိုင်းကို ၃–၅ စက္ကန့်ဖြတ်၊ Flip/Zoom/Speed ချိန်ရခြင်း၊
3. မြန်မာ TTS အသံဖိုင်ထုတ်ပြီး Timeline နဲ့ ပြန် Sync လုပ်၊ Subtitle ပြန်ကပ်ရခြင်း၊
4. 8GB ဖိုင်ကြီးကို Cloud App တွေဆီ Upload တင်ရင် မြန်မာအင်တာနက်လိုင်းနဲ့ ၁ နာရီကျော်ကြာပြီး Fail ဖြစ်တတ်ခြင်း စတဲ့ Pain Points တွေကို နေ့စဉ်ကြုံနေရပါတယ်။

### Primary JTBD
> **When** I have a 2–5 hour 4K movie file on my phone or desktop, **I want to** automatically turn it into a copyright-safe, naturally narrated Burmese/English movie recap video within 15–20 minutes without uploading 8GB raw files, **so I can** publish 5x more videos per week and grow ad/page revenue without hiring a full-time video editor.

---

## 2. 5-Risk Validation Gate

| Risk Dimension | Key Risk | Production Mitigation |
| :--- | :--- | :--- |
| **1. Value Risk** | User တွေက Gemini Free နဲ့ နှိုင်းယှဉ်ပြီး Script သက်သက်အတွက် ပိုက်ဆံမပေးချင်ခြင်း။ | Script သက်သက်မဟုတ်ဘဲ **Auto Scene Sync + Copyright-Safe Cut + Burmese TTS + 1-Click 4K Local Export** ကို အဓိက Value အဖြစ် ပေးမည်။ |
| **2. Usability Risk** | ဖုန်းသုံးသူ (Mobile-first `360px+`) တွေအတွက် Timeline/Export UI ရှုပ်ထွေးခြင်း၊ မြန်မာ Unicode ဖောင့်ပျက်ခြင်း။ | Mobile-first 3-step guided flow + HarfBuzz/CoreText/Skia Myanmar Unicode shaping + `Noto Sans Myanmar` enforcing။ |
| **3. Feasibility Risk** | 8GB 4K ဖိုင်ကို ဖုန်းပေါ်မှာ Process လုပ်ရင်း OOM Crash / Thermal Throttling ဖြစ်ခြင်း။ | **Hybrid Proxy Architecture**: Local Hardware Decoder (`Media3`/`AVFoundation`/Hardware FFmpeg) ဖြင့် Audio/360p proxy (~30–80MB) သာ Cloud ပို့ပြီး Local မှာ Stream-based 4K Render လုပ်မည်။ |
| **4. Viability & Margin Risk** | 5-hour ဗီဒီယိုတွေကို Unlimited ပေးမိရင် Gemini API + TTS COGS ကြောင့် Gross Margin ရှုံးခြင်း။ | **Atomic Credit Ledger** စနစ် (၁ မိနစ် source duration = X credits / SRT fast-path 50% discount) + Hard Monthly Quotas ဖြင့် Gross Margin `>= 65%` ထိန်းမည်။ |
| **5. Abuse & Trust Risk** | Account sharing, API key theft, double-spend race conditions, Copyright/DMCA legal exposure။ | Server-side API keys only, `SELECT ... FOR UPDATE` ledger locking, 24h auto-purge ephemeral R2 proxies, User-owned local media processing (no pirated movie hosting on our servers)။ |

---

## 3. SaaS Pricing Tiers & Unit Economics

| Plan | Monthly Price | Included Credits | Key Entitlements & Hard Quotas | Payment Methods |
| :--- | :--- | :--- | :--- | :--- |
| **Free Trial** | \$0 | 30 Credits *(~1 movie up to 120 min)* | 720p Export (Watermark), 1 concurrent job, SRT fast-path allowed | None |
| **Creator Pro** | \$19 / mo *(~MMK equivalent)* | 450 Credits / mo *(~12–15 movies)* | 1080p/4K Export (No Watermark), Copyright-Safe Engine, Burmese Natural TTS, Desktop + Mobile sync, 2 concurrent jobs | Stripe Card + Local Bank/KBZPay/WavePay QR Slip Verification |
| **Studio Team** | \$59 / mo | 1,800 Credits / mo *(~50–60 movies)* | Multi-seat Workspace (up to 5 editors), Custom Brand Intro/Outro & Subtitle Presets, Priority Queue, 5 concurrent jobs | Stripe + Local Bank/QR Invoice |

- **Credit Burn Formula (Deterministic):**
  - **SRT + Audio Fast-Path:** `1 Credit / 5 mins` of source video + `1 Credit / 1,000 TTS characters`.
  - **Full Visual Proxy Path (No SRT):** `1 Credit / 2 mins` of source video + `1 Credit / 1,000 TTS characters`.
- **Unit Economics Target:** Avg COGS per 2-hour recap (Gemini API + TTS + R2 ephemeral) <= \$0.35; Revenue per recap credit bundle ≈ \$1.25–\$1.50 → **Gross Margin ~70%+**.

---

## 4. North Star Metric & Guardrail Metrics

- **North Star Metric:** **Weekly Exported Recap Videos (`video_export_completed`)** per active paid workspace.
- **Secondary Activation Metric:** `% of new signups completing their first local 1080p/720p export within 48 hours` (Target: `>= 40%`).
- **Mandatory Guardrail Metrics:**
  - **Local Export Crash / OOM Rate:** `< 1.0%` across 2–5h 4K files.
  - **AI Job p95 Processing Latency (Proxy Ready → Bundle Ready):** `<= 180 seconds` for a 2-hour movie.
  - **Credit Ledger Mismatch Count:** `0` (Strict double-entry invariant).
  - **Gross Margin per Active Tier:** `>= 65%`.

---

## 5. Goals & Explicit Non-Goals (Scope Defense)

### Goals (`NOW` — Release 1)
- End-to-end **Hybrid Proxy Pipeline** on Desktop (Tauri v2) and Native Mobile (Android Kotlin first, iOS Swift second) backed by shared Rust `recap-core`.
- **Go Cloud Backend** with PostgreSQL atomic credit ledger, Stripe + Local Bank/QR manual slip verification workflow, R2 24h ephemeral proxy storage, and Gemini + TTS Asynq worker.
- **Copyright-Safe Auto-Cut Engine** (max 3–5s clip cap, subtle flip/zoom/color shift, audio ducking) + **Myanmar Unicode Subtitle Burn-in**.

### Explicit Non-Goals (Out of Scope for Release 1)
- **NO** hosting, streaming, or downloading copyrighted movies on RecapStudio servers (users strictly supply their own local files).
- **NO** direct YouTube/TikTok OAuth auto-publish API in Release 1 (Export to device/folder only; auto-publish deferred to `NEXT`).
- **NO** custom AI voice cloning or lip-sync dubbing in Release 1 (deferred to `LATER`).
- **NO** web-browser-only 4K video rendering (WebAssembly/Browser RAM limits cannot reliably handle 8GB 4K files).

---

## 6. Personas & RBAC Permission Matrix

| Role | Scope Boundary | Projects & Jobs | Credit Ledger & Billing | Workspace Members | Platform Admin |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Guest** | Public only | None | View pricing | None | None |
| **Creator / Editor** | `workspace_id` (own/assigned) | Create, Read, Update, Delete own projects; Run AI jobs | Read balance only | Read members | None |
| **Workspace Owner** | `workspace_id` (full tenant) | Full CRUD on workspace projects | Subscribe, Submit QR slip, Top-up credits, Read ledger | Invite, Remove, Change roles | None |
| **Platform Admin** | Platform-wide | Read job telemetry (no raw media access) | Approve/Reject Local QR payment slips, Manual credit adjustments (audited) | Suspend abusive workspaces | Full audited access |

---

## 7. Functional Requirements (`FR-*`) & INVEST User Stories (`STORY-*`)

### FR-001 / STORY-001: Auth, Workspace Isolation & Device Sessions
- **Story:** As a **Creator**, I want to sign up and log in across my Android/iOS phone and Desktop app using one account, so my credits and `.recap` project bundles stay synced securely.
- **Acceptance Criteria:**
  - **Given** a valid email/password or Google OAuth sign-in, **When** authenticated, **Then** the API issues a short-lived JWT (15m) + rotating refresh token bound to `device_id` and default personal `workspace_id`.
  - **Given** a user from Workspace A requesting a project/job belonging to Workspace B, **When** calling any `/v1/projects/*` or `/v1/jobs/*` endpoint, **Then** the API returns `404`/`403` and logs zero cross-tenant data.

### FR-002 / STORY-002: Subscription Plans, Local QR Payment & Atomic Credit Ledger
- **Story:** As a **Workspace Owner**, I want to subscribe via Stripe or upload a Local Bank/KBZPay/WavePay transfer slip and see my exact credit balance and transaction history, so I can run recap jobs reliably.
- **Acceptance Criteria:**
  - **Given** a Workspace Owner submits a bank slip with an `Idempotency-Key`, **When** submitted twice concurrently, **Then** only one `payment_submissions` record (`pending_verification`) is created.
  - **Given** a Platform Admin approves a verified payment slip, **When** confirmed, **Then** `subscriptions.status` transitions to `active`, credits are atomically credited in `credit_ledger`, and an immutable `audit_logs` entry is written.
  - **Given** a user with `5` credits attempts a job requiring `25` credits, **When** starting the job, **Then** the API rejects with `402 Payment Required` (`INSUFFICIENT_CREDITS`) and zero Gemini API calls are made.

### FR-003 / STORY-003: Local Hardware Proxy Extraction & Resumable R2 Upload
- **Story:** As a **Creator** with an 8GB 4K 3-hour movie on my phone/desktop, I want the app to extract a tiny proxy locally and upload it reliably even on unstable mobile internet, so I never wait hours uploading 8GB.
- **Acceptance Criteria:**
  - **Given** a local 4K video (2–5h, up to 12GB), **When** starting proxy generation, **Then** the native hardware engine extracts Mono Audio + optional 360p 0.5–1fps proxy (`<= 100MB`) without exceeding device RAM limits.
  - **Given** network drops at 60% upload, **When** connectivity returns, **Then** the Rust chunk uploader resumes from the last acknowledged chunk using R2 multipart pre-signed URLs.

### FR-004 / STORY-004: Gemini Structured EDL Generation & Burmese/English TTS Pipeline
- **Story:** As a **Creator**, I want the AI worker to generate a natural Burmese (or English) movie recap script with exact millisecond timestamps and matching studio voice-over, so I don't have to write scripts or sync voice manually.
- **Acceptance Criteria:**
  - **Given** an uploaded proxy + user style preset (`Dramatic Burmese`, `Suspense`, `Comedy`, `English`), **When** the Asynq worker processes the job, **Then** credits are reserved atomically beforehand, Gemini returns schema-validated JSON EDL (`source_start_ms`, `source_end_ms`, `narration_text`), and TTS audio is generated per segment.
  - **Given** the Gemini or TTS API fails permanently after retries, **When** the job moves to `failed`, **Then** reserved credits are **automatically refunded** via a compensating `credit_ledger` entry and SSE notifies the client.

### FR-005 / STORY-005: Shared Rust EDL Aligner & Copyright-Safe Cut Planner
- **Story:** As a **Creator**, I want every narrated segment to automatically split long clips into 3–5 second copyright-safe micro-cuts with subtle visual transforms, so my channel avoids automated Content ID claims.
- **Acceptance Criteria:**
  - **Given** a TTS segment lasting `12,400 ms` mapped to a single source scene, **When** processed by `recap-core`, **Then** it splits into `3–4` sub-cuts (`<= 4,000 ms` each) with configurable jump-cuts, subtle horizontal flip/zoom (`1.04x`), and original audio mute/ducking metadata.
  - **Given** invalid or out-of-bounds timestamps (`source_end_ms > video_duration_ms`), **When** validated by `recap-core`, **Then** they are deterministically clamped or rejected with typed errors (zero panics).

### FR-006 / STORY-006: Interactive Recap Script & Timeline Review (Mobile & Desktop)
- **Story:** As a **Creator**, I want to tweak any narration sentence, regenerate a single clip's TTS, or adjust subtitle styling before final export, so I maintain full creative control.
- **Acceptance Criteria:**
  - **Given** a completed AI bundle downloaded to the device, **When** the user edits segment #4's Burmese text and clicks "Regenerate Clip Audio", **Then** only segment #4 is re-synthesized (deducting micro-credits only for that segment) and the timeline re-aligns immediately (`INP <= 200ms`).

### FR-007 / STORY-007: Local 4K Hardware Cutting, Myanmar Subtitle Burn-in & Export
- **Story:** As a **Creator**, I want to export my finished recap in 16:9 (YouTube 1080p/4K) or 9:16 (TikTok/Reels) directly on my device with crisp Myanmar Unicode subtitles, so it is ready to upload immediately.
- **Acceptance Criteria:**
  - **Given** a finalized `.recap` project and local original 4K file, **When** clicking Export, **Then** Desktop uses hardware FFmpeg (`NVENC`/`VideoToolbox`/`QSV` with `libx264` fallback) and Mobile uses `Media3 Transformer` / `AVFoundation` with background task persistence.
  - **Given** Burmese Unicode text with stacked consonants and medials, **When** burned into the exported video, **Then** zero tofu boxes (`□`) or broken reordering appear.

### FR-008 / STORY-008: Ephemeral Media Privacy & Admin Audit Trail
- **Story:** As a **Workspace Owner / Platform Admin**, I want temporary uploaded proxies and TTS bundles automatically deleted from cloud storage after 24 hours and all financial/admin actions audited, so user data stays private and compliant.
- **Acceptance Criteria:**
  - **Given** a proxy or bundle stored in Cloudflare R2, **When** 24 hours elapse, **Then** R2 lifecycle rules permanently purge the object and DB references mark `media_purged_at`.
  - **Given** any Admin credit adjustment or payment approval, **When** executed, **Then** an immutable `audit_logs` record captures `actor_id`, `workspace_id`, `action`, `reason`, `before_state`, `after_state`, and `request_id`.

---

## 8. UI, Accessibility & PII-Safe Analytics Matrix

- **UI States (Mandatory across Desktop & Mobile):**
  - **Loading / Optimistic (`INP <= 200ms`):** Live SSE stage progress bar (`Extracting Proxy` → `Uploading` → `Analyzing Story` → `Synthesizing Voice` → `Rendering 4K`).
  - **Offline / Interrupted Recovery:** Resumable chunk upload & checkpointed local render resume without losing credits.
  - **WCAG 2.2 AA & Bilingual (`en`/`my`):** Keyboard-accessible Desktop timeline (`Space`, `J/K/L`, `Cmd+K`), `>= 24x24px` touch targets on Mobile, Myanmar text line-height `1.6` to prevent vertical clipping.
- **PII-Safe Analytics Events (`object_action` — zero raw email/phone/script text):**
  - `proxy_extracted` (`duration_sec`, `codec`, `platform`, `elapsed_ms`)
  - `recap_job_started` (`mode: srt|visual`, `language`, `credits_reserved`)
  - `recap_job_completed` (`elapsed_ms`, `segments_count`, `credits_settled`)
  - `video_export_completed` (`aspect_ratio`, `resolution`, `hw_encoder`, `elapsed_ms`)
  - `subscription_activated` (`plan_code`, `provider: stripe|local_qr`)

---

## 9. Now / Next / Later Outcome Roadmap

- **NOW (Release 1 — Production Core):** `FR-001` through `FR-008` — Rust `recap-core`, Go Backend + Credit Ledger + Gemini/TTS Pipeline, Desktop (Tauri v2), Android Native (Kotlin + Media3), iOS Native (Swift + AVFoundation).
- **NEXT (Growth & Retention):** Direct YouTube/TikTok draft upload OAuth, custom team subtitle templates, multi-voice character dialogue mode, automated thumbnail generator.
- **LATER (Expansion):** AI background music scoring, batch-folder overnight processing (Desktop), enterprise API for media agencies.
