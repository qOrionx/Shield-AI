#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GO_DIR="$ROOT/core-go"
JNILIBS="$ROOT/app/src/main/jniLibs/arm64-v8a"
NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/android-ndk-r26d}"
HOST="$([ "$(uname)" = Darwin ] && echo darwin-x86_64 || echo linux-x86_64)"
CC="$NDK/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android29-clang"

if [[ ! -x "$CC" ]]; then
    echo "NDK clang not found: $CC" >&2
    exit 1
fi

mkdir -p "$JNILIBS"

echo "==> Building libavtoshield.so (Go c-shared, android/arm64)..."
cd "$GO_DIR"
# The scheduler of Go watches running threads every 20 microseconds and slows down only after 50 idle rounds: on a
# phone that is hundreds of wakeups a second for nothing. One millisecond is enough for network code.
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PROC="$(go env GOROOT)/src/runtime/proc.go"
OVERLAY=()
if [[ "$(grep -cE 'delay = 20$|else if idle > 50 [{]' "$PROC")" == 3 ]]; then
    sed -e 's/delay = 20$/delay = 1000/' -e 's/else if idle > 50 {/else if idle > 2 {/' "$PROC" > "$WORK/proc.go"
    printf '{"Replace":{"%s":"%s"}}' "$PROC" "$WORK/proc.go" > "$WORK/overlay.json"
    OVERLAY=(-overlay "$WORK/overlay.json")
else
    echo "warning: unknown version of Go, building with its usual scheduler" >&2
fi

CGO_ENABLED=1 \
GOOS=android \
GOARCH=arm64 \
CC="$CC" \
CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
go build ${GO_TAGS:+-tags "$GO_TAGS"} ${OVERLAY[@]+"${OVERLAY[@]}"} -buildmode=c-shared -trimpath -ldflags="-s -w -checklinkname=0" \
    -o "$JNILIBS/libavtoshield.so" ./cmd/cshared

echo "==> Building libavtoshield_jni.so (JNI bridge, android/arm64)..."
"$CC" -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
    -I"$JNILIBS" \
    "$ROOT/app/src/main/jni/jni_bridge.c" \
    -L"$JNILIBS" -lavtoshield -llog \
    -Wl,-rpath,'$ORIGIN' \
    -o "$JNILIBS/libavtoshield_jni.so"

echo "==> Building libroottun.so (root helper, android/arm64)..."
"$CC" -O2 -Wall -fPIE -pie -s -Wl,-z,max-page-size=16384 "$ROOT/app/src/main/native/roottun.c" -o "$JNILIBS/libroottun.so"

# Remove generated Go header from jniLibs so APK packaging stays clean.
rm -f "$JNILIBS/libavtoshield.h"

ls -lh "$JNILIBS"
