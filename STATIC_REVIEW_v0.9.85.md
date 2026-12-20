# milanime v0.9.85（com.milanime / 米兰键盘）静态一致性审查报告

- 审查方式：只读 grep / Read / Python sqlite 查询；未运行 gradle / cargo / 编译 / 测试（Rust 性能工作流另线进行，未审 perf 数字）。
- 基线：versionCode 126 / versionName 0.9.85（`app/build.gradle.kts:22-23`）。
- 结论概览：**8 项 PASS，2 项带观察项（其中第 3 项含 1 个明确 FAIL：KeyboardView 死代码/未用 Paint 字段未清）。**

## 一、逐项 PASS / FAIL 表

| # | 核对项 | 结论 | 关键证据 |
|---|--------|------|----------|
| 1 | 命名（米兰键盘 / milanime / 库名 / jniLibs / CMake） | **PASS** | 见 1.1 |
| 2 | Compose / Vitro / 液态玻璃预览残留 | **PASS（带观察项）** | 见 2.1 |
| 3 | 清理（keep.xml、资源优化、词典版本、JNI 15↔15、孤儿导出、死代码） | **FAIL（部分）** | 见 3.1 |
| 4 | 发送键 P0 顺序 | **PASS** | 见 4.1 |
| 5 | 剪贴板面板 / 采集隐私 / overlay 占位 | **PASS** | 见 5.1 |
| 6 | 激活键高亮（柔和 tint、非纯白） | **PASS** | 见 6.1 |
| 7 | 候选栏锚点 / 高度 / 横滑 / 槽位分档 / 测试数 | **PASS** | 见 7.1 |
| 8 | 英文候选置顶规则 + 无每键 DB 查询 | **PASS** | 见 8.1 |
| 9 | 常用词库产物与 sqlite 条目 | **PASS（带观察项）** | 见 9.1 |
| 10 | 深色 opacity/blur + AGSL 降级链 + 测试 | **PASS** | 见 10.1 |

---

## 二、分项证据

### 1. 命名 — PASS

- 用户可见中文名/英文名：
  - `strings.xml:2` `app_name=米兰键盘`；`strings.xml:4` `settings_title=米兰键盘`；`strings.xml:5` `settings_subtitle=milanime`；`strings.xml:6` `about_name_en=英文名：milanime`；`strings.xml:3` `subtype_zh=米兰键盘`；另存 `app_name_en=milanime`（4）。
  - 设置页头副标题取 `R.string.settings_subtitle`（`SettingsActivity.kt:174`）；关于区取 `R.string.about_name_en`（`SettingsActivity.kt:526`）；诊断行/兜底视图文案均为「米兰键盘」（`CrashJournal.kt:32`、`SafeInputView.kt:141`、`SettingsActivity.kt:93/130/132/133/134/144/190/197/206/227`）。
  - Manifest：`android:label="@string/app_name"`（`AndroidManifest.xml:20`）、服务 label（27）、活动 label（54）；`applicationId="com.milanime"`、`namespace="com.milanime"`（`app/build.gradle.kts:9/17`）。
- 旧包名扫描：`app/src/main`、`res`、`assets` 内 `com.example` / `example.milanime` / `itshedimisawi` **零命中**。
- 允许的兼容残留（均带兼容注释）：
  - `Prefs.kt:8-9` `milanime_prefs`；`LlmPack.kt:14-15` `milanime_prefs`；`LocalPredictor.kt:11/15-16` `milanime_assoc`；`TypedHistory.kt:73-76` `milanime_typed_history` / `milanime_prefs`；`ClipboardStore.kt:29-30` `milanime_clipboard`。
  - 允许的类名 `MilanimeApp`（`MilanimeApp.kt:6`，Manifest `:14` 引用）。
- 原生库名：
  - `NativeBridge.kt:12` `LIB_NAME="milanime"` → `libmilanime.so`；`LlmNative.kt:8` `LIB_NAME="milanime_llm"`；TAG 均为 `milanime`（`NativeBridge.kt:11`、`LlmNative.kt:7`）。
  - `app/src/main/jniLibs/arm64-v8a/` 仅 `libmilanime.so`（无多余 `.so`）。
  - CMake target `milanime_llm`（`cpp/CMakeLists.txt:2/32`）；`llm_jni.cpp:13` TAG `"milanime-llm"`。

### 2. Compose / Vitro / 预览残留 — PASS（观察项）

- 全仓（`app/src/main`、根/app `build.gradle.kts`、`settings.gradle.kts`、`gradle.properties`）grep `compose|vitro|GlassPreview|ComposeInputView|androidx.compose|外观模式|液态玻璃预览`：有效代码命中仅为 **字段名 `composeInput`**（见观察项 2.A）；其余为注释/历史文档。
- 无 `androidx.compose` 依赖；根 `build.gradle.kts:4` 仅 `id("com.android.application") version "9.5.3" apply false`；app 模块 `plugins{}` 仅 `com.android.application`。
- SettingsActivity 无 Compose 开关；无 `fullSw`/`vitroPreview` 残留变量。

**观察项（非阻断）**
- **2.A** `ImeService.kt` 私有字段仍命名 `composeInput`（`:101`，及 `:619/698/704/714/733/734/735/745/798/832/872/898/994/1107-1122/1147/1227/1231/1247/1248/1552/1610/1633/1634/1648/1784/1836/1841/1861/1878/1919/2515/2550/2565/2656`）。类型已是 `ImeInputView?`，与 Compose 无依赖；仅命名残留建议后续改名（如 `inputView`）。
- **2.B** SettingsActivity 仍保留一个 `previewBox` 自检块（`:231-272`），内部构建的是原生 `NativeInputView`（`:248`）做视图可初始化性自检，不是 Compose/玻璃外观预览；若口径要求设置页彻底无预览块，可整体删除。

### 3. 清理 — **FAIL（部分）**

通过项：
- `res/raw/keep.xml` 存在，`tools:keep="@mipmap/ic_launcher,@drawable/ic_launcher_foreground,@color/ic_launcher_background"`（`keep.xml:7`）；`ic_launcher_background` 在 `colors.xml:5` 已定义，引用链完整。
- 资源优化关闭属性齐全：`gradle.properties:11` `android.enableResourceOptimizations=false`、`:12` `android.r8.optimizedResourceShrinking=false`。
- 词典版本一致：`DictInstaller.DATA_VERSION="2.0.46"`（`DictInstaller.kt:29`）↔ `rust/src/engine.rs:26` `DICT_CONTENT_ID="dict-v2_0_46"`。
- JNI 对齐：`NativeBridge.kt` 恰好 **15** 个 `external fun`；`rust/src/lib.rs` 恰好 **15** 个 `Java_com_milanime_NativeBridge_*`，名称一一对应（init/prepare/pushKeySnapshot/pushSequenceSnapshot/snapshot/selectSnapshot/probeCorrections/reset/setPredictionAllowed/setRescoringContext/setNeuralRerankEnabled/pruneLearning/resetLearning/setLearningEnabled/shutdown）。
- 两个孤儿导出已删：`removeCandidateSnapshot`、`setUserPhrases` 在 Rust 与 Kotlin 双侧均 **零命中**。
- CandidateBar 旧箭头死分支/死字段已清：`topChevron/TopChevron/usesTopChevron/cachedSlotTopMode/topMode` 在 `CandidateBar.kt` 零命中。

**FAIL — KeyboardView 死代码 / 未用 Paint 字段未删（清单要求“未用 Paint 字段已删”）：**

| 位置 | 残留 | 性质 | 0 调用点证据 |
|------|------|------|--------------|
| `KeyboardView.kt:323` | `glassBodyPaint: Paint` | 未用 Paint 字段 | 全文件仅声明行，无读写 |
| `KeyboardView.kt:324` | `glassRimPaint: Paint`（STROKE） | 未用 Paint 字段 | 全文件仅声明行，无读写 |
| `KeyboardView.kt:326` | `noiseShader: BitmapShader?` | 未用 shader 字段 | 仅 `:629/978/991` 自引用 |
| `KeyboardView.kt:592` | `private fun stepPressSpring()` | 死函数 | 无调用点 |
| `KeyboardView.kt:724` | `private fun glossFor(keyH): Shader` | 死函数 | 无调用点 |
| `KeyboardView.kt:977` | `private fun ensureNoiseShader(): BitmapShader` | 死函数 | 无调用点（仅与 `noiseShader` 闭环） |
| `KeyboardView.kt:1197` | `private fun drawWaveIcon(...)` | 死函数 | 无调用点 |

修复建议（一行/项，未动手改）：
- 删除 `:323` `glassBodyPaint`、`:324` `glassRimPaint` 两个未用 Paint 字段；
- 删除 `:326` `noiseShader` 字段及其配套死函数 `ensureNoiseShader`（`:977`）、`stepPressSpring`（`:592`）、`glossFor`（`:724`）、`drawWaveIcon`（`:1197`）；同步清理 `:629` 对 `noiseShader` 的置空。

### 4. 发送键 P0 — PASS

- 策略：`ActionKeyCommitPolicy.kt`
  - `plan(...)`：有预编辑/组字态时 `pending=原文`；`actionNeedsText && pending==null && !hasSurroundingText` 返回 null（禁用）；`actionId==0(IME_NULL)` 置 `appendNewline=true`（`:35-47`）。
  - `execute(...)` 顺序：`beginPendingCommit → commitPending(原文) → (commitNewline 或 performEditorAction) → finishPendingCommit → resetEngine`（`:69-80`）；原文提交先于任何动作与引擎 reset。
- 接入：`ImeService.performActionKey()`（`:1564-1621`）
  - 先快照 `currentPreedit`（`:1571`），`plan` 仅在无预编辑时查周边文本（`:1572/1578`）；
  - `commitPending` 走 `commitText(原文)`（`:1590-1593`），不被首选候选替换；
  - `commitNewline` 补 `\n`（`:1596-1598`）；`performEditorAction` 在其后（`:1601-1604`）；
  - `finishPendingCommit` 才清 `composingNow/currentPreedit` 并刷新 UI（`:1606-1611`），`resetEngine` 最后（`:1613-1619`）；不存在“先 reset/清空导致空串”。
- 预编辑同步：`presentComposingCandidates()` 在 `preedit.isNotEmpty()` 时写回 `currentPreedit`（`ImeService.kt:1780`）。
- 测试：`ActionKeyCommitPolicyTest.kt` **8 例**，覆盖英文原文先于发送、拼音原文直送、提交后不被清空、周边文本直发、无预编辑仅动作、空框禁用、IME_NULL 补换行、空白预编辑不提交空白；调用顺序断言与 `execute` 一致（`:44-129`）。
- 备注：旧 `ActionCommitPolicy`（`ActionCommitPolicy.kt`）仍用于**启用态置灰判定**（`ImeService.kt:834`），与执行计划策略双角色并存，非残留。

### 5. 剪贴板 — PASS

- 策略 `ClipPanelPolicy.kt`：
  - `headerBottom == listTop == header`（`:77-81`），`overlaps` 恒 false（`:61`）；
  - `MAX_VISIBLE_ROWS=5`（`:13`）；`visibleRows/hasMore/moreLabel`（`:19-30`）；`scrollHeightPx` 按整行收缩、不足 5 条按实际条目（`:36-47`）；提示文案「还有 N 条，下滑查看」（`:29`）。
- 面板 `ClipboardPanel.kt`：
  - header 独立一行 + `elevation=4dp`（`:70-83`）；卡片玻璃渐变 `0x3AFFFFFF→0x12FFFFFF`（`:301-303`），非实心灰块；
  - `ScrollView` 只占 header 下方（`:98-106`），高度由 `onMeasure` 按 `ClipPanelPolicy.layout` 算（`:141-169`）；首屏 5 条，超出 `footerHint`「↓ 还有 N 条…」（`:185-191`）；
  - 按钮 `minHeight=40dp / minWidth=48dp`（header `:128-129`、条目 `:292-293`）；空态卡片（`:314-343`）；索引 i 与 `items` 一致（`:184/281/282`）。
- 隐私：`ImeService.captureClipboard()` 开头依次 `if (!clipLoaded) return` → **`if (privateInput) return`**（`:2474-2476`）；变更监听回调也汇入 `captureClipboard`（`:2587-2589`），敏感框不采集不落盘；`ClipboardPanel` 不接触系统剪贴板。
- 旧 JSON 兼容：`ClipboardStore.decode` 支持旧字符串数组 `["a","b"]`（`ClipboardStore.kt:19-20/184`）；测试 `ClipboardStoreTest.kt:212-221` 覆盖 legacy 数组 + 转义，`:224-229` 覆盖损坏 JSON 空回退。
- overlay 占位：`NativeInputView.overlayHost` 顶边对齐折叠栏底部、`MATCH_PARENT`（`:81-83`）；开剪贴板时键盘 `INVISIBLE` 不 `GONE`，窗口高度恒 = 折叠栏 + 键区（`:170-177`）。
- 测试：`ClipPanelPolicyTest.kt` 6 例、`ClipboardStoreTest.kt` 21 例。

### 6. 激活键高亮 — PASS

- 策略 `KeyHighlightPolicy.kt`：
  - `ACTIVE_FILL_FLAT=0x4D7FA6E8`（≈30%）、`ACTIVE_FILL_GLASS=0x6687AEE8`（=40%），均为半透明蓝灰，非纯白（`:12/15`）；
  - `ACTIVE_STROKE`（`:18`）、`ACTIVE_TEXT=0xFFEAF2FF`（`:21`）；`activeFill/activeStroke/activeText`（`:30-36`）；
  - `isActive` 覆盖 Shift/Caps、数字·符号页、lang 键（`:45-57`）；`compositeOver/relativeLuminance/contrastRatio/activeComposite` 提供对比度合成（`:60-92`）。
- 接入 `KeyboardView.drawKey`（`:1037-1122`）：Shift/Caps/数字·符号/lang 统一 `softActive`（`:1044-1047`），纯色/玻璃分支分别取 `activeFill(false/true)`（`:1053/1069`），描边 `drawActiveStroke`（`:1059/1080/1125-1133`），前景 `activeText`（`:1091`）；`drawLangKey` 用 `isActive(KEY_LANG,…)` + `activeText`（`:1232-1237`）。
- 旧纯白 Shift 实底已移除：`shiftOn` 零命中；`0xFFFFFFFF` 实底仅出现在注释（`:997/1043`）。
- 测试：`KeyHighlightPolicyTest.kt` 4 例。

### 7. 候选栏 — PASS

- 无 topChevron 分支（见 3 清理项）。
- 右侧锚点：竖线 `dividerX = width - DIVIDER_RIGHT_DP(42dp)*density`（`CandidateBar.kt:525-526`；`CandidateSpacing.kt:24`）；箭头中心 `cx = width - CHEVRON_RIGHT_DP(20dp)*density`，热区右边界 = 面板宽，y ∈ `[rowTop, rowTop+rowH]`（`CandidateSpacing.kt:157-177`）；折叠/展开两分支同位同尺寸（`CandidateBar.kt:646/663-669/677+`）。
- 高度：`foldedHeightPx()` 未变（`CandidateBar.kt:107`）；展开态 `kbH = expandedKeyboardHeight()`（注入 `keyboard.height`，`NativeInputView.kt:70`），`target=PanelLayoutPolicy.panelHeightPx(foldedH, extra)`（`CandidateBar.kt:631-634`）；滚动层 `clipRect(0, contentTop, width, height)`，从拼音行下沿向下覆盖键区，不向上（`CandidateBar.kt:812-816`）。
- 横滑：`rowOffset` 新候选集合归零（`:478`）；`clampOffset` 钳制 `[0, total-slots]`（`CandidateSpacing.kt:111-115`）；拖拽翻页后再次钳制（`CandidateBar.kt:1117-1124/1149-1156`）；槽位全局下标 `rowOffset + i`（`:660`）。
- 槽位分档：单字 ≤8、双字词语 ≤6、三/四字 ≤5（`PreferenceRules.kt:28/32-35`）；`effectiveSlotCount` 经 `CandidateSpacing.slotCountForWidths` 按固定字号实际宽度减槽（`CandidateBar.kt:515-522`；`CandidateSpacing.kt:49-62`）；`layoutRow` 等距、首候选左起 `sidePad`（`CandidateSpacing.kt:83-106`）。
- 测试数：`CandidateSpacingTest.kt` **14** 例、`PanelLayoutPolicyTest.kt` **7** 例（与要求一致）。

### 8. 英文候选 — PASS

- 策略 `EnglishWordPolicy.kt`：纯小写字母且长度 ≥3（`:28-31`）；查 `EnglishCommonWords` HashSet（`:32`）；`segmentCount(preedit) >= 1`（可切合法拼音）→ `APPEND`，否则 `TOP`（`:34`）。
- 接入 `ImeService.injectEnglishWord`：`TOP` 插首候选（`outMap[0]=-1`），`APPEND` 追加尾部（`:2200-2210`）。
- 词表 `EnglishCommonWords.kt`：`setOf(...)` 内存 HashSet + `displayOf` 大小写覆盖（`:7/6424`）；`teacher/glass/class/shipping/hello/world/you/are/can/dvd/water/phone/meeting` 均在表内；`nihao/shijian` 不在英文表（纯拼音不被拦截）。
- 无每键 SQLite：`EnglishWordPolicy.kt` / `EnglishCommonWords.kt` 内无 `sqlite/database/rawQuery/openHelper`（命中仅为注释与词表字面量 `database/query`）。
- 测试：`EnglishWordPolicyTest.kt` **8** 例（置顶 / 拼音同形词仅追加 / 纯拼音不拦截 / 混输交尾词策略 / 短词不介入 / 非字母拒绝 / 大小写保留 / 10 万次查表基准）。
- 备注：置顶/追加的最终行为属运行期断言，本轮未跑 JVM 测试，需编译后复核 `you/are/can` 被判 `APPEND`、`hello/world` 被判 `TOP`。

### 9. 常用词库 — PASS（观察项）

- 产物齐备：
  - 数据源 `tools/lexicon/common_lexicon.tsv`（1006 个非注释行，含科技流行/金融经济/成语/地名/人名/品牌/中英混输/英文缩写分类）；
  - 合并脚本 `scripts/merge-common-lexicon.py`（幂等、离线、`integrity_check`，规则注释齐全）；
  - 许可来源 `assets/dict/licenses/common-lexicon-project-origin.txt`（标注 2.0.46 原创、GPL-3.0 分发）；
  - `assets/dict/README.md:1/16/61` 标注 2.0.46 与 101 条净新增口径。
- sqlite 抽查（Python `sqlite3`，只读）：
  - `msime-pinyin.db`：`大模型(da'mo'xing,10865)`、`智能体(zhi'neng'ti,20000)`、`股票`、`基金`、`涨停(zhang'ting,25475)`、`智能驾驶`、`人工智能`、`机器人` 命中。
  - `msime-english.db english_words`：`AI(ai)`、`K线(kxian)`、`GDP`、`CPI`、`IPO`、`ETF(etf)`、`PE`、`PB`、`ROE`、`A股`、`B站` 命中；`AI金龙(aijinlong,AI金龙)` 在 english.db（非 pinyin.db，符合“含拉丁字母进 english_words”规则）。
- 观察项 **9.A**：README 称“本批净新增 101 条（pinyin 72 / english 29）”，静态无基线 DB 无法核对净增条数；TSV 1006 行多为与既有库重叠的选录。建议以合并脚本 `--dry-run` 输出或基线 diff 复核该数字。

### 10. 深色 opacity / blur + AGSL — PASS

- `GlassSettingsPolicy.kt`：深色不短路（`:43-52`）；`opacityPercent.coerceIn(0,100)`（`:41`）；模糊不可用时深色压到 `MIN_DARK_OPACITY_PERCENT=80` → alpha 地板 `80*255/100=204`（`:22/45/59`），`readable` 按 `alpha >= minDarkAlpha` 判定（`:51`）。
- `GlassDegradePolicy.kt`：档位 `NORMAL/REDUCED/OFF`（`:9`）；慢帧预算 `20.0ms`、恢复预算 `13.5ms`（`:59-60`）；`minSamples=4`、降级 streak 4、恢复 streak 12、中间带计数衰减、逐级恢复（`:73-100/110-120`）。
- `LiquidGlassShader.kt`：单通道 `RuntimeShader`，入口 `half4 main(float2 xy)`，`content.eval` 采样（`:54-93`）；源码内无 `if/else/for/while`/三元 `?:`（测试 `:47-51` 静态断言）。
- `LiquidGlassEffect.kt`：链顺序 blur → 饱和度色调 → runtimeShader（`createChainEffect(tone, shaderEffect)`，`:65-87`）；uniform 在构造时一次性设置（`:71-80`）；`prewarm()` 异步预热 + try/catch（`:34-49`）；`buildChain/buildFallback` 全路径 try/catch 回退（`:64-104`）。
- `NativeBackdrop.kt`：`isSupported()` 按 SDK FULL 3700002 判定（`:22/41-42`）；`applyLiquidGlass` 链失败回退纯 blur（`:52-68`）；档位变化 `replayRegistered` 重放（`:38/81-87`）。`GlassBlurWindow.kt`：子窗口 `setBackgroundBlurRadius` + 降级档位 + 异常兜底（`:64/125/136/150/164/257/274`）。
- ImeService 接线：`panelColor()` 经 `GlassSettingsPolicy.panelStyle`（`:1060-1068`）；`applyAppearance()` 末尾调 `syncGlassBlur()`，不以 `!glassEnabled` 短路（`:1103-1125`）；`setupGlass` 只置透明窗口、不再由主题短路面板透明度（`:1150-1173`）；`syncGlassBlur` 仅按 SDK/blurDp/附着/边界高度早退（`:1181-1203`）；FrameMetrics 回调 `performanceMetrics.recordFrame` 同时 `GlassPerfBridge.recordFrame(totalMs)`（`:396-401`）。
- 权限/采集：玻璃链路无 `MediaProjection`、无新增 `uses-permission`；Manifest 仍零业务权限。
- 测试：`GlassDegradePolicyTest.kt` 10 例、`GlassSettingsPolicyTest.kt` 6 例、`LiquidGlassShaderTest.kt` 6 例。

---

## 三、需编译/跑测后复核的静态不可证项

1. 全部 JVM 测试实际通过与否（本轮未执行）；重点：`EnglishWordPolicyTest` 置顶/追加判定、`PinyinCorrection*` 候选顺序断言。
2. `EnglishCommonWords` 表内 `you/are/can` 的 `segmentCount` 是否 ≥1（决定 APPEND 路径正确）。
3. AGSL 着色器在真机/模拟器的 `RuntimeShader` 解析与链效果回退（静态无法验证渲染结果）。
4. 词典“净新增 101 条”口径需基线 DB 或合并脚本 dry-run 复核（见 9.A）。

## 四、汇总

- 必须修复（FAIL）：**`KeyboardView.kt` 死代码与未用 Paint 字段未清**（323/324/326/592/724/977/1197），删除即可，无行为依赖。
- 建议清理（观察项）：`composeInput` 字段改名（2.A）；设置页 `previewBox` 自检块是否保留（2.B）；核对 README 净增词条数（9.A）。
- 其余 8 大项（命名、Compose 残留、发送键、剪贴板、高亮、候选栏、英文词、玻璃链路）静态核对通过。
