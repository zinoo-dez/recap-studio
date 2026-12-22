#!/usr/bin/env bash
# Builds shared Rust `crates/recap-core` native binaries for Android (cargo-ndk) & iOS (XCFramework).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

echo "==> Verifying recap-core before cross-compilation..."
cargo test -p recap-core -- --test-threads=2

if command -v cargo-ndk >/dev/null 2>&1; then
  echo "==> Building Android JNI shared libraries (arm64-v8a, armeabi-v7a)..."
  cargo ndk \
    -t arm64-v8a \
    -t armeabi-v7a \
    -o apps/android/app/src/main/jniLibs \
    build -p recap-core --release
else
  echo "==> Skipping Android .so build (install with: cargo install cargo-ndk)"
fi

if [[ "$(uname -s)" == "Darwin" ]] && command -v xcodebuild >/dev/null 2>&1; then
  echo "==> Building iOS static archives (aarch64-apple-ios & aarch64-apple-ios-sim)..."
  rustup target add aarch64-apple-ios aarch64-apple-ios-sim >/dev/null 2>&1 || true
  cargo build -p recap-core --release --target aarch64-apple-ios
  cargo build -p recap-core --release --target aarch64-apple-ios-sim
else
  echo "==> Skipping iOS archive build (requires macOS + Xcode)"
fi

echo "==> Done."
