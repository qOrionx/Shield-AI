#!/usr/bin/env bash
# Builds the Rust core, the JNI bridge and the root helper for android/arm64.
# Needs Rust (rustup or the archive of rust-lang.org) with the target aarch64-linux-android, and NDK r26d.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CORE="$ROOT/core-rs"
JNILIBS="$ROOT/app/src/main/jniLibs/arm64-v8a"
NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/android-ndk-r26d}"
HOST="$([ "$(uname)" = Darwin ] && echo darwin-x86_64 || echo linux-x86_64)"
BIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
CC="$BIN/aarch64-linux-android29-clang"
[[ -x "$CC" ]] || { echo "NDK clang not found: $CC" >&2; exit 1; }

"$CORE/fetch_engine.sh"

echo "==> Building libavtoshield.so (Rust, android/arm64)..."
cd "$CORE"
export CC_aarch64_linux_android="$CC" CXX_aarch64_linux_android="$CC++" AR_aarch64_linux_android="$BIN/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC"
export RUSTFLAGS="${RUSTFLAGS:---cap-lints warn}"
TARGET="${CARGO_TARGET_DIR:-$CORE/target}"
cargo build --locked --release --target aarch64-linux-android --target-dir "$TARGET"
mkdir -p "$JNILIBS"
cp "$TARGET/aarch64-linux-android/release/libavtoshield.so" "$JNILIBS/"

echo "==> Building libavtoshield_jni.so (JNI bridge)..."
"$CC" -shared -fPIC -O2 -Wl,-z,max-page-size=16384 "$ROOT/app/src/main/jni/jni_bridge.c" \
    -L"$JNILIBS" -lavtoshield -llog -Wl,-rpath,'$ORIGIN' -o "$JNILIBS/libavtoshield_jni.so"

echo "==> Building libroottun.so (root helper)..."
"$CC" -O2 -Wall -fPIE -pie -s -Wl,-z,max-page-size=16384 "$ROOT/app/src/main/native/roottun.c" -o "$JNILIBS/libroottun.so"

ls -lh "$JNILIBS"
