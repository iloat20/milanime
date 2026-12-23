#!/usr/bin/env bash
# 计算 Rust 引擎源码指纹：只覆盖编译输入（Cargo.toml/Cargo.lock/所有 .rs），排除 target 产物。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT/rust"
find . -path './target' -prune -o -type f \( -name '*.rs' -o -name 'Cargo.toml' -o -name 'Cargo.lock' \) -print \
  | LC_ALL=C sort \
  | while IFS= read -r f; do
      printf '%s\0' "$f"
      sha256sum "$f"
    done \
  | sha256sum | awk '{print $1}'
