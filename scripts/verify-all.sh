#!/usr/bin/env bash
# 一键自动化门禁：零网络源码扫描 + JNI 声明/导出对齐 + 词典数据版本一致 + Rust 单测 + JVM 逻辑自测
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
if [ -z "${JAVA_HOME:-}" ] && [ -d "${HOME}/.andtools/jdk-17.0.21.1+2" ]; then
  export JAVA_HOME="${HOME}/.andtools/jdk-17.0.21.1+2"
fi
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/milanime-verify-XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
fail=0
ok(){ printf '[ OK ] %s\n' "$1"; }
bad(){ printf '[FAIL] %s\n' "$1"; fail=1; }

# 1) 零网络/遥测/广告静态门禁
if grep -RInE 'https?://|okhttp|retrofit|firebase|analytics|telemetry|umeng|admob|crashlytics|android\.permission\.INTERNET' \
    app/src/main/java app/src/main/res/values/strings.xml | grep -vE 'github\.com|feishu\.cn' >"$TMP/net_gate.txt"; then
  bad "发现网络/遥测/广告线索：$(head -3 "$TMP/net_gate.txt" | tr '\n' ' ')"
else
  ok "零网络/遥测/广告源码门禁"
fi
perms=$(grep -oE 'android\.permission\.[A-Z_]+' app/src/main/AndroidManifest.xml | sort -u | tr '\n' ' ')
if [ "$perms" = "android.permission.BIND_INPUT_METHOD " ] || [ -z "$perms" ]; then
  ok "零业务权限（无麦克风、无 INTERNET）"
else
  bad "Manifest 权限超出白名单: $perms"
fi
if grep -nE 'com\.microsoft\.onnxruntime|onnxruntime-android|ai\.onnxruntime' app/build.gradle.kts >/dev/null; then
  bad "Gradle 仍依赖 ONNX Runtime"
else
  ok "无 ONNX Runtime 依赖"
fi

# 2) Kotlin NativeBridge external 声明 ↔ Rust JNI 导出一致
missing=""
while read -r fn; do
  [ -z "$fn" ] && continue
  grep -q "Java_com_milanime_NativeBridge_${fn}<" rust/src/lib.rs || missing="$missing $fn"
done < <(grep -oE 'external fun [a-zA-Z0-9_]+' app/src/main/java/com/milanime/NativeBridge.kt | awk '{print $3}')
if [ -n "$missing" ]; then bad "JNI 未导出声明:$missing"; else ok "JNI Kotlin 声明与 Rust 导出对齐"; fi

# 2.5) Android 17 QPR2 原生 Backdrop 液态玻璃接入
if grep -q "minorApiLevel = 2" app/build.gradle.kts && \
   grep -q "setBackdropRenderEffect" app/src/main/java/com/milanime/NativeBackdrop.kt && \
   grep -q "NativeBackdrop.applyLiquidGlass" app/src/main/java/com/milanime/CandidateBar.kt; then
  ok "Android 17 QPR2 (SDK 37.2) 原生 Backdrop API 已接入"
else
  bad "缺少 Android 17 QPR2 Backdrop 接入"
fi
if grep -q "ViewTreeObserver.WindowInsetsAnimationListener" app/src/main/java/com/milanime/ImeInsetsAnimation.kt && \
   grep -q "setImeShowAnimationDurationOverrideMillis" app/src/main/java/com/milanime/ImeInsetsAnimation.kt && \
   grep -q "ImeInsetsAnimationCompat.install" app/src/main/java/com/milanime/ImeAppearanceController.kt; then
  ok "Android 17 QPR2 (SDK 37.2) Insets 动画观察器与显隐时长覆盖已接入"
else
  bad "缺少 Android 17 QPR2 Insets 动画接入"
fi
if grep -q "supportsInlineSuggestions" app/src/main/res/xml-v30/method.xml && \
   grep -q "onCreateInlineSuggestionsRequest" app/src/main/java/com/milanime/ImeService.kt && \
   grep -q "onInlineSuggestionsResponse" app/src/main/java/com/milanime/ImeService.kt && \
   grep -q "InlineSuggestionCompat" app/src/main/java/com/milanime/InlineSuggestionCompat.kt; then
  ok "Android 11+ 内联自动填充建议已接入（最多 5 枚）"
else
  bad "缺少内联自动填充建议接入"
fi
if grep -q "hintLocales" app/src/main/java/com/milanime/ImeInputSessionController.kt && \
   grep -q "HintLocalePolicy" app/src/main/java/com/milanime/ImeInputSessionController.kt && \
   grep -q "HintLocalePolicy" app/src/main/java/com/milanime/HintLocalePolicy.kt; then
  ok "EditorInfo.hintLocales 语言预切换已接入"
else
  bad "缺少 hintLocales 语言预切换接入"
fi

if [ -s app/src/main/assets/models/pinyin_seq2seq.tflite ] && \
   grep -q "PinyinSeq2SeqCorrector" app/src/main/java/com/milanime/ImeCorrectionController.kt && \
   grep -q "tensorflow-lite" app/build.gradle.kts; then
  ok "离线注意力 Seq2Seq 拼音纠错模型已内置并接入（$(stat -c%s app/src/main/assets/models/pinyin_seq2seq.tflite) B）"
else
  bad "缺少离线拼音纠错模型或接入"
fi

# 2.7) PhonoP2C 备选架构：JNI 声明与 C 导出一致 + 许可文件随包
missing_ph=""
while read -r fn; do
  [ -z "$fn" ] && continue
  grep -q "Java_com_milanime_PhonoBridge_${fn}(" app/src/main/cpp/phono_jni.c || missing_ph="$missing_ph $fn"
done < <(grep -oE 'external fun [a-zA-Z0-9_]+' app/src/main/java/com/milanime/PhonoBridge.kt | awk '{print $3}')
if [ -n "$missing_ph" ]; then
  bad "Phono JNI 未导出声明:$missing_ph"
elif [ -f app/src/main/assets/licenses/PhonoP2C-CC-BY-NC-4.0.txt ] && [ -f THIRD_PARTY_NOTICES/phono-core/LICENSE ]; then
  ok "PhonoP2C JNI 声明与 C 导出对齐，CC BY-NC 4.0 / Apache-2.0 许可文件齐全"
else
  bad "PhonoP2C 许可文件缺失"
fi

if grep -q 'testImplementation("org.robolectric:robolectric:4.18.1")' app/build.gradle.kts && \
   grep -q 'sdk = \[26, 34\]' app/src/test/java/com/milanime/PlatformMatrixRobolectricTest.kt; then
  ok "Robolectric Android 26/34 平台矩阵测试已接入（仅测试期依赖）"
else
  bad "缺少 Robolectric 平台矩阵测试或版本锁定"
fi

# 3) 词典发布单一真源：DICT_VERSION ↔ dict_manifest.json ↔ 生成 Kotlin ↔ .qj META ↔ assets/dict
if python3 tools/check_dict_manifest.py; then ok "词典发布单一真源与 SHA-256 清单"; else bad "词典发布单一真源与 SHA-256 清单"; fi

# 3.1) 文档事实单一真源（版本号/词典版本/过期架构表述/许可口径）
if python3 tools/check_docs_consistency.py; then ok "文档事实一致性门禁"; else bad "文档事实一致性门禁"; fi

# 3.3) 依赖来源、vendor 引擎基线、JNI 0.22 迁移、NDK API level 与外部词库锁定
if python3 tools/check_dependency_provenance.py; then ok "依赖来源与外部锁定"; else bad "依赖来源与外部锁定"; fi

# 3.4) Qwen v8~v12 统一管线指纹（脚本/基线/上游资产/产物一致）
if python3 tools/lexicon/check_qwen_calibration.py; then ok "Qwen 词频管线一致性"; else bad "Qwen 词频管线一致性"; fi

# 3.45) 词库发布回归门禁（热词生存集 + 同音保护集 + 词库质量指标）
if python3 tools/lexicon/lexicon_regression_gate.py --db tools/lexicon/msime-pinyin.full.db.gz >"$TMP/lex_reg_gate.txt"; then ok "词库回归门禁（热词/同音保护/质量指标）"; else bad "词库回归门禁：$(tail -3 "$TMP/lex_reg_gate.txt" | tr '\n' ' ')"; fi

# 3.5) 入库预编译 libmilanime.so 必须与当前 Rust 源码指纹一致
if bash scripts/verify-rust-lib.sh; then ok "Rust 原生库源码指纹"; else bad "Rust 原生库源码指纹"; fi

# 3.6) 源码级隐私与依赖白名单体检（APK 级体检由 CI 在构建后对 APK 执行）
if bash scripts/check-privacy.sh >"$TMP/privacy_gate.txt"; then ok "源码级隐私与依赖白名单"; else bad "源码级隐私与依赖白名单：$(tail -3 "$TMP/privacy_gate.txt" | tr '\n' ' ')"; fi

# 4) Rust 单测
if (cd rust && PATH="${HOME}/.cargo/bin:${PATH}" cargo test --offline --quiet); then ok "Rust 单元测试"; else bad "Rust 单元测试"; fi

# 5) JVM 自测（需先完成 release Kotlin 编译；v0.9.287 起缺少编译产物不再静默跳过）
if [ -d app/build/intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes ]; then
  if ./scripts/run-selftest.sh; then ok "JVM 逻辑自测"; else bad "JVM 逻辑自测"; fi
else
  bad "JVM 自测：尚未编译 release Kotlin classes（先运行 ./gradlew :app:assembleRelease）"
fi

# 6) Python 工具链单测（词库 diff 门禁、清单生成、热词保护等）
if python3 -m unittest discover -s tools -p 'test_*.py'; then ok "Python 工具链单测"; else bad "Python 工具链单测"; fi
exit $fail
