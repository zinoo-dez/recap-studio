# RecapStudio

Production-grade cross-platform **4K Movie Recap Studio** (Desktop macOS/Windows via Tauri v2 + Rust + React 19, Go Cloud Backend, Shared Rust Core, and Native Mobile Android/iOS) engineered for **Burmese (`my-MM`)** & English viral movie recaps.

## Highlights
- **Single-Pass Virtual Splitting Engine (Rust + FFmpeg GPU):** Processes 2–5 hour 4K movies (7–12 GB) with O(1) fast-seek, VideoToolbox/NVENC/QSV/VAAPI hardware encoding, and zero intermediate temp clips.
- **Full-Part & Viral Highlights Modes:** Auto-Split by duration, 720p/1080p Lanczos sharp scaling, 9:16 blurred-background center-fit (`boxblur=24:4`) & 16:9 widescreen, top-corner Burmese Part Badges (`အပိုင်း (၁) / ၁၀`), and programmatic `ffprobe` verification.
- **Burmese AI Pipeline:** Gemini 3.5 Flash Lite multimodal grounding (audio + 480px keyframes + embedded/YouTube captions), structured `StoryMemory` character continuity across Parts `1..50`, `-14 LUFS` native Burmese Neural TTS (`Nilar`/`Thiha`), Myanmar Unicode CoreText/ASS subtitle burn-in, `.srt` sidecars, and `recap_script_full.md`.
- **YouTube Link Ingest:** Strict HTTPS allowlist + SSRF-hardened `yt-dlp` ingest with live download progress, instant cancel, and automatic caption extraction.
- **3-Tier Hybrid AI Assistant:** External OKF v2 bilingual knowledge base (`$0`, `<10ms`), Local Hybrid RAG (`RRF k=60`), Tier 3 HITL confirmation cards (300s TTL), PII redaction, and Markdown exfiltration guard.
- **Hardened Go Cloud Backend:** Argon2id + rotating refresh JWT, AES-256-GCM PII encryption, `SELECT FOR UPDATE` double-entry credit ledger, `FOR UPDATE SKIP LOCKED` outbox lease + DLQ, PostgreSQL `LISTEN/NOTIFY` SSE, Redis-backed rate limiting, R2 SigV4 `DELETE`, and Prometheus `/metrics`.

## Quick Verification
```bash
./scripts/e2e-smoke.sh
```

## Run Desktop Studio Locally
```bash
./scripts/run-desktop.sh
```
