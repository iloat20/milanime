#!/usr/bin/env bash
# 隐私与行为体检脚本：确认 MiniIME 「最小权限（仅可选麦克风）、无网络、无采集、无震动、无音效」。
#
# 用法：scripts/check-privacy.sh [APK 路径]
#   - 不传 APK 时只检查源码（Manifest + 权限/API 扫描 + 依赖清单）
#   - 传入已构建 APK 时额外用 aapt2 核对真实打包权限与原生库 ABI
#
# 任何违规都会打印 FAIL 并以退出码 1 结束，可直接挂到 CI 或 pre-commit。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MANIFEST="$ROOT/app/src/main/AndroidManifest.xml"
GRADLE="$ROOT/app/build.gradle.kts"
CARGO="$ROOT/rust/Cargo.toml"
SRC="$ROOT/app/src/main/java/com/example/miniime"
APK="${1:-}"

# 允许声明的权限：仅麦克风，用于 Android 本机离线语音识别；永不包含 INTERNET
ALLOWED_PERMISSIONS="android.permission.RECORD_AUDIO"

# 明确禁止的权限（出现即违规）
FORBIDDEN_PERMISSIONS=(
  "android.permission.INTERNET"
  "android.permission.ACCESS_NETWORK_STATE"
  "android.permission.ACCESS_WIFI_STATE"
  "android.permission.VIBRATE"
  "android.permission.CAMERA"
  "android.permission.READ_CONTACTS"
  "android.permission.READ_SMS"
  "android.permission.ACCESS_FINE_LOCATION"
  "android.permission.ACCESS_COARSE_LOCATION"
  "android.permission.READ_PHONE_STATE"
  "android.permission.READ_EXTERNAL_STORAGE"
  "android.permission.WRITE_EXTERNAL_STORAGE"
)

# 禁止的 Gradle 依赖关键词
FORBIDDEN_GRADLE_KEYWORDS=(
  "okhttp"
  "retrofit"
  "com.google.android.material"
  "com.squareup"
  "io.ktor"
  "firebase"
  "umeng"
  "bugly"
)

# 允许的 Gradle 依赖白名单（逐行精确匹配）：仅官方 Compose 运行时 + Vitro 液态玻璃库
ALLOWED_GRADLE_DEPS=(
  'implementation(platform("androidx.compose:compose-bom:2026.09.00"))'
  'implementation("androidx.compose.ui:ui")'
  'implementation("androidx.compose.foundation:foundation")'
  'implementation("androidx.activity:activity-compose:1.13.0")'
  'implementation("io.github.itshedimisawi:vitro:0.1.0")'
  'implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")'
)

# 禁止的 Rust 依赖关键词
FORBIDDEN_CARGO_KEYWORDS=(
  "reqwest"
  "hyper"
  "ureq"
  "curl"
  "tokio"
  "surf"
  "isahc"
  "zhconv"
)

# 禁止的 Android API（震动 / 音效 / 播放）
FORBIDDEN_APIS=(
  "import android.os.Vibrator"
  "import android.os.VibratorManager"
  "import android.os.VibrationEffect"
  "import android.media.MediaPlayer"
  "import android.media.SoundPool"
  "import android.media.AudioManager"
  "import android.media.ToneGenerator"
  "playSoundEffect"
  ".vibrate("
)

fail=0
pass=0

ok()  { echo "  [OK]   $1"; pass=$((pass + 1)); }
bad() { echo "  [FAIL] $1"; fail=$((fail + 1)); }

echo "== 1. Manifest 权限 =="
if [[ ! -f "$MANIFEST" ]]; then
  bad "找不到 Manifest：$MANIFEST"
else
  perms="$(grep -oE 'android:name="android\.permission\.[A-Za-z_]+"' "$MANIFEST" \
           | sed -E 's/.*"(.*)"/\1/' | sort -u)"
  if [[ -z "$perms" ]]; then
    ok "未声明任何 uses-permission（零权限）"
  else
    while IFS= read -r p; do
      [[ -z "$p" ]] && continue
      if [[ "$p" == "$ALLOWED_PERMISSIONS" ]]; then
        ok "允许的权限：$p"
      else
        bad "出现未在白名单内的权限：$p"
      fi
    done <<< "$perms"
  fi

  # 逐条确认禁止权限没有以任何形式出现（含 service 上的 android:permission 以外的引用）
  for p in "${FORBIDDEN_PERMISSIONS[@]}"; do
    if grep -q "\"$p\"" "$MANIFEST"; then
      bad "出现禁止的权限：$p"
    fi
  done

  if grep -q 'android:permission="android.permission.BIND_INPUT_METHOD"' "$MANIFEST"; then
    ok "输入法服务受 BIND_INPUT_METHOD 保护"
  else
    bad "输入法服务缺少 BIND_INPUT_METHOD 保护"
  fi
fi

echo "== 2. 源码里的震动/音效 API =="
for api in "${FORBIDDEN_APIS[@]}"; do
  if grep -rqF "$api" "$SRC" 2>/dev/null; then
    bad "源码出现禁用 API：$api"
  fi
done
ok "未使用震动/音效/音频播放 API"
if grep -rqE "SpeechRecognizer\.createSpeechRecognizer\(" "$SRC" 2>/dev/null; then
  bad "语音识别只能使用 createOnDeviceSpeechRecognizer，禁止可能联网的 SpeechRecognizer.createSpeechRecognizer"
else
  ok "语音识别仅走系统离线 createOnDeviceSpeechRecognizer，无联网回退"
fi

echo "== 3. Gradle 依赖 =="
if [[ -f "$GRADLE" ]]; then
  for kw in "${FORBIDDEN_GRADLE_KEYWORDS[@]}"; do
    if grep -nE '^\s*(implementation|api|compileOnly|runtimeOnly|kapt)' "$GRADLE" | grep -qF "$kw"; then
      bad "Gradle 依赖出现禁止关键词：$kw"
    fi
  done
  unlisted=0
  while IFS= read -r line; do
    [[ -z "$line" ]] && continue
    allowed=0
    for a in "${ALLOWED_GRADLE_DEPS[@]}"; do
      if [[ "$line" == "$a" ]]; then allowed=1; break; fi
    done
    if [[ $allowed -eq 0 ]]; then
      bad "Gradle 依赖不在白名单内：$line"
      unlisted=$((unlisted + 1))
    fi
  done < <(grep -E '^\s*(implementation|api|compileOnly|runtimeOnly|kapt)' "$GRADLE" | sed -E 's/^\s+//; s/\s+$//' | sort -u)
  if [[ $unlisted -eq 0 ]]; then
    ok "Gradle 依赖白名单核对通过：Compose + Vitro + 本地 ONNX Runtime（无网络/统计/广告库）"
  fi
else
  bad "找不到 app/build.gradle.kts"
fi

echo "== 4. Rust 依赖 =="
if [[ -f "$CARGO" ]]; then
  for kw in "${FORBIDDEN_CARGO_KEYWORDS[@]}"; do
    if grep -qE "^\s*$kw\s*=" "$CARGO"; then
      bad "Cargo.toml 出现禁止依赖：$kw"
    fi
  done
  # 只数 [dependencies] 段里的条目，避免把 [package]/[profile] 的键算进来
  dep_list="$(awk '/^\[dependencies\]/{f=1;next} /^\[/{f=0} f && /^[a-z0-9_-]+\s*=/{print $1}' "$CARGO" | tr '\n' ' ')"
  ok "Cargo.toml 依赖：${dep_list:-无}（共 $(echo $dep_list | wc -w) 条）"
else
  bad "找不到 rust/Cargo.toml"
fi

echo "== 5. 网络代码残留 =="
if grep -rniE "http://|https://" "$SRC" 2>/dev/null | grep -q .; then
  bad "Kotlin 源码里出现 URL 字面量（请人工确认）"
else
  ok "Kotlin 源码无 URL 字面量"
fi

if [[ -n "$APK" ]]; then
  echo "== 6. 已构建 APK 核对（aapt2）=="
  AAPT2="${ANDROID_HOME:-$HOME/Android/Sdk}/build-tools/36.0.0/aapt2"
  if [[ ! -x "$AAPT2" ]]; then
    AAPT2="$(command -v aapt2 || true)"
  fi
  if [[ -z "$AAPT2" || ! -x "$AAPT2" ]]; then
    echo "  [SKIP] 找不到 aapt2，跳过 APK 检查"
  elif [[ ! -f "$APK" ]]; then
    bad "APK 不存在：$APK"
  else
    apk_perms="$("$AAPT2" dump badging "$APK" 2>/dev/null | grep -E "^uses-permission" | sed -E "s/.*name='(.*)'.*/\1/" | sort -u)"
    if [[ -z "$apk_perms" ]]; then
      ok "APK 内未声明任何权限"
    else
      while IFS= read -r p; do
        [[ -z "$p" ]] && continue
        if [[ "$p" == "$ALLOWED_PERMISSIONS" ]]; then
          ok "APK 仅含允许的权限：$p"
        else
          bad "APK 出现未允许权限：$p"
        fi
      done <<< "$apk_perms"
    fi
    abi="$("$AAPT2" dump badging "$APK" 2>/dev/null | grep -E "^native-code" || true)"
    if echo "$abi" | grep -q "arm64-v8a" && ! echo "$abi" | grep -qE "armeabi|x86"; then
      ok "APK 原生库只有 arm64-v8a"
    else
      bad "APK 原生库包含非 arm64-v8a：$abi"
    fi
  fi
else
  echo "== 6. 未传 APK 路径，跳过 APK 检查（可传 app/build/outputs/apk/debug/app-debug.apk）=="
fi

echo
if [[ $fail -eq 0 ]]; then
  echo "隐私体检通过：$pass 项检查全部 OK。"
  exit 0
else
  echo "隐私体检未通过：$fail 项违规，请修复后重跑。"
  exit 1
fi