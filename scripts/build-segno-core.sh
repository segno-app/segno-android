#!/usr/bin/env bash
# Builds segno-core-ffi native libraries (host JVM + Android arm64-v8a) and regenerates Kotlin UniFFI bindings.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CORE_REPO="${SEGNO_CLIENT_DIR:-$ROOT/../segno-client}"
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"

if [[ ! -d "$CORE_REPO/segno-core-ffi" ]]; then
  echo "error: segno-client checkout not found at $CORE_REPO (set SEGNO_CLIENT_DIR)" >&2
  exit 1
fi

echo "Building host segno-core-ffi (for JVM unit tests)..."
cargo build --manifest-path "$CORE_REPO/Cargo.toml" -p segno-core-ffi

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)}}"
if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
  echo "error: Android NDK not found (set ANDROID_NDK_HOME or install under $ANDROID_HOME/ndk)" >&2
  exit 1
fi

LINKER="$(ls "$NDK_DIR"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android*-clang | sort -V | tail -n 1)"
SYSROOT="$(rustc --print sysroot)"
CARGO_DIR="${CARGO_HOME:-$HOME/.cargo}"
REMAP_FLAGS="--remap-path-prefix=$CARGO_DIR=/cargo --remap-path-prefix=$CORE_REPO=/segno-client --remap-path-prefix=$SYSROOT=/rustc --remap-path-prefix=$HOME=/build -C strip=symbols"
echo "Building Android arm64-v8a libsegno_core_ffi.so using $LINKER..."
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$LINKER" \
RUSTFLAGS="${RUSTFLAGS:+$RUSTFLAGS }$REMAP_FLAGS" \
  cargo build --release --target aarch64-linux-android --manifest-path "$CORE_REPO/Cargo.toml" -p segno-core-ffi

mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a"
cp "$CORE_REPO/target/aarch64-linux-android/release/libsegno_core_ffi.so" \
   "$ROOT/app/src/main/jniLibs/arm64-v8a/libsegno_core_ffi.so"
echo "Installed $ROOT/app/src/main/jniLibs/arm64-v8a/libsegno_core_ffi.so"
