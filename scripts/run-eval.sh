#!/usr/bin/env bash
# 固定离线评测入口（无真实用户数据、无真机数据）：
# 1) 中文原始引擎快照 eval_baseline -> eval/eval_report_zh.txt（与 v0.9.90 口径连续）
# 2) 中文产品路径引擎 eval_engine rerank on/off -> eval/eval_report_engine_{on,off}.txt（P3-1 A/B）
# 3) 中文产品路径评测：Rust 全局引擎快照 -> Kotlin 真实 CandidateFilter/CandidateRanker/PinyinCorrection -> ZhProductEvalTest
#    分别输出原标签 zh_eval.tsv、人工复核 zh_eval_reviewed.tsv、留出集 zh_eval_holdout.tsv 的 raw/product Top1/Top5/Top8
# v0.9.97：英文专项优化/英文评测资产已按用户要求暂时移除，本脚本仅跑中文评测。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DICT="${DICT_DIR:-$ROOT/app/src/main/assets/dict}"
export PATH="/home/user/.cargo/bin:${PATH}"
TMPROOT="$(mktemp -d /tmp/milanime-eval-XXXXXX)"
trap 'rm -rf "$TMPROOT"' EXIT
mkdir -p "$TMPROOT/base/dict" "$TMPROOT/snap/dict" "$TMPROOT/probe/dict"
cp -r "$DICT/." "$TMPROOT/base/dict/"
cp -r "$DICT/." "$TMPROOT/snap/dict/"
cp -r "$DICT/." "$TMPROOT/probe/dict/"

echo "== 中文离线评测（Rust 原始引擎）=="
(cd "$ROOT/rust" && cargo build --release --offline --example eval_baseline --example eval_engine --example eval_snapshots --example eval_probe_batch >/dev/null)
"$ROOT/rust/target/release/examples/eval_baseline" "$TMPROOT/base/dict" "$ROOT/eval/zh_eval.tsv" "$ROOT/eval/eval_report_zh.txt" >/dev/null
grep -E "^category|^daily|^jianpin|^long|^mix|^name|^polyphone|^protect|^typo|^OVERALL|^latency" "$ROOT/eval/eval_report_zh.txt"
echo
echo "== 中文产品路径评测（rerank on/off）=="
for mode in on off; do
  mkdir -p "$TMPROOT/$mode/dict"
  cp -r "$DICT/." "$TMPROOT/$mode/dict/"
  "$ROOT/rust/target/release/examples/eval_engine" "$TMPROOT/$mode/dict" "$ROOT/eval/zh_eval.tsv" "$ROOT/eval/eval_report_engine_$mode.txt" "$mode" 0 >/dev/null
  echo "[rerank=$mode] $(grep '^OVERALL' "$ROOT/eval/eval_report_engine_$mode.txt")"
  echo "[rerank=$mode] $(grep '^latency' "$ROOT/eval/eval_report_engine_$mode.txt")"
done
echo
echo "== 中文产品路径：生成 Rust 快照（原标签/复核/留出集）=="
"$ROOT/rust/target/release/examples/eval_snapshots" "$TMPROOT/snap/dict" "$ROOT/eval/zh_eval.tsv" "$ROOT/eval/zh_product_snapshots.tsv" >/dev/null
"$ROOT/rust/target/release/examples/eval_snapshots" "$TMPROOT/snap/dict" "$ROOT/eval/zh_eval_reviewed.tsv" "$ROOT/eval/zh_product_snapshots_reviewed.tsv" >/dev/null
"$ROOT/rust/target/release/examples/eval_snapshots" "$TMPROOT/snap/dict" "$ROOT/eval/zh_eval_holdout.tsv" "$ROOT/eval/zh_product_snapshots_holdout.tsv" >/dev/null
echo "snapshots: $(wc -l < "$ROOT/eval/zh_product_snapshots.tsv") / reviewed $(wc -l < "$ROOT/eval/zh_product_snapshots_reviewed.tsv") / holdout $(wc -l < "$ROOT/eval/zh_product_snapshots_holdout.tsv") 行"
echo
if [ -x "${JAVA_HOME:-/home/user/.andtools/jdk-17.0.21.1+2}/bin/java" ]; then
  export JAVA_HOME="${JAVA_HOME:-/home/user/.andtools/jdk-17.0.21.1+2}"
  export ANDROID_HOME="${ANDROID_HOME:-/home/user/.andtools/sdk}"
  export GRADLE_USER_HOME="${GRADLE_USER_HOME:-/home/user/.gradle}"
  export PATH="$ANDROID_HOME/build-tools/36.0.0:$ANDROID_HOME/platform-tools:$JAVA_HOME/bin:$PATH"
  export GRADLE_OPTS="${GRADLE_OPTS:--Djavax.net.ssl.trustStore=/home/user/.andtools/ts.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=P11}"
  run_gradle() {
    (cd "$ROOT" && find . -name "*.lock" -delete && rm -rf .gradle/buildOutputCleanup && mkdir -p .gradle/buildOutputCleanup && ./gradlew --no-daemon :app:testDebugUnitTest "$@" --rerun-tasks --offline --console=plain >/tmp/milanime-eval-gradle.log 2>&1)
  }
  echo "== 中文产品路径：Kotlin 纠错变体 -> Rust 探针 -> Kotlin 产品层评测 =="
  run_gradle --tests "com.milanime.ZhCorrectionVariantsDumpTest"
  for suf in "" _reviewed _holdout; do
    rm -rf "$TMPROOT/probe/msime"
    "$ROOT/rust/target/release/examples/eval_probe_batch" "$TMPROOT/probe/dict" "$ROOT/eval/zh_correction_variants$suf.tsv" "$ROOT/eval/zh_correction_probes$suf.tsv" >/dev/null
  done
  run_gradle --tests "com.milanime.ZhProductEvalTest"
  echo "--- 中文产品路径（raw vs product；含原始/复核/留出）---"
  grep -E "^# |^category|^daily|^jianpin|^long|^mix|^name|^polyphone|^protect|^typo|^OVERALL" "$ROOT/eval/eval_report_zh_product.txt"
else
  echo "未找到 JDK，跳过 Kotlin 产品路径评测"
fi
