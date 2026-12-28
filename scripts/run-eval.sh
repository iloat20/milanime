#!/usr/bin/env bash
# 固定离线评测入口（无真实用户数据、无真机数据）：
# 1) 中文原始引擎快照 eval_baseline -> eval/eval_report_zh.txt（与 v0.9.90 口径连续）
# 2) 中文产品路径引擎 eval_engine rerank on/off -> eval/eval_report_engine_{on,off}.txt（P3-1 A/B）
#    以 idle=1 统计停顿 85ms 后 poll_rescoring() 的最终候选，与真机 80ms 防抖 + 20ms 轮询一致
# 3) Rust 即时快照导出（原标签/人工复核/留出集）：固定导出最后一次按键的即时候选，用于逐字节对比；
#    停顿后的整句重排口径看上面的 eval_engine idle 报告。Kotlin 已无独立候选管线，最终排序全部由 Rust 生产路径完成
# v0.9.97：英文专项优化/英文评测资产已按用户要求暂时移除，本脚本仅跑中文评测。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DICT="${DICT_DIR:-$ROOT/app/src/main/assets/dict}"
export PATH="${HOME}/.cargo/bin:${PATH}"
TMPROOT="$(mktemp -d /tmp/milanime-eval-XXXXXX)"
trap 'rm -rf "$TMPROOT"' EXIT
mkdir -p "$TMPROOT/base/dict" "$TMPROOT/snap/dict"
cp -r "$DICT/." "$TMPROOT/base/dict/"
cp -r "$DICT/." "$TMPROOT/snap/dict/"

echo "== 中文离线评测（Rust 原始引擎）=="
# 多个 example 同时链接（LTO）峰值内存很高，串行构建避免小内存机器抖动
(cd "$ROOT/rust" && CARGO_BUILD_JOBS=1 cargo build --release --offline --example eval_baseline --example eval_engine --example eval_snapshots >/dev/null)
"$ROOT/rust/target/release/examples/eval_baseline" "$TMPROOT/base/dict" "$ROOT/eval/zh_eval.tsv" "$ROOT/eval/eval_report_zh.txt" >/dev/null
grep -E "^category|^daily|^jianpin|^long|^mix|^name|^polyphone|^protect|^typo|^OVERALL|^latency" "$ROOT/eval/eval_report_zh.txt"
echo
echo "== 中文产品路径评测（rerank on/off）=="
for mode in on off; do
  mkdir -p "$TMPROOT/$mode/dict"
  cp -r "$DICT/." "$TMPROOT/$mode/dict/"
  "$ROOT/rust/target/release/examples/eval_engine" "$TMPROOT/$mode/dict" "$ROOT/eval/zh_eval.tsv" "$ROOT/eval/eval_report_engine_$mode.txt" "$mode" 0 1 >/dev/null
  echo "[rerank=$mode] $(grep '^OVERALL' "$ROOT/eval/eval_report_engine_$mode.txt")"
  echo "[rerank=$mode] $(grep '^latency' "$ROOT/eval/eval_report_engine_$mode.txt")"
done
echo
echo "== 水杉 0.11.0 回归样本（星期X / 简拼邻键）=="
mkdir -p "$TMPROOT/reg/dict"
cp -r "$DICT/." "$TMPROOT/reg/dict/"
"$ROOT/rust/target/release/examples/eval_engine" "$TMPROOT/reg/dict" "$ROOT/eval/zh_msime_0_11_regressions.tsv" "$ROOT/eval/eval_report_msime_regressions.txt" on 1 1 > "$ROOT/eval/eval_report_msime_regressions_detail.txt"
grep -E "^category|^fuzzy|^jianpin|^OVERALL" "$ROOT/eval/eval_report_msime_regressions.txt"
echo
echo "== 中文产品路径：生成 Rust 快照（原标签/复核/留出集）=="
"$ROOT/rust/target/release/examples/eval_snapshots" "$TMPROOT/snap/dict" "$ROOT/eval/zh_eval.tsv" "$ROOT/eval/zh_product_snapshots.tsv" >/dev/null
"$ROOT/rust/target/release/examples/eval_snapshots" "$TMPROOT/snap/dict" "$ROOT/eval/zh_eval_reviewed.tsv" "$ROOT/eval/zh_product_snapshots_reviewed.tsv" >/dev/null
"$ROOT/rust/target/release/examples/eval_snapshots" "$TMPROOT/snap/dict" "$ROOT/eval/zh_eval_holdout.tsv" "$ROOT/eval/zh_product_snapshots_holdout.tsv" >/dev/null
echo "snapshots: $(wc -l < "$ROOT/eval/zh_product_snapshots.tsv") / reviewed $(wc -l < "$ROOT/eval/zh_product_snapshots_reviewed.tsv") / holdout $(wc -l < "$ROOT/eval/zh_product_snapshots_holdout.tsv") 行"
echo
