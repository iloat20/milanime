#!/usr/bin/env bash
# 交叉编译 phono-core JNI 桥（仅 arm64-v8a；phono-core SDK 只提供 Android ARM64）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
NDK_VER="$(sed -nE 's/.*ndkVersion[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' app/build.gradle.kts | head -1)"
if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -n "$SDK_ROOT" ] && [ -n "$NDK_VER" ]; then
  export ANDROID_NDK_HOME="$SDK_ROOT/ndk/$NDK_VER"
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "错误：找不到 Android NDK，请设置 ANDROID_NDK_HOME 或 ANDROID_HOME" >&2
  exit 1
fi
MIN_SDK="$(sed -nE 's/.*minSdk[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' app/build.gradle.kts | head -1)"
MIN_SDK="${MIN_SDK:-26}"
ABI_DIR="app/src/main/jniLibs/arm64-v8a"
CORE="$ABI_DIR/libphono_core.so"
if [ ! -f "$CORE" ]; then
  echo "错误：缺少 $CORE，请先运行 bash scripts/fetch-repo-assets.sh" >&2
  exit 1
fi
CLANG="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/bin/aarch64-linux-android*-clang' | sort -V | tail -1)"
if [ -z "$CLANG" ]; then
  CLANG="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name 'aarch64-linux-android*-clang' | sort -V | head -1)"
fi
[ -n "$CLANG" ] || { echo "错误：NDK 中找不到 aarch64 clang" >&2; exit 1; }
# libphono_core.so 动态依赖 libc++_shared.so（SDK 未附带，取自与 phono-core 构建一致的 NDK 平台库）
CXX_SHARED="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so' | sort -V | tail -1)"
if [ -n "$CXX_SHARED" ] && [ ! -f "$ABI_DIR/libc++_shared.so" ]; then
  cp "$CXX_SHARED" "$ABI_DIR/libc++_shared.so"
  chmod 755 "$ABI_DIR/libc++_shared.so"
fi
OUT="$ABI_DIR/libmilanime_phono.so"
"$CLANG" -shared -fPIC -O2 -std=c11 \
  -I app/src/main/cpp \
  app/src/main/cpp/phono_jni.c \
  -L "$ABI_DIR" -lphono_core \
  -Wl,-soname,libmilanime_phono.so \
  -o "$OUT"
chmod 755 "$OUT"
ls -lh "$OUT" "$CORE"
