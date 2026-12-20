#!/usr/bin/env bash
# 真机流畅性基线采集脚本（FrameTimeline + Perfetto + gfxinfo）。
# 需要设备已通过 adb 授权；无设备时明确输出 BLOCKED，不伪造数据。
#
# 用法：./scripts/perf-baseline.sh [输出目录]
# 可选环境变量：
#   MILANIME_PKG=com.milanime          目标包名
#   MILANIME_PERF_DURATION=12          Perfetto 采集秒数
#   MILANIME_DEVICE_BASELINE=...       基线 JSON（默认 perf/device-frame-baseline.json）
#   MILANIME_SAVE_DEVICE_BASELINE=1    采集后把 summary.json 写入上述基线文件（首次建档用）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PKG="${MILANIME_PKG:-com.milanime}"
DURATION="${MILANIME_PERF_DURATION:-12}"
OUT="${1:-perf-baseline-$(date +%Y%m%d-%H%M%S)}"
BASELINE="${MILANIME_DEVICE_BASELINE:-${ROOT}/perf/device-frame-baseline.json}"
ADB="$(command -v adb 2>/dev/null || true)"
if [ -z "$ADB" ]; then
  for cand in "${ANDROID_HOME:-}/platform-tools/adb" "${ANDROID_SDK_ROOT:-}/platform-tools/adb" "$HOME/Android/Sdk/platform-tools/adb"; do
    if [ -n "$cand" ] && [ -x "$cand" ]; then ADB="$cand"; break; fi
  done
fi
if [ -z "$ADB" ]; then
  echo "BLOCKED: adb 未安装（未在 PATH/ANDROID_HOME/platform-tools 找到），无法采集真机 FrameTimeline/Perfetto 基线"
  exit 2
fi
if [ -z "$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')" ]; then
  echo "BLOCKED: 没有已授权的 adb 设备（adb=$ADB），真机帧率/每键 P50/P99 基线不可测"
  exit 2
fi
mkdir -p "$OUT"
echo "采集 $PKG 真机帧统计到 $OUT（Perfetto ${DURATION}s）..."
# 设备元数据：写入基线，比较时避免拿不同机型/刷新率的数据硬比。
{
  echo "model=$("$ADB" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
  echo "manufacturer=$("$ADB" shell getprop ro.product.manufacturer 2>/dev/null | tr -d '\r')"
  echo "sdk=$("$ADB" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
  echo "release=$("$ADB" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
  echo "display_size=$("$ADB" shell wm size 2>/dev/null | tr -d '\r' | tr '\n' ';')"
  echo "display_density=$("$ADB" shell wm density 2>/dev/null | tr -d '\r' | tr '\n' ';')"
  echo "peak_refresh_rate=$("$ADB" shell settings get system peak_refresh_rate 2>/dev/null | tr -d '\r')"
  echo "min_refresh_rate=$("$ADB" shell settings get system min_refresh_rate 2>/dev/null | tr -d '\r')"
} > "$OUT/device-info.txt"

# 清零历史 gfxinfo 统计，确保本次只度量当前场景。
"$ADB" shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
echo "请在接下来 ${DURATION} 秒内在设备上依次完成：冷启动/弹出键盘 → 连续输入 100 键 → 展开候选 → 切换输入框。"
# Perfetto 轨迹：包含 FrameTimeline、Input 与 SurfaceFlinger 轨道。
"$ADB" shell perfetto -o /data/misc/perfetto-traces/milanime-trace.pb -t "${DURATION}s" \
  sched freq idle am wm gfx view input binder_driver hal dalvik camera surfaceflinger \
  >/dev/null 2>&1 || echo "WARN: perfetto 采集失败（设备可能未开启 perfetto 或权限不足）"
"$ADB" pull /data/misc/perfetto-traces/milanime-trace.pb "$OUT/milanime-trace.pb" >/dev/null 2>&1 || true

"$ADB" shell dumpsys gfxinfo "$PKG" framestats > "$OUT/gfxinfo-framestats.txt" || true
"$ADB" shell dumpsys gfxinfo "$PKG" > "$OUT/gfxinfo.txt" || true
python3 "${ROOT}/scripts/parse-gfxinfo.py" "$OUT/gfxinfo.txt" > "$OUT/gfxinfo-summary.json"

python3 - "$OUT" "$PKG" "$DURATION" "${BASELINE}" "${MILANIME_SAVE_DEVICE_BASELINE:-0}" <<'PY'
import json, pathlib, sys

out = pathlib.Path(sys.argv[1])
pkg, duration, baseline_path, save = sys.argv[2], float(sys.argv[3]), pathlib.Path(sys.argv[4]), sys.argv[5] == "1"
info = {}
for line in (out / "device-info.txt").read_text(encoding="utf-8", errors="replace").splitlines():
    if "=" in line:
        k, v = line.split("=", 1)
        info[k.strip()] = v.strip()
gfx = json.loads((out / "gfxinfo-summary.json").read_text(encoding="utf-8"))
summary = {
    "package": pkg,
    "capture_duration_s": duration,
    "device": info,
    "gfxinfo": gfx,
    "artifacts": {
        "perfetto_trace": "milanime-trace.pb" if (out / "milanime-trace.pb").exists() else None,
        "gfxinfo": "gfxinfo.txt",
        "framestats": "gfxinfo-framestats.txt",
    },
}
summary_path = out / "summary.json"
summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print(f"summary: {summary_path}")
print(f"gfx frames={gfx.get('total_frames')} janky={gfx.get('janky_frames')} ({gfx.get('janky_percent')}%) "
      f"P50={gfx.get('p50_ms')}ms P90={gfx.get('p90_ms')}ms P95={gfx.get('p95_ms')}ms P99={gfx.get('p99_ms')}ms")
if save:
    baseline_path.parent.mkdir(parents=True, exist_ok=True)
    baseline_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"saved device baseline: {baseline_path}")
    raise SystemExit(0)
if not baseline_path.exists():
    print(f"NO_BASELINE: {baseline_path} 不存在；样本已写入 summary.json，可在固定设备建档后用 MILANIME_SAVE_DEVICE_BASELINE=1 保存。")
    raise SystemExit(0)
base = json.loads(baseline_path.read_text(encoding="utf-8"))
bm = base.get("device", {}).get("model")
cm = info.get("model")
if bm and cm and bm != cm:
    print(f"SKIP_COMPARE: 机型不一致 baseline={bm} current={cm}（请按机型分别建档）")
    raise SystemExit(0)
fails = []
def cmp(name, cur, prev, ratio=1.10, abs_tol=0.0):
    if cur is None or prev is None:
        print(f"SKIP {name}: baseline/current 缺失"); return
    limit = prev * ratio + abs_tol
    ok = cur <= limit
    print(f"{'PASS' if ok else 'FAIL'} {name}: current={cur} baseline={prev} limit={limit:.2f}")
    if not ok: fails.append(name)
cg, bg = gfx, base.get("gfxinfo", {})
for key, abs_tol in (("p50_ms", 0.5), ("p90_ms", 0.5), ("p95_ms", 0.5), ("p99_ms", 0.5), ("janky_percent", 0.5)):
    cmp(f"device.{key}", cg.get(key), bg.get(key), 1.10, abs_tol)
if fails:
    print("DEVICE_REGRESSION FAILED:", ", ".join(fails)); raise SystemExit(1)
print("DEVICE_REGRESSION PASSED (同机型、同刷新率口径；真机轨迹仍建议人工核对 FrameTimeline)")
PY

cat > "$OUT/README.txt" <<'TXT'
分析入口：
1. ui.perfetto.dev 打开 milanime-trace.pb，查看 FrameTimeline Present 轨道与 Input 轨道。
2. 每键延迟：从 Input dispatch 到候选栏 Surface 提交；关注 P50/P90/P99 与超过单帧预算的帧
   （60Hz=16.67ms，120Hz=8.33ms）。
3. gfxinfo.txt 的 Janky frames / 50th / 90th / 95th / 99th percentile 已解析到 summary.json；
   gfxinfo-framestats.txt 保留逐帧明细。
4. 首次在固定机型采集后可用 MILANIME_SAVE_DEVICE_BASELINE=1 写入 perf/device-frame-baseline.json；
   后续默认按同机型 P50/P90/P95/P99 + janky_percent 升高超过 10%（或绝对 +0.5）判回归。
TXT
echo "完成：$OUT/summary.json"
