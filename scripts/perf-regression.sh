#!/usr/bin/env bash
# 流畅性 + 重排语义回归门禁：
# 1) 主机确定性 FrameTimeline 夹具（真实引擎每键耗时 → 60/120Hz 虚拟 vsync，P50/P99/jank）
# 2) 重排层 held-out 成对排序/首位一致率评估
# 真机 FrameTimeline+Perfetto 仍需 scripts/perf-baseline.sh（无 adb 设备时输出 BLOCKED）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${ROOT}/perf/host-frame-baseline.json"
CUR="/tmp/milanime-host-frame-current.json"
EVAL="/tmp/milanime-rerank-eval-current.txt"
BENCH_DIR="/tmp/milanime-bench/files/dict"
rm -rf /tmp/milanime-bench && mkdir -p /tmp/milanime-bench/files
cp -r "${ROOT}/app/src/main/assets/dict" "${BENCH_DIR}"
export PATH="/home/user/.cargo/bin:${PATH}"
cd "${ROOT}/rust"
cargo run --release --offline --example frame_timeline_bench -- "${BENCH_DIR}" 120 > "${CUR}"
# 若复用已有数据集则直接评估；否则用 dump_rerank_data 重建
# 每次用新临时文件，避免复用上一次遗留的数据集导致评估口径失真
DATA="$(mktemp /tmp/milanime-rerank-data.XXXXXX)"
if [ ! -s "${DATA}" ]; then
  cargo run --release --offline --example dump_rerank_data -- "${BENCH_DIR}" "${DATA}" 600 >/dev/null
fi
cargo run --release --offline --example eval_rerank -- "${BENCH_DIR}" "${DATA}" "${BENCH_DIR}/msime-rerank.bin" > "${EVAL}"
python3 - "${ROOT}" "${BASE}" "${CUR}" "${EVAL}" <<'PY'
import json, re, sys
root, base_p, cur_p, eval_p = sys.argv[1:5]
b = json.load(open(base_p)); c = json.load(open(cur_p))
fails = []
def check(name, cur, base, limit):
    ok = cur <= base * limit if limit > 0 else cur <= base + (-limit)
    print(f"{'PASS' if ok else 'FAIL'} {name}: current={cur} baseline={base} limit={limit}")
    if not ok: fails.append(name)
check("engine_key.p50_us", c["engine_key_us"]["p50"], b["engine_key_us"]["p50"], 1.25)
check("engine_key.p99_us", c["engine_key_us"]["p99"], b["engine_key_us"]["p99"], 1.25)
check("rerank_score.p99_us", c["rerank_score_us"]["p99"], b["rerank_score_us"]["p99"], 1.50)
for hz in ("120hz", "60hz"):
    check(f"frame_timeline.{hz}.present_p99_us", c["frame_timeline"][hz]["present_p99_us"], b["frame_timeline"][hz]["present_p99_us"], 1.10)
    check(f"frame_timeline.{hz}.jank_frames", c["frame_timeline"][hz]["jank_frames"], b["frame_timeline"][hz]["jank_frames"], 0)
text = open(eval_p, encoding="utf-8").read()
m = re.search(r"holdout: keys=\d+ pair_acc=\d+/\d+ \(([0-9.]+)\) top1_agreement=\d+/\d+ \(([0-9.]+)\)", text)
if not m:
    fails.append("holdout_metrics_missing"); print("FAIL holdout metrics missing"); print(text)
else:
    pair, top1 = float(m.group(1)), float(m.group(2))
    for name, val, floor in (("holdout.pair_acc", pair, 0.85), ("holdout.top1_agreement", top1, 0.75)):
        ok = val >= floor
        print(f"{'PASS' if ok else 'FAIL'} {name}: current={val:.4f} floor={floor}")
        if not ok: fails.append(name)
if fails:
    print("REGRESSION FAILED:", ", ".join(fails)); sys.exit(1)
print("REGRESSION PASSED (host deterministic gate; 真机 FrameTimeline+Perfetto 见 perf-baseline.sh)")
PY
