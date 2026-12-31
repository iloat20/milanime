#!/usr/bin/env bash
# 交叉编译 Rust 引擎为 Android 多 ABI 动态库（arm64-v8a / armeabi-v7a / x86_64），并输出到 app/src/main/jniLibs
# 用法：在工程根目录执行 ./scripts/build-rust.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$ROOT/app/src/main/jniLibs"

# NDK 路径：优先用显式设置的 ANDROID_NDK_HOME，否则取 ANDROID_HOME/ndk/ 下最新版本
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  NDK_BASE="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/ndk"
  if [ -d "$NDK_BASE" ]; then
    # 取版本号排序最大的一个（ls -v 按自然版本序）
    ANDROID_NDK_HOME="$NDK_BASE/$(ls "$NDK_BASE" | sort -V | tail -1)"
  fi
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "错误：找不到 Android NDK，请设置 ANDROID_NDK_HOME 或 ANDROID_HOME" >&2
  exit 1
fi
export ANDROID_NDK_HOME

# 从 Gradle 读取 minSdk，显式传给 cargo-ndk，避免 NDK r30 生成不带 API level 的目标 triple
# （cargo-ndk 默认 -P 21；本项目 minSdk=26，应让 clang 目标为 aarch64-linux-android26）。
MIN_SDK="$(sed -nE 's/.*minSdk[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$ROOT/app/build.gradle.kts" | head -1)"
if [ -z "$MIN_SDK" ]; then
  echo "错误：无法从 app/build.gradle.kts 解析 minSdk" >&2
  exit 1
fi

cd "$ROOT/rust"
# 多 ABI：arm64-v8a 为真机主目标；armeabi-v7a 覆盖 32 位旧设备；x86_64 覆盖模拟器。
ABIS=(arm64-v8a armeabi-v7a x86_64)
for ABI in "${ABIS[@]}"; do
  # -t 指定 ABI；-P 显式 API level；-o 指定 jniLibs 输出目录（生成 <abi>/libmilanime.so）
  cargo ndk -t "$ABI" -P "$MIN_SDK" -o "$OUT_DIR" build --release
done

STAMP_TARGETS=()
for ABI in "${ABIS[@]}"; do
  SO="$OUT_DIR/$ABI/libmilanime.so"
  ls -lh "$SO"
  STAMP_TARGETS+=("$SO")
done
echo "构建完成：${STAMP_TARGETS[*]}"

bash "$ROOT/scripts/write-rust-stamp.sh" "${STAMP_TARGETS[@]}"
