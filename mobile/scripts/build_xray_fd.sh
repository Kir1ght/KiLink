#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to an Android NDK r28c directory}"
compiler="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
out=app/src/main/jniLibs/arm64-v8a
mkdir -p "$out"
"$compiler" -std=c17 -O2 -Wall -Wextra -Werror -fPIE -pie -fstack-protector-strong \
    -D_FORTIFY_SOURCE=2 -Wl,-z,relro,-z,now,-z,max-page-size=16384 -Wl,--build-id=sha1 -s \
    app/src/main/cpp/xray_fd.c -o "$out/libxray_fd.so"
