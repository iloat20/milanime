#!/usr/bin/env bash
# 资产自举（v0.9.266 仓库瘦身后）：新克隆 / CI 上首次构建时补齐不入 Git 的词典、模型与预编译 Rust 原生库。
# 由 Gradle ensureRepoAssets 任务在资产缺失时调用；已有资产时 Gradle 会直接跳过本脚本。
# 本地已 clone 好的开发机通常不需要手动执行；需要时：bash scripts/bootstrap-assets.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

# 1) 词典 / 模型 / Rust 词库源数据 / PhonoP2C 模型与 arm64 原生库（从 Release 资产包恢复并校验 SHA-256）
if [ ! -f app/src/main/assets/dict/msime-pinyin.qj ] || \
   [ ! -f app/src/main/assets/dict/msime-bigram.bin ] || \
   [ ! -f app/src/main/assets/phono/manifest.json ] || \
   [ ! -f app/src/main/jniLibs/arm64-v8a/libphono_core.so ] || \
   [ ! -f app/src/main/jniLibs/arm64-v8a/libmilanime_phono.so ] || \
   [ ! -f app/src/main/jniLibs/arm64-v8a/libc++_shared.so ]; then
  echo "恢复仓库大资产（词典/模型/词库源数据/PhonoP2C）..."
  bash "$ROOT/scripts/fetch-repo-assets.sh"
fi

# 1.5) Phono JNI 包装库若缺失（如资产包只有 phono-core SDK 库），用 NDK 现场编译
if [ -f app/src/main/jniLibs/arm64-v8a/libphono_core.so ] && [ ! -f app/src/main/jniLibs/arm64-v8a/libmilanime_phono.so ]; then
  bash "$ROOT/scripts/build-phono.sh"
fi

# 2) Rust 原生库：缺失时现场交叉编译三个 ABI，并写入与当前源码一致的 rust-stamp
need_rust=0
for ABI in arm64-v8a armeabi-v7a x86_64; do
  if [ ! -f "app/src/main/jniLibs/$ABI/libmilanime.so" ]; then
    need_rust=1
  fi
done
# 资产包里的预编译 .so 来自 v0.9.266，Rust 源码更新后指纹会失配，同样需要现场重编。
if [ "$need_rust" = 0 ] && ! bash "$ROOT/scripts/verify-rust-lib.sh" >/dev/null 2>&1; then
  need_rust=1
fi

if [ "$need_rust" = 1 ]; then
  SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  NDK_VER="$(sed -nE 's/.*ndkVersion[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$ROOT/app/build.gradle.kts" | head -1)"

  # NDK：优先用已设置的 ANDROID_NDK_HOME；否则确认 $ANDROID_HOME/ndk/<ndkVersion> 存在，缺失就用 sdkmanager 安装
  if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -n "$SDK_ROOT" ] && [ -n "$NDK_VER" ] && [ ! -d "$SDK_ROOT/ndk/$NDK_VER" ]; then
    SDKMANAGER="$(command -v sdkmanager || true)"
    if [ -z "$SDKMANAGER" ] && [ -d "$SDK_ROOT/cmdline-tools" ]; then
      SDKMANAGER="$(find "$SDK_ROOT/cmdline-tools" -type f -name sdkmanager | sort | tail -1)"
    fi
    if [ -n "$SDKMANAGER" ]; then
      echo "安装 Android NDK $NDK_VER ..."
      (yes | "$SDKMANAGER" "ndk;$NDK_VER" >/dev/null) || "$SDKMANAGER" "ndk;$NDK_VER"
    fi
  fi

  # Rust Android 目标
  if command -v rustup >/dev/null 2>&1; then
    rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android >/dev/null
  fi

  # cargo-ndk
  if ! command -v cargo-ndk >/dev/null 2>&1; then
    echo "安装 cargo-ndk ..."
    cargo install cargo-ndk --locked
  fi

  echo "交叉编译 libmilanime.so（arm64-v8a / armeabi-v7a / x86_64）..."
  bash "$ROOT/scripts/build-rust.sh"
fi

echo "资产自举完成。"
