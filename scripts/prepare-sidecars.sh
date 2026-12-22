#!/usr/bin/env bash
# Bundles local ffmpeg & ffprobe binaries into Tauri v2 externalBin sidecar naming format
# (`binaries/ffmpeg-<target-triple>`, `binaries/ffprobe-<target-triple>`).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BIN_DIR="$ROOT_DIR/apps/desktop/src-tauri/binaries"
mkdir -p "$BIN_DIR"

TARGET_TRIPLE="${1:-$(rustc -vV | awk '/host:/ { print $2 }')}"
if [ -z "$TARGET_TRIPLE" ]; then
  echo "ERROR: could not detect Rust target triple" >&2
  exit 1
fi

EXT=""
case "$TARGET_TRIPLE" in
  *windows*) EXT=".exe" ;;
esac

for TOOL in ffmpeg ffprobe; do
  SRC="$(command -v "$TOOL" || true)"
  if [ -z "$SRC" ] && [ -x "/opt/homebrew/bin/$TOOL" ]; then
    SRC="/opt/homebrew/bin/$TOOL"
  fi
  if [ -z "$SRC" ]; then
    echo "ERROR: $TOOL not found in PATH or /opt/homebrew/bin" >&2
    exit 1
  fi
  DEST="$BIN_DIR/${TOOL}-${TARGET_TRIPLE}${EXT}"
  cp "$SRC" "$DEST"
  chmod +x "$DEST"
  echo "Bundled sidecar: $DEST"
done

echo "Sidecar binaries ready for target: $TARGET_TRIPLE"
