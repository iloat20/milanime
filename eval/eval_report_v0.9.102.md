# Milaniem v0.9.102（versionCode 143）代码库减半报告

日期：2026-12-20（Asia/Shanghai）
基线：v0.9.101 / versionCode 142
目标：删掉一半代码库，但什么都不弄坏。

## 1. 做法

仓库内 `app/src/main/cpp/llama.cpp` 是完整 vendored llama.cpp C/C++ 源码树（仅用于编译可选小 LLM 增强包的 `libmilaniem_llm.so`），占全仓代码行数一半以上。

- 保留 v0.9.101 由同一份源码编译、AGP strip 后的预编译 `libmilaniem_llm.so`，复制到 `app/src/main/jniLibs/arm64-v8a/libmilaniem_llm.so`（与 v0.9.101 APK 内字节一致）。
- 删除 `app/src/main/cpp/llama.cpp/` 整棵第三方源码树，以及 `app/src/main/cpp/llm_jni.cpp`、`app/src/main/cpp/CMakeLists.txt`。
- `app/build.gradle.kts` 删除 `externalNativeBuild` CMake 配置，构建不再编译这棵 27 万行源码树；`ndkVersion` 仅保留用于 AGP 自动 strip 调试符号。
- 许可证保留：`THIRD_PARTY_NOTICES/llama.cpp-LICENSE`、`THIRD_PARTY_NOTICES/llama.cpp-licenses/`；来源与重建说明见 `THIRD_PARTY_NOTICES/llama.cpp-PREBUILT.md`。README 同步更新。
- Kotlin / Rust / JNI 业务逻辑零改动；小 LLM 增强、候选 40 上限、累计频率排序、工具栏与全部键盘功能保持不变。

## 2. 代码量对比

统计口径：仓库内 `.kt/.java/.rs/.c/.cpp/.cc/.cxx/.h/.hpp/.py/.sh` 源码文件，排除 `.git/build/target/.gradle/.cxx/mtmp/node_modules`。

| 指标 | v0.9.101 | v0.9.102 | 变化 |
|---|---:|---:|---:|
| 代码行数 | 485,776 | 215,331 | **−270,445（−55.67%）** |
| 源码文件数 | 893 | 516 | **−377（−42.22%）** |
| 剩余代码占比 | 100% | **44.33%** | 删除超过一半 |

删除的全部是第三方 C/C++ 源码；Kotlin 28,126 行、Rust 184,347 行、Python 2,144 行、Shell 537 行、Java 177 行原样保留。

## 3. 验证（全部通过）

| 项目 | 结果 |
|---|---|
| 构建 | `:app:testDebugUnitTest :app:assembleRelease :app:assembleDebug --offline` **BUILD SUCCESSFUL in 1m 58s**（不再执行 CMake 编译） |
| Kotlin 全量单测 | **305 tests / 0 failures / 0 errors / 0 skipped** |
| Rust 全量测试 | 10 个测试二进制 / **22 passed / 0 failed**（与 v0.9.101 一致） |
| APK 版本 | release / debug 均 `versionCode 143` / `versionName 0.9.102` |
| 隐私体检 | `scripts/check-privacy.sh ../Milaniem-v0.9.102.apk` **9 项全部 OK** |
| zipalign / apksigner | 通过；证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7` |
| APK 内容对比 | v0.9.101 与 v0.9.102 的 APK 条目清单完全一致；**仅 `AndroidManifest.xml`（版本号）1 个条目不同**，所有 dex、资源、assets、`.so` 均逐字节相同 |
| 原生库 | `libmilaniem_llm.so` SHA-256 `228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`（5,085,160 B）；`libmilaniem.so` `20d36938ace0601114c72f553b523d2cb7e9598692510297ad04853b93a286d7`；`libtensorflowlite_jni.so` `ac03d4398fef782eb004438bdf56f3e2cc240d99f00c17e0f6d6910f01e4ab63` —— 三者与 v0.9.101 APK 内均一致 |

## 4. 交付物

| 文件 | 大小（字节） | SHA-256 |
|---|---:|---|
| `Milaniem-v0.9.102.apk`（release） | 77,747,662 | `ae8ef3bc9cf0d82f17cfb80f8c5e2a5f1bd3a622a15754956e51ce4be0f75f89` |
| `Milaniem-v0.9.102-debug.apk`（debug） | 81,253,096 | `888e878d004048b186ed4356d53f4b2e7c361079d886ab6c721f3fed9de6038a` |

## 5. 边界说明

- 预设为保留小 LLM 增强功能，因此没有删除可选的本地 LLM 推理能力，而是改为打包同源预编译库；库与原 APK 内逐字节相同，故不存在行为改变。
- 当前环境无 Android 真机/模拟器，未做真机安装冒烟或截图；通过 APK 仅 Manifest 差异 + 全量单测证明功能未变。
- 预编译库重建方法记录在 `THIRD_PARTY_NOTICES/llama.cpp-PREBUILT.md`；如后续需要修改 llama.cpp 行为，可从 v0.9.101 源码恢复后再裁剪编译。