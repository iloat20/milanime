# 米兰键盘（milanime）v0.9.84 只读静态审查报告

审查方式：仅 grep / Read / 脚本化静态检查，未执行 gradle / cargo / 编译 / 测试。
范围：`app/src/main`、`app/src/test`、`scripts/`、`app/build.gradle.kts`。结论按「OK / 问题」给出，证据附文件:行号。

---

## 1. 残留引用扫描

**结论：OK。** 已删除类/字段/旧包名在源码与脚本中无有效引用，仅 2 处注释性提及（不参与编译）。

扫描词表：`ComposeInputView`、`KeyboardSkinRenderer`、`GlassPreview`、`CandidateBarDirtyView`、`CandidateDiffPlanner`、`CandidateLayoutCache`、`ComposeInputState`、`KeyHitArea`、`locateKey`、`SwipeDecoder`、`onSwipeListener`、`handleSwipe`、`swipeCandidates`、`fullKeyboardEnabled`、`fullModeBtn`、`io.github.itshedimisawi`、`androidx.compose`、`com.example.milanime`、`Java_com_example_milanime_`。

命中（仅注释）：
- `ImeService.kt:988` —— 注释「v0.9.84 起已整条移除实验性 ComposeInputView 路径与 androidx.compose 依赖」。
- `UiConstants.kt:5` —— 注释说明常量迁移来源。

补充核对：
- 旧包名 `com.example` / `Java_com_example_`：`rust/src`、`app/src/main/cpp`（排除 vendor `llama.cpp`）均无残留。
- Rust 导出符号全部为 `Java_com_milanime_NativeBridge_*`（`rust/src/lib.rs`）；C++ 为 `Java_com_milanime_LlmNative_*`（`llm_jni.cpp:83/124/203`）。
- `Prefs.kt` 中已无 `fullKeyboardEnabled` 字段；`CrashJournal.kt`、`SafeInputView.kt`、`SettingsActivity.kt` 均无 `fullModeBtn` / `fullKeyboard` / `vitroPreview` / `fullSw` 引用。
- 脚本（`run-selftest.sh`、`selftest/`、`perf-*.sh`、`build-rust.sh`、`bench-host.sh`）无删除类/旧包名残留。

> 备注（非阻断，文档层）：`README.md` 第 30、33、124 行仍在历史审计条目里出现 `CandidateBarDirtyView` / `CandidateDiffPlanner` / `CandidateLayoutCache` / `KeyHitArea` 等旧名；第 64 行已有移除清单。历史 md 按任务约定不计为源码问题，建议择机同步措辞。

---

## 2. Kotlin 截图 / 编译级风险检查

### 2.1 ImeService.composeInput 类型自洽 —— OK
- 声明：`ImeService.kt:101` `private var composeInput: ImeInputView? = null`。
- 构造：`ImeService.kt:989-992` `val input: ImeInputView = NativeInputView(this)` 后 `composeInput = input`。
- 接口 `ImeInputView.kt` 暴露的方法（`applyPrefs/setPage/currentPage/setAutoCaps/setPanelBg/setGlassMode/setGlassOpacity/setChineseMode/setActionLabel/setActionEnabled/setMaxVisible/setCandTextSize/setBackdropBlur/setWindowVisible/setState/candidateAt/setExpanded/cancelPendingInput/setKeyboardHiddenForClipboard/keyboardHeightPx/attachOverlay/detachOverlay/beginInlineSuggestions/addInlineSuggestionView/clearInlineSuggestions`）与 ImeService 上的调用点逐一匹配（`ImeService.kt:617/696/712/731-733/743/796/830/932/1103-1114/1139/1215/1234/1331/1587-1602/1737/1789/1794/1814/1831/1872/2412/2447/2462` 等）。
- 两套实现 `NativeInputView`、`SafeInputView` 均继承 `ImeInputView` 并覆写对应方法；未覆写者走接口默认空实现（如 `applyPrefs`），无抽象方法未实现问题。

### 2.2 CandidateBar 新增布局/绘制元素 —— OK
- 高度注入：`CandidateBar.kt:106` `var expandedKeyboardHeight: (() -> Int)? = null`；`NativeInputView.kt:70` 注入 `{ keyboard.height }`。
- 折叠高度：`CandidateBar.kt:109` `fun foldedHeightPx(): Int`。
- 策略对象：`CandidateBar.kt:1562-1573` 顶层 `internal object PanelLayoutPolicy`，同包 `com.milanime`，签名 `panelHeightPx(foldedBarPx: Int, keyboardPx: Int)` / `overlayHeightPx(keyboardPx: Int)` / `clampScroll(scroll: Float, contentH: Float, areaH: Float)`。
- onMeasure：`CandidateBar.kt:679-693`，展开态 `kbH = expandedKeyboardHeight?.invoke()`，兜底 `MeasureSpec.getSize(...)`，未照抄父级 AT_MOST 上限；`PanelLayoutPolicy.panelHeightPx(foldedH, extra)` 计算总高。
- 按压矩形：`pressRect` 类型 `RectF`（`CandidateBar.kt:268`）；`expandedBgPaint` 存在（`CandidateBar.kt:266`）。`drawRoundRect(pressRect, rx, ry, paint)` 与 `drawRoundRect(slot.rect, ...)` 调用的重载均为 Canvas 既有 API。
- 裁剪：滚动层 `clipRect(0f, contentTop, width.toFloat(), height.toFloat())`（`CandidateBar.kt:881`）；固定文字 `drawFixedText` 内 `clipRect(rect.left, rect.top, rect.right, rect.bottom)`（`CandidateBar.kt:975`）。
- 右侧锚点：`usesTopChevron()` 恒 `false`（`CandidateBar.kt:559`）；`collapsedSlots` / `gridSlots` 的箭头/收起槽位均钉在 `width - chevronRight * density` 右侧（`CandidateBar.kt:701-727 / 759-766`）。
- 未发现类型不匹配 / 未解析符号 / 括号不配平。

### 2.3 ClipboardPanel ↔ ImeService 接口逐字匹配 —— OK
数据模型：`ClipEntry(text: String, timeMs: Long, pinned: Boolean = false)`（`ClipboardStore.kt:9-13`）。

Store 签名（`ClipboardStore.kt`）：
- `load(context): MutableList<ClipEntry>`（41）
- `save(context, items: List<ClipEntry>)`（50）
- `add(items: MutableList<ClipEntry>, text: String, nowMs: Long): Boolean`（73）
- `togglePin(items, index): Boolean`（77）
- `removeAt(items, index): Boolean`（86）
- `clear(items): Boolean`（93）

Panel 回调 / 方法（`ClipboardPanel.kt`）：
- `onPick: ((String) -> Unit)?`（29）、`onClose: (() -> Unit)?`（30）、`onClear: (() -> Unit)?`（31）、`onDelete: ((Int) -> Unit)?`（32）、`onPin: ((Int) -> Unit)?`（33）、`refresh(list: List<ClipEntry>)`（111）。

ImeService 接线（`ImeService.kt:2413-2438`）与上述签名逐一对应：`onPick/onClose/onClear/onDelete/onPin` 齐全；`refreshClipboardPanel()` 调 `clipboardPanel?.refresh(clipHistory)`（`ImeService.kt:2401`）。无回调漏接 / 索引错位。

### 2.4 SafeInputView —— OK
- 已无「试完整外观」按钮与 `fullModeBtn` 引用；`SafeInputView.kt` 覆写了服务端调用到的全部接口方法（144/154/159/161/163/206/211/216/222/308-334 行）。

### 2.5 CrashJournal / SettingsActivity —— OK（附 2 个非阻断点）
- `CrashJournal.kt` 无 `Prefs.fullKeyboardEnabled` 引用。
- `SettingsActivity.kt` 无 `fullSw` / `vitroPreview` 残留；内嵌自检 `previewBox` 构建的是 `NativeInputView(this)`（`SettingsActivity.kt:243`），未引用 Compose。
- 括号配平：脚本启发式统计 `SettingsActivity.kt` 圆括号 87/88，差异来自字符串模板内的 `String.format(...)` 嵌套（如 71/612 行），已逐处核对，非代码层不配平。
- 非阻断点 A：`heightRow`（275）、`candRow`（280）两个行容器创建后只 `root.addView`，内部未再添加子 View；属空容器，不影响编译。
- 非阻断点 B：`SettingsActivity.kt:671` `private fun inputBox(...)` 全文件 0 调用点（死代码，见第 5 节）。

### 2.6 build.gradle.kts 语法 —— OK
- `plugins` 块仅 `id("com.android.application")`（AGP 9 内置 Kotlin 支持）；`dependencies` 仅 `implementation("org.tensorflow:tensorflow-lite:2.16.1")` 与 `testImplementation("junit:junit:4.13.2")`（`app/build.gradle.kts` 末尾）。插件/依赖块逗号、括号配对正确，无残留 Compose 插件或 androidx.compose 坐标。
- `proguard-rules.pro` 文件存在，被 release 块引用（`build.gradle.kts` release.proguardFiles）。

### 2.7 strings.xml 引用 —— OK
- Kotlin 侧引用的全部 `R.string.*`（`about_behavior/about_dict/about_dict_pending/about_dict_ready/about_license/about_privacy/action_done/action_enter/action_go/action_next/action_previous/action_search/action_send/settings_neural_rerank/settings_slider_label/settings_title`）均在 `res/values/strings.xml` 中定义；无「引用了已删除字符串」情况。
- `ic_launcher` / `ic_launcher_foreground` 资源引用链完整。

---

## 3. 测试文件健康度

**结论：OK。** 18 个测试文件引用的类与函数签名均能在 main 侧解析；无重复类名冲突。

### 3.1 新增/改动测试对照
- `ActionCommitPolicyTest.kt` → `ActionCommitPolicy.shouldEnableAction(preedit, composingNow, hasSurroundingText)` / `textToCommitOnAction(preedit, hasComposing)`（`ActionCommitPolicy.kt:19/29`），参数名与类型匹配。
- `LearningStorageTest.kt` → `LearningStorage.measure(userDir): Usage` / `describe(usage)` / `isLearningFile(name)`（`LearningStorage.kt:28/37/67`）；`Usage(learningBytes, dictCopyBytes, otherBytes)` 字段顺序一致（25）。
  - 数值核对：用例 1 学习字节 `300000+20000+32000+10000+5000=367_000`，`367000/1024≈358.4 KB`，与断言 `358.4 KB` 一致。
- `ClipboardStoreTest.kt` → `ClipEntry` 三字段；`add/togglePin/removeAt/clear/normalize/truncate/encode/decode`（`ClipboardStore.kt:73/77/86/93/127/141/156/169`）签名匹配；旧字符串数组兼容解码路径存在（`decode` 183）。
- `PanelLayoutPolicyTest.kt` → 同包 `internal object PanelLayoutPolicy`（`CandidateBar.kt:1562`），`panelHeightPx/overlayHeightPx/clampScroll` 三个签名与测试调用一致；`internal` 对同模块测试可见。
- `PinyinCorrectionTest.kt` / `PinyinCorrectionEnhancementTest.kt`：
  - `PinyinCorrection.variants(preedit, touchDx: FloatArray = …, touchDy: FloatArray = …)`（`PinyinCorrection.kt:55-59`），测试第二/三参传 `dx/dy` 数组匹配；`MAX_VARIANTS=8`（19）。
  - `TouchPredecoder.preferredNeighbors(letter: Char, dx: Float, dy: Float): List<Char>`（`TouchPredecoder.kt:56`）。
  - `CandidateRanker.segmentCount(s: String): Int`（`CandidateRanker.kt:135`）。

### 3.2 其余测试引用解析
- `CandidatePipelineTest.kt` → `CandidateFilter.filter` 两参/三参重载（`CandidateFilter.kt:16/19`），`Result(words, baseMap)`；`CandidateRanker.rerank` 四参重载（`CandidateRanker.kt:256/264`），`Ranked(words, map)`。
- `CandidateSpacingTest.kt` → `distributeWidths` / `fits` / `needsTopChevron`（`CandidateSpacing.kt:19/28/40`），形参顺序匹配。
- `HintLocalePolicyTest.kt` → `HintLocalePolicy.resolve(languageTags, inputType, imeOptions)`（`HintLocalePolicy.kt:14`）。
- `InsetsPolicyTest.kt` → `InsetsRefreshGate`（`InsetsPolicy.kt:8`），`onInsetsApply/onAnimationStart/onAnimationEnd`；`bottomPaddingPx(...)` 同文件解析。
- `LlmPendingQueueTest.kt` → `LlmPendingQueue<T>`（`LlmPendingQueue.kt:10`），`offer/takeLatest/clear/dropped`（14/18/40/49）。
- `LlmRerankPolicyTest.kt` → `sanitize/reorder`（`LlmRerankPolicy.kt:14/25`）。
- `PerformanceMetricsTest.kt` → `PerformanceMetrics(capacity)`（`PerformanceMetrics.kt:10`），`recordKeyLatency/recordDecode/recordFrame/snapshot`；`Summary` 字段 `keySamples/keyP50Ms/keyP99Ms/decodeSamples/decodeP50Ms/decodeP99Ms/frameSamples/frameP99Ms/jankRate` 与测试断言一致（17-27）。
- `PinyinSeq2SeqCodecTest.kt` → `MAX_IN=16 / MAX_OUT=48 / VOCAB=27 / PAD=0`（`PinyinSeq2SeqCodec.kt:12-16`），`encode/decode`（19/39）。
- `PreferenceRulesTest.kt` → `normalizeCandMax/candidateSlotLimit/prefersFiveSlots/normalizeCandFontSp/normalizeHeightScale`（`PreferenceRules.kt:18/32/40/47/54`）。
- `SelectionEchoTrackerTest.kt` → `expectCursorAfterCommit/expectComposing/isEcho/isCursorOutsideRange`（`SelectionEchoTracker.kt:25/32/48/68`）。
- `TrimMemoryPolicyTest.kt` → `isHidden/shouldReleaseLlm`（`TrimMemoryPolicy.kt:12/14`）。
- `TypedHistoryTest.kt` → `normalizeKey/promote`，`Promoted(words, map, localWords)`（`TypedHistory.kt:16/18-21`）。
- 自测入口 `scripts/selftest/RankerSelfTest.java` 引用的 `CandidateFilter/CandidateRanker/EnglishProofreaderModel/PreferenceRules` 及 `Ranked/Tail/Plan/Result` 内部类型、`score`（`EnglishProofreaderModel.kt:38`）、`englishTail/plan/segmentCount/rerank`（`CandidateRanker.kt:135/156/219/256`）均存在。

> 待编译后验证：`PinyinCorrectionTest/EnhancementTest` 内的候选顺序/内容断言属于运行期行为断言，静态层面签名无误；实际通过与否需跑 JVM 测试确认（本轮未执行）。

---

## 4. 需求回归静态核对

### 4.1 右侧展开/收起箭头 + 竖线固定右侧 —— OK
- 折叠态：`collapsedSlots` 中 `chevronCx = width - chevronRight * density`（`CandidateBar.kt:701`），箭头槽位右边界 = `width`（726）。
- 展开态：`gridSlots` 收起槽位同位同尺寸（`CandidateBar.kt:760-765`）。
- 竖线绘制条件：`!expanded && candidates.size > visibleCount() && !usesTopChevron()`（`CandidateBar.kt:869`）；`usesTopChevron()` 恒 false，不存在把箭头放回预编辑行的分支。`topChevronRect()` / `topMode` / `cachedSlotTopMode` 仅为兼容残留，未被任何有效分支使用。
- `effectiveSlotCount()` 经 `CandidateSpacing.fits(...)` 校验（`CandidateBar.kt:543/549`），放不下时减槽位，不挤压右侧锚点。

### 4.2 展开网格 / 剪贴板不改键盘高度 —— OK
- `NativeInputView` 根为 `FrameLayout` 三层：底层 `contentCol`（`topMargin = foldedPx`）→ 上层 `bar`（WRAP_CONTENT）→ 最上层 `overlayHost`（`topMargin = foldedPx`，`MATCH_PARENT`）（`NativeInputView.kt:75-83`）。
- 候选栏展开态高度 = 折叠栏 + 键区，键区高度来自宿主注入 `bar.expandedKeyboardHeight = { keyboard.height }`（`NativeInputView.kt:70`），onMeasure 不取父级 AT_MOST 上限（`CandidateBar.kt:686-689`）。
- 剪贴板面板经 `attachOverlay` 挂入 `overlayHost`；键盘始终占位不 GONE，`setKeyboardHiddenForClipboard` 仅切 INVISIBLE（`NativeInputView.kt:170-177`）。窗口高度恒 = 折叠栏高 + 键区高，展开/开剪贴板不顶高窗口。

### 4.3 滑动输入链路 0 残留 —— OK
- 无 `SwipeDecoder` / `onSwipe` / `handleSwipe` / `swipeCandidates` / `onSwipeListener` / `locateKey` 任何引用（第 1 节扫描）。
- 保留手势完好：`onCursorMoveListener`（移光标）、`onLongPressListener`（长按连删）、按键放大预览 `previewEnabled/previewPopKey/startPreviewPop`（`KeyboardView.kt:62/218/230/427/438`）；`ImeService` 接线 `onCursorMoveListener → moveCursor`（`ImeService.kt:914/837`）。

### 4.4 发送键（ActionCommitPolicy）接入 —— OK
- 启用判定：`updateActionEnabled()` 调 `ActionCommitPolicy.shouldEnableAction(currentPreedit, composingNow, hasInputText())`（`ImeService.kt:829-832`）；预编辑非空 / 组字中 / 有周边文本任一成立即启用。
- 提交顺序：`performActionKey()` 先 `textToCommitOnAction(currentPreedit, composingNow)` 取原文，非空时 `commitText(toCommit)` 上屏原文，再 `performEditorAction(actionId)`（`ImeService.kt:1547-1573`）；原样字母串（如 shipping）不被候选替换。
- 空输入守卫：`actionNeedsText && !shouldEnableAction(...)` 时直接返回不触发发送（`ImeService.kt:1564-1567`）。

### 4.5 学习数据占用口径 —— OK
- 设置页唯一入口 `refreshLearningSize()` 仅调 `LearningStorage.measure(...)` / `LearningStorage.describe(...)`（`SettingsActivity.kt:619-627`）；`msime/user/dictionaries/` 词库工作副本计入 `dictCopyBytes`，不计入 `learningBytes`，不参与告警（`LearningStorage.kt:37-55/77-83`）。
- 全 main 侧无第二处把 `user/dictionaries` 递归求和当作学习数据的代码（`grep dictionaries` 仅命中 `LearningStorage.kt` 与 `SettingsActivity.kt` 注释）。

### 4.6 权限 / 网络 / 隐私门禁 —— OK
- Manifest：无业务 `uses-permission`；仅 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` 的 remove 节点与 `BIND_INPUT_METHOD` 服务保护（`AndroidManifest.xml`）。
- Kotlin 源码无 `http://` / `https://` 字面量（扫描 `app/src/main/java` 无命中；res 内仅 XML 命名空间声明，非网络地址）。
- `check-privacy.sh` 白名单：`ALLOWED_GRADLE_DEPS` 仅 TFLite；禁用词扫描与白名单匹配正则为 `^\s*(implementation|api|compileOnly|runtimeOnly|kapt)`（脚本 134/149 行），`testImplementation("junit:junit:4.13.2")` **不会被该正则扫到**，因此 junit 不参与白名单核对——与任务预期一致，不会误报。
- Rust 侧禁词（reqwest/hyper/ureq/curl/tokio…）与 Cargo.toml 无命中（脚本 55-64）。

---

## 5. 死代码遗留（列出，未改）

### 5.1 CandidateBar.kt 私有函数 0 调用点
- `ensureGridWidths(cellW: Float)` —— 180（网格宽度缓存未被任何槽位/绘制路径使用）。
- `usableWidthDp()` —— 574。
- `slotWidthDp(slots: Int)` —— 587（内部仅调用 `usableWidthForSlots`，自身无人调用）。
- `drawBriefcase(...)` —— 1012。
- `drawSmile(...)` —— 1040。
- `drawMic(...)` —— 1052。
- 附：未使用 import `android.graphics.LinearGradient`（CandidateBar.kt:6）。

### 5.2 KeyboardView.kt 私有函数 0 调用点
- `stepPressSpring()` —— 600。
- `glossFor(keyH: Float)` —— 730。
- `ensureNoiseShader()` —— 981。
- `drawWaveIcon(...)` —— 1176。

### 5.3 SettingsActivity.kt
- `inputBox(hint: String, inputType: Int): EditText` —— 671，0 调用点。

### 5.4 其他
- `LlmPendingQueue.coalesced` 字段（`LlmPendingQueue.kt:15`）仅写不读。
- `CandidateBar` 兼容残留：`topChevronRect()`（580）、`cachedSlotTopMode`（137/780/791/805）、`gridFirstRow` 内 `usesTopChevron()` 分支（584）随 `usesTopChevron()` 恒 false 而不可达；`FOLDED_HEIGHT_DP`（1539）、`MAX_CANDIDATES`（1532）常量未被外部引用（与 `CandidateUi` 同名常量重复定义）。
- 顶层类型交叉引用核对：`KeyboardUi / CandidateUi / InsetsRefreshGate / ImeInsetsAnimationCompat / TypedHistoryStore` 均被跨文件使用，非死代码。

---

## 6. 最高风险 Top 10（按可能性排序，附一行改法；未动手修改）

> 静态扫描未发现确凿的「必然编译失败」点；下列风险按「最可能在编译/首帧运行时暴露」排序。建议编译后逐条复核。

1. **CandidateBar 死代码分支保留不可达 `topChevronRect` 路径，存在后续误接风险**
   - 位置：`CandidateBar.kt:579-584 / 721-722 / 757-758`。
   - 风险：`usesTopChevron()` 恒 false 后，拼音行右侧热区 `topChevronRect()` 仍参与槽位缓存键 `cachedSlotTopMode`；若后续有人改回 true，竖线/箭头分支与 `gridFirstRow` 可能与新几何不一致。
   - 一行改法：删除 `topChevronRect()` 及其缓存键分支，或在函数体加 `// 恒 false，保留仅为兼容` 并标注禁止开启。

2. **ClipboardPanel `title` 声明在 init 块之后，lateinit 赋值顺序依赖编译期约定**
   - 位置：`ClipboardPanel.kt:74`（init 内 `this@ClipboardPanel.title = title`）vs `93`（`private lateinit var title: TextView`）。
   - 风险：Kotlin 允许 lateinit 延后声明，但当前写法依赖「属性无初始izer」的约定；部分 lint/严格模式下可能告警。
   - 一行改法：把 `private lateinit var title: TextView` 声明上移到 init 块之前，消除声明顺序歧义。

3. **SettingsActivity 空行容器 `heightRow / candRow` 未挂子 View，高度/留白可能异常**
   - 位置：`SettingsActivity.kt:275-281`。
   - 风险：两个 HORIZONTAL 空容器被 addView，内部 SeekBar/滑块实际由后续 `sliderRow(...)` 挂到 root；空容器占位高度可能与设计不符（不阻断编译，属视觉回归）。
   - 一行改法：确认滑块已挂到对应 row；若 row 仅占位，删除空 `LinearLayout` 直接 addView 子项。

4. **`ensureGridWidths / usableWidthDp / slotWidthDp` 等死函数引用了已废弃的宽度口径，残留误导**
   - 位置：`CandidateBar.kt:180/574/587`。
   - 风险：静态不报错，但后续维护者可能误调用旧口径算槽宽，与 `effectiveSlotCount` 的 `fits` 校验口径不一致。
   - 一行改法：删除三个未调用私有函数（及其相关缓存字段），避免双口径。

5. **自检 `RankerSelfTest.java` 依赖 Kotlin `object` 的 `INSTANCE` 与内部类 getter，混淆/裁剪风险**
   - 位置：`scripts/selftest/RankerSelfTest.java:31/41/81` 等。
   - 风险：release R8 若未保留 `CandidateRanker/CandidateFilter/EnglishProofreaderModel/PreferenceRules` 及 `Ranked/Tail/Plan/Result`，自测入口反射/INSTANCE 调用可能被裁。
   - 一行改法：在 `proguard-rules.pro` 为上述 `com.milanime.**` 纯 JVM 策略类加 `-keep class com.milanime.** { *; }`（或确认现有 keep 规则覆盖）。

6. **`LlmPendingQueue.coalesced` 只写不读，背压计数语义未闭环**
   - 位置：`LlmPendingQueue.kt:15/23`。
   - 风险：不影响编译；若排查「请求被合并丢弃」问题，缺可读计数。
   - 一行改法：要么在 `takeLatest/clear` 外暴露 `coalesced` 供诊断，要么删除该字段。

7. **`CandidateBar.MAX_CANDIDATES` 与 `CandidateUi.MAX_CANDIDATES` 重复定义，存在取值漂移隐患**
   - 位置：`CandidateBar.kt:1532` vs `UiConstants.kt:25`。
   - 风险：两处同为 30，但若后续只改一处，候选上限口径分叉。
   - 一行改法：保留 `CandidateUi.MAX_CANDIDATES` 单一来源，`CandidateBar` 内删除重复常量并引用 `CandidateUi.MAX_CANDIDATES`。

8. **编译级括号配平未能用 kotlinc 实证（本轮禁止跑构建）**
   - 位置：`ClipboardStore.kt` / `ClipboardStoreTest.kt` / `SettingsActivity.kt` 启发式括号计数有 1~2 个差异。
   - 风险：差异均落在字符串模板/三引号原始串内（如 `ClipboardStoreTest.kt:214` 三引号 legacy JSON），已人工核对非代码不配平；但未经编译器确认。
   - 一行改法：首次编译时优先看这三处是否报 `')' expected` / `'}' expected`，若报错按字符串模板拆分即可。

9. **README 历史条目仍列旧删除类名，文档与代码现状不一致**
   - 位置：`README.md:30/33/124`。
   - 风险：不阻断编译/运行，但易误导后续审计与新人。
   - 一行改法：在历史审计条目末尾补「（v0.9.84 已移除，见第 64 行清单）」，或直接把旧名替换为现状描述。

10. **未覆盖项：native JNI 符号对齐与 TFLite 运行时未做运行期验证**
    - 位置：`NativeBridge.kt` 13 个 external 声明 ↔ `rust/src/lib.rs` 导出；`LlmNative.kt` 3 个 ↔ `llm_jni.cpp`；`PinyinSeq2SeqCorrector` TFLite 解释器。
    - 风险：静态核对声明与导出名一致；但 JNI 签名/参数类型、库加载与模型资产完整性只能在运行期暴露（本轮未执行构建/加载）。
    - 一行改法：编译后先跑 `scripts/verify-all.sh` 的 JNI 对齐检查与 Rust/JVM 自测，再抓一次首帧日志确认 `NativeBridge` 加载无 `UnsatisfiedLinkError`。

---

### 附：本轮未发现问题的条目
- 已删除类/字段/旧包名：无源码残留（第 1 节）。
- ImeService composeInput 类型自洽、接口方法齐全（2.1）。
- ClipboardPanel/Store 回调与签名逐字匹配（2.3）。
- 测试 import 全部可解析、签名匹配（第 3 节）。
- 发送键、学习口径、权限/网络、手势保留四项需求回归均通过静态核对（第 4 节）。
