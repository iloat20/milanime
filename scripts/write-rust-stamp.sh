#!/usr/bin/env bash
# 为已构建的 libmilanime.so 写入源码指纹与二进制哈希，供 verify-rust-lib.sh / Gradle 校验。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SO="${1:-$ROOT/app/src/main/jniLibs/arm64-v8a/libmilanime.so}"
STAMP="$SO.rust-stamp"
[[ -f "$SO" ]] || { echo "错误：找不到 $SO" >&2; exit 1; }
FP="$(bash "$ROOT/scripts/rust-source-fingerprint.sh")"
SO_SHA="$(sha256sum "$SO" | awk '{print $1}')"
BYTES="$(stat -c%s "$SO")"
cat > "$STAMP" <<EOF
format=1
rust_source_sha256=$FP
lib_sha256=$SO_SHA
lib_bytes=$BYTES
EOF
echo "已写入 $STAMP"
