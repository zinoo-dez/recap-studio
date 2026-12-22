#!/usr/bin/env bash
# Starts Vite dev server on 127.0.0.1:1420 and launches the native Tauri v2 RecapStudio window.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR/apps/desktop"

npm run dev &
VITE_PID=$!
trap 'kill $VITE_PID 2>/dev/null || true' EXIT

# Wait until Vite is listening on 127.0.0.1:1420
for _ in $(seq 1 30); do
  if curl -fsS http://127.0.0.1:1420 >/dev/null 2>&1; then
    break
  fi
  sleep 0.3
done

cd "$ROOT_DIR"
cargo run -j 2 --bin recap-desktop
