#!/usr/bin/env bash
set -euo pipefail

# Build BeamSync Rust core for Android ABIs (cargo-ndk + uniffi-bindgen) and desktop.
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_LIBS_DIR="${ROOT_DIR}/android/app/src/main/jniLibs"
KOTLIN_OUT_DIR="${ROOT_DIR}/android/app/src/main/java"

echo "Building beamsync-core and beamsync-desktop for host..."
cargo build --manifest-path "${ROOT_DIR}/Cargo.toml"

if command -v cargo-ndk >/dev/null 2>&1; then
  echo "Building beamsync-core for Android ABIs..."
  mkdir -p "${JNI_LIBS_DIR}"
  cargo ndk \
    -t arm64-v8a \
    -t armeabi-v7a \
    -t x86_64 \
    -o "${JNI_LIBS_DIR}" \
    build --manifest-path "${ROOT_DIR}/core/Cargo.toml" --release
else
  echo "cargo-ndk not found; skipping Android .so build (install with: cargo install cargo-ndk)"
fi

if command -v uniffi-bindgen >/dev/null 2>&1; then
  echo "Generating Kotlin UniFFI bindings..."
  uniffi-bindgen generate "${ROOT_DIR}/core/src/beamsync.udl" \
    --language kotlin \
    --out-dir "${KOTLIN_OUT_DIR}"
else
  echo "uniffi-bindgen not found; skipping Kotlin binding generation"
fi
