#!/usr/bin/env bash
# 真机流畅性基线采集脚本（FrameTimeline + Perfetto + gfxinfo）。
# 需要设备已通过 adb 授权；无设备时明确输出 BLOCKED，不伪造数据。
set -euo pipefail
PKG="${MINIIME_PKG:-com.example.miniime}"
OUT="${1:-perf-baseline-$(date +%Y%m%d-%H%M%S)}"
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
echo "采集 $PKG 帧统计到 $OUT ..."
"$ADB" shell dumpsys gfxinfo "$PKG" framestats > "$OUT/gfxinfo-framestats.txt" || true
"$ADB" shell dumpsys gfxinfo "$PKG" > "$OUT/gfxinfo.txt" || true
# Perfetto 10 秒系统轨迹：包含 FrameTimeline、Input 与 SurfaceFlinger 轨道。
# 采集期间请在设备上输入 30~50 键并触发键盘弹出/收起。
"$ADB" shell perfetto -o /data/misc/perfetto-traces/miniime-trace.pb -t 10s \
  sched freq idle am wm gfx view input binder_driver hal dalvik camera \
  >/dev/null 2>&1 || echo "WARN: perfetto 采集失败（设备可能未开启 perfetto 或权限不足）"
"$ADB" pull /data/misc/perfetto-traces/miniime-trace.pb "$OUT/miniime-trace.pb" >/dev/null 2>&1 || true
cat > "$OUT/README.txt" <<'TXT'
分析入口：
1. ui.perfetto.dev 打开 miniime-trace.pb，查看 FrameTimeline Present 轨道与 Input 轨道。
2. 每键延迟：从 Input dispatch 到候选栏 Surface 提交；关注 P50/P99 与 >16.67ms 帧。
3. gfxinfo-framestats.txt 可提取 Janky frames / 95th / 99th percentile。
4. 回归标准：同一设备、同一输入串、同一皮肤下 P50/P99 升高 >10% 视为回归。
TXT
echo "完成：$OUT"
