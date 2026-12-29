# v0.9.234 变更记录：引擎方案化、宿主薄壳化 + 剪贴板修复 + 移除本地工具

范围：按「只做全拼 26 键」边界，对标水杉 Android 0.11.0 的「输入方案与组词状态机全部在 Rust，Android 只送键、管生命周期和展示」原则重构按键方案层；同时修复 v0.9.232 引入的剪贴板打不开问题并移除本地工具面板。`versionCode 275` / `versionName 0.9.234`，`DICT_VERSION` 仍 **2.4.33**；词库/模型资产未变；arm64-v8a 单 ABI、零业务权限、完全离线；release 签名证书沿用 `e99ca024…cc3ba7`。

## 1. 引擎方案化、宿主薄壳化（`rust/src/scheme.rs`、`rust/src/lib.rs`、`NativeBridge.kt`、`ImeService.kt`）

- 新增 Rust `scheme.rs`：拥有全拼按键路由（中/英、大小写、组字/空闲）、中文/英文标点映射与直角引号样式、智能 ASCII 标点（`, . :`）、2 秒重复标点转中文、中文标点后空格转换、成对标点自动补全（16 层栈）/跨过、双击空格补句号、退格语义（联想态退出/组字退格/普通删除）以及输入会话/光标移动失效规则。详细协议见 `docs/ENGINE_SCHEME_THIN_HOST.md`。
- 新增 JNI：`schemeReset` / `schemeExternalCommit` / `schemeCursorMoved` / `schemeKey(key, flags, before, after, nowMs, session): Array<String>`。
- Kotlin 宿主变薄：`onKey` 不再直接持有 `lastSpaceAt`、空格转换快照、重复标点快照、成对栈；只组装偏好位图与有界光标上下文（字母键不读文本），调用 `schemeKey` 并按返回命令顺序执行（`push_letter`/`push_backspace`/`select_first`/`commit`/`commit_aux`/`replace_before`/`delete_backward`/`dismiss_prediction`/`step_over`）。
- 生命周期边界：`onStartInput`（`inputSessionToken++` 后）/`onFinishInput`/切换语言/上滑快删调用 `schemeReset`；真实光标移动调用 `schemeCursorMoved`；候选选择/剪贴板/动作键等宿主外部上屏调用 `schemeExternalCommit`（保留成对栈）。
- 删除 6 个已迁入 Rust 的 Kotlin 策略文件及对应单测：`SpaceConvertPolicy.kt`、`RepeatPunctuationPolicy.kt`、`PairedPunctuationPolicy.kt`、`DoubleSpacePolicy.kt`、`PunctuationPolicy.kt`、`PunctuationStylePolicy.kt`，避免双份真源漂移；等价覆盖改由 Rust `scheme::tests` 16 项单测承担（路由/组字/空格/退格/映射/直角引号/成对栈边界/重复标点时间窗/空格转换/双击空格/外部提交与光标移动）。

## 2. 修复剪贴板打不开（`ClipboardPanel.kt`）

- 根因：v0.9.232 新增的 `private val searchKeyButtons = ArrayList<TextView>()` 声明在 `init` 块之后；Kotlin 属性初始化与 `init` 块严格按文件声明顺序执行，导致 `init` 中 `rebuildSearchKeyboard()`/`applyPalette()` 访问尚未初始化的 `searchKeyButtons` 抛 NPE，`ensureClipboardPanel` 捕获后剪贴板面板从未创建。
- 修复：把 `searchKeyButtons` 字段移到 `init` 之前并加注释；`LocalToolsIntegrationTest.settingsAndClipboardEnhancementsPresent` 新增源码顺序断言（字段下标必须小于 `init` 下标），防止回归。

## 3. 移除本地工具（`ToolsPanel.kt`、`DateCandidatesPolicy.kt`、`ImeInputView.kt`、`NativeInputView.kt`、`CandidateBar.kt`、`CandidateSpacing.kt`、`ImeService.kt`、`SettingsActivity.kt`）

- 删除候选栏工具栏「工具」第 4 按钮（`TOOL_TOOLS`、`toolbarToolsCenterX`、`onToolsClick`、扳手图标绘制）与 `ToolsPanel`（日期/时间/星期、拆字反查、4×4 文本编辑）。
- 删除 `ImeService` 中 `toolsPanel/toolsOpen`、`ensureToolsPanel/openTools/closeTools`、`performTextEditAction/sendSelectKey/collapseSelection` 及覆盖层互斥分支；恢复「设置 / 剪贴板 / 隐藏」三按钮工具栏。
- 删除 `NativeBridge.queryChaizi` 与 Rust JNI 导出 `Java_com_milanime_NativeBridge_queryChaizi`（vendor 内 `chaizi_rows` 底层函数保留，不影响引擎）；删除 `DateCandidatesPolicy.kt` 及其单测。
- 保留并回归：邮箱后缀候选、算式结果空闲候选、退格三段加速 + 上滑快删、直角引号样式；设置页分组标题改为「输入辅助」并移除本地工具入口说明。

## 4. 测试与门禁

- `./gradlew :app:testDebugUnitTest`：**317 tests，0 failures，0 errors，0 skipped**（v0.9.233 为 342；移除 26 个已迁入 Rust 的 Kotlin 策略/日期单测，新增 1 个方案接线与剪贴板顺序回归）
- Rust `cargo test --offline`：**182 项全部通过**（含 `scheme::tests` 16 项）
- `bash scripts/verify-all.sh`：退出码 0，17 项全部 `[ OK ]`（零网络/零业务权限/无 ONNX/JNI 对齐/Backdrop/Insets/内联建议/hintLocales/Seq2Seq/词典清单/依赖来源/Qwen 管线/词库回归门禁/原生库指纹/Rust 单测/JVM 自测 41/Python 70）
- `bash scripts/check-release-signing.sh`：通过（证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）
- `bash scripts/verify-rust-lib.sh`：`libmilanime.so` 8,542,768 B，SHA-256 `3c45a00bf9bac5dd6950d9dea029da10446f95867a2919098dd213212ecec1c9`
- `bash scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk`：9 项全部 OK（APK 未声明任何权限、原生库仅 arm64-v8a、无震动/音效/网络残留）
- `aapt2 dump badging`：`versionCode 275` / `versionName 0.9.234`

## 5. Release APK

- 文件：`milanime-v0.9.234.apk`（交付目录 `../milanime-v0.9.234.apk`）
- 大小：**41,356,600 B**
- SHA-256：`d87dce96840198bfba54212479f143913e11ac71a103e80350ec439df083cd03`（同目录 `.sha256`）
- 随 GitHub Release `v0.9.234` 上传 APK、`.sha256` 与本审计。

## 6. 未做 / 注意

- 当前环境无 Android 真机，未做真机冒烟；按键方案状态机迁移以 Rust 单测 + JVM 源码守卫 + 全量门禁验证，真机验证重点：中文组字/标点/空格转换/成对括号/双击空格、剪贴板按钮打开与搜索小键盘。
- 组字中成对左标点压栈在 Rust 决策时完成，而右半边写入在宿主异步选首选之后；极短时间内（首选异步返回前）再按闭合符号属于既有异步窗口边缘，后续如真机复现可改为宿主补写成功后回调确认。
- 本轮未改词库/整句模型/神经重排资产；未恢复本地工具或文本编辑面板。