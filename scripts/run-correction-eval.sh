#!/usr/bin/env bash
# 纠错双评测可复现入口：构建 eval_correction，使用临时词库副本分别跑纠错开/关，输出 Markdown 报告。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-/tmp/milanime-correction-report.md}"
export PATH="/home/user/.cargo/bin:$PATH"
TMP="$(mktemp -d /tmp/milanime-corr-eval.XXXXXX)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/dict"
cp -r "$ROOT/app/src/main/assets/dict/." "$TMP/dict/"
(cd "$ROOT/rust" && cargo build --release --offline --example eval_correction >/dev/null)
"$ROOT/rust/target/release/examples/eval_correction" "$TMP/dict" \
  "$ROOT/eval/zh_correction_recall.tsv" "$ROOT/eval/zh_clean_mischance.tsv" "$OUT" >/dev/null
echo "report: $OUT"
