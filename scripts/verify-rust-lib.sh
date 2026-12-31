#!/usr/bin/env bash
# 校验入库的预编译 .so（arm64-v8a / armeabi-v7a / x86_64）与当前 Rust 源码/哈希一致，防止修改 Rust 后忘记重新交叉编译。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ABIS=(arm64-v8a armeabi-v7a x86_64)
ACTUAL_FP="$(bash "$ROOT/scripts/rust-source-fingerprint.sh")"
FAIL=0
for ABI in "${ABIS[@]}"; do
  SO="$ROOT/app/src/main/jniLibs/$ABI/libmilanime.so"
  STAMP="$SO.rust-stamp"
  if [[ ! -f "$SO" ]]; then
    echo "ERROR: 缺少 $SO，请先运行 ./scripts/build-rust.sh" >&2
    FAIL=1
    continue
  fi
  if [[ ! -f "$STAMP" ]]; then
    echo "ERROR: 缺少 $STAMP，请先运行 ./scripts/build-rust.sh 生成指纹" >&2
    FAIL=1
    continue
  fi
  STAMP_FP="$(sed -n 's/^rust_source_sha256=//p' "$STAMP" | head -1)"
  STAMP_SO_SHA="$(sed -n 's/^lib_sha256=//p' "$STAMP" | head -1)"
  STAMP_BYTES="$(sed -n 's/^lib_bytes=//p' "$STAMP" | head -1)"
  ACTUAL_SO_SHA="$(sha256sum "$SO" | awk '{print $1}')"
  ACTUAL_BYTES="$(stat -c%s "$SO")"
  if [[ "$ACTUAL_FP" != "$STAMP_FP" ]]; then
    echo "ERROR: Rust 源码已变化，但 $ABI/libmilanime.so 未重新构建（源码指纹 $ACTUAL_FP != 记录 $STAMP_FP）。请执行 ./scripts/build-rust.sh" >&2
    FAIL=1
    continue
  fi
  if [[ "$ACTUAL_SO_SHA" != "$STAMP_SO_SHA" || "$ACTUAL_BYTES" != "$STAMP_BYTES" ]]; then
    echo "ERROR: $ABI/libmilanime.so 与指纹记录不一致（sha256 或大小被修改）。请执行 ./scripts/build-rust.sh" >&2
    FAIL=1
    continue
  fi
  echo "OK: $ABI/libmilanime.so 与 Rust 源码指纹一致（$ACTUAL_BYTES B, sha256 $ACTUAL_SO_SHA）"
done
exit "$FAIL"
