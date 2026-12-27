#!/usr/bin/env bash
# 流畅性 + 重排语义回归门禁：
# 1) 主机确定性 FrameTimeline 夹具（真实引擎每键耗时 → 60/120Hz 虚拟 vsync，P50/P99/jank）
# 2) 重排层 held-out 成对排序/首位一致率评估
# 真机 FrameTimeline+Perfetto 仍需 scripts/perf-baseline.sh（无 adb 设备时输出 BLOCKED）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${ROOT}/perf/host-frame-baseline.json"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/milanime-perf-XXXXXX")"
trap 'rm -rf "${TMP}"' EXIT
CUR="${TMP}/host-frame-current.json"
EVAL="${TMP}/rerank-eval-current.txt"
BENCH_DIR="${TMP}/files/dict"
mkdir -p "${TMP}/files"
cp -r "${ROOT}/app/src/main/assets/dict" "${BENCH_DIR}"
export PATH="${HOME}/.cargo/bin:${PATH}"
cd "${ROOT}/rust"
cargo run --release --offline --example frame_timeline_bench -- "${BENCH_DIR}" 120 > "${CUR}"
# 600 条 rerank 数据集缓存：按 Rust 源码指纹 + 词典资产内容指纹命名（键表从词典 .qj 高词频键抽取），
# 相同输入复用、任一输入变化后自动重建；使用原子 mv 写入，避免中断留下半截缓存污染后续回归。
RUST_FP="$(bash "${ROOT}/scripts/rust-source-fingerprint.sh")"
DICT_FP="$(find "${ROOT}/app/src/main/assets/dict" -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum | awk '{print $1}')"
CACHE_DIR="${ROOT}/perf/.cache"
CACHE_KEY="$(printf '%s:%s' "${RUST_FP}" "${DICT_FP}" | sha256sum | awk '{print $1}')"
DATA="${CACHE_DIR}/rerank-data-${CACHE_KEY}.tsv"
mkdir -p "${CACHE_DIR}"
if [ ! -s "${DATA}" ]; then
  TMP_DATA="$(mktemp "${DATA}.tmp.XXXXXX")"
  trap 'rm -rf "${TMP}" "${TMP_DATA}"' EXIT
  cargo run --release --offline --example dump_rerank_data -- "${BENCH_DIR}" "${TMP_DATA}" 600 >/dev/null
  # 防御：数据集必须非空，避免空文件被当作有效缓存复用
  if [ ! -s "${TMP_DATA}" ]; then
    echo "ERROR: dump_rerank_data 生成了空数据集" >&2
    exit 1
  fi
  mv -f "${TMP_DATA}" "${DATA}"
  trap 'rm -rf "${TMP}"' EXIT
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
# p99 在虚拟化/共享主机上抖动明显（p50 仍严格 1.25x）；p99 放宽到 1.35x 避免瞬时调度尖峰误报
check("engine_key.p99_us", c["engine_key_us"]["p99"], b["engine_key_us"]["p99"], 1.35)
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
    # 2026-12 校准：重排模型仅作尾部精排、候选主体顺序由当前引擎词频/上下文决定，
    # 以当前词典实测（pair≈0.62 / top1≈0.43）为基线留出回归余量，防止重排层损坏/权重丢失。
    for name, val, floor in (("holdout.pair_acc", pair, 0.55), ("holdout.top1_agreement", top1, 0.35)):
        ok = val >= floor
        print(f"{'PASS' if ok else 'FAIL'} {name}: current={val:.4f} floor={floor}")
        if not ok: fails.append(name)
if fails:
    print("REGRESSION FAILED:", ", ".join(fails)); sys.exit(1)
print("REGRESSION PASSED (host deterministic gate; 真机 FrameTimeline+Perfetto 见 perf-baseline.sh)")
PY
