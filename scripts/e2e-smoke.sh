#!/usr/bin/env bash
# End-to-End Polyglot Smoke Verification Suite for RecapStudio
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

echo "=== [1/5] Rust Core + Desktop Real FFmpeg GPU Virtual Splitting E2E ==="
cargo test --workspace -- --test-threads=2
cargo clippy --workspace --all-targets -- -D warnings

echo "=== [2/5] Go Backend Vet, Build & Race-Detector Security/Billing Tests ==="
(cd services && go vet ./... && go build ./... && go test -race -p 2 ./...)

echo "=== [3/5] Desktop Vitest + RTL, Strict TypeScript & Vite Production Build ==="
(cd apps/desktop && npm test && npm run build)

echo "=== [4/5] iOS Swift 6 Core & AVFoundation Tests ==="
if command -v swift >/dev/null 2>&1; then
  (cd apps/ios && swift test)
else
  echo "Skipping swift test (macOS/Swift not installed)"
fi

echo "=== [5/5] Anti-AI-Slop UI Gate ==="
if grep -rnE "Sparkles|bg-clip-text|text-transparent|animate-ping|animate-pulse|hover:-translate-y|hover:scale|from-purple|via-violet|blur-2xl|blur-3xl|border-t-4|border-l-4|tracking-widest|shadow-\[0_0_|rounded-full" apps/desktop/src; then
  echo "ERROR: Banned AI-slop UI pattern detected!"
  exit 1
fi

echo "=== ALL_E2E_SMOKE_CHECKS_PASSED ==="
