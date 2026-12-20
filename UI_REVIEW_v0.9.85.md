# milanime v0.9.85 独立 UI 审查报告

- 审查日期：2026-12-19（Asia/Shanghai）
- 版本：versionName `0.9.85` / versionCode `126`（`app/build.gradle` 22–23）
- 审查方式：只读静态审查（Read / Grep / 既有测试结果），**未修改任何文件、未运行 gradle / cargo**
- 审查范围：`NativeInputView.kt`、`CandidateBar.kt`、`KeyboardView.kt`、`SafeInputView.kt`、`ImeInputView.kt`、`ClipboardPanel.kt`、`ClipboardStore.kt`、`UiConstants.kt`、`ClipPanelPolicy.kt`、`KeyHighlightPolicy.kt`、`GlassSettingsPolicy.kt`，及对应 JUnit 测试

> 测试执行说明：本回合未重新执行构建。磁盘上 `app/build/test-results/testDebugUnitTest/` 为既有 JUnit 结果（2026-12-19 00:36），下列 6 个套件均为 0 failures / 0 errors：
> ClipPanelPolicyTest 6、KeyHighlightPolicyTest 4、CandidateSpacingTest 14、PanelLayoutPolicyTest 7、ClipboardStoreTest 21、GlassSettingsPolicyTest 6。

---

## 一、逐项结论总表

| # | 审查项 | 结论 | 关键证据 |
|---|---|---|---|
| 1 | 剪贴板面板（布局 / 玻璃卡片 / 首屏 5 条 / 更多提示 / 空态 / 接线） | **PASS**（附低风险） | ClipboardPanel.kt:70–195；ClipPanelPolicy.kt:13–86；ImeService.kt:2513–2581；NativeInputView.kt:170–186 |
| 2 | Shift / CapsLock / 功能键激活态柔和高亮 | **PASS** | KeyHighlightPolicy.kt:12–57；KeyboardView.kt:1044–1133、1232–1237 |
| 3 | 候选栏（锚点固定 / 等高 / 横滑 / 槽位规则 / 网格覆盖） | **PASS**（附风险） | CandidateBar.kt:107、515–534、624–704、803–814、904–909、1018–1024、1106–1208；CandidateSpacing.kt:15–184 |
| 4 | 设置页（无玻璃预览块 / 页头副标题 / 关于英文名 / 滑杆深浅生效 / 原生 View） | **PASS** | SettingsActivity.kt:13–18、165–179、327–363、526；strings.xml:9–10 |
| 5 | 深色模式 opacity / blur 透传 | **CONDITIONAL（部分 FAIL）** | ImeService.kt:1060–1125、1181–1221；KeyboardView.kt:716–721、1003–1009、1068–1077；GlassSettingsPolicy.kt:37–58 |

---

## 二、分项证据

### 1) 剪贴板面板 —— PASS

**1.1 标题栏独立成行，列表不与标题重叠**

- 根 `LinearLayout` 竖直排列：header 先加（ClipboardPanel.kt:95），scroll 次之（:106），footerHint 最后（:117）。
- 布局不变量由纯策略保证：`ClipPanelPolicy.layout` 中 `listTop = header`（ClipPanelPolicy.kt:77–82），`VerticalLayout.overlaps` 恒为 false（:61）。
- `onMeasure` 先单独量 header（:144–145），scroll 按 `EXACTLY` 量 `lay.listHeight`（:164），高度来自策略而非父级 AT_MOST。
- 测试：`headerNeverOverlapsList`（listTop==headerBottom、不越界）、`headerNeverOverlapsEvenWhenPanelTooShort`（面板过短仍不重叠、列表高 0）。

**1.2 卡片为通透液态玻璃，非实色灰块**

- 卡片背景 `cardBackground()`：渐变 `0x3AFFFFFF → 0x12FFFFFF`（alpha 约 23%→7%），1dp 细描边，16dp 圆角（ClipboardPanel.kt:301–308）。
- 外层面板深色半透明底 `0xB8121216`（:61–67），非 `0x80FFFFFF` 实色白、非实心灰。
- 文字高对比亮白：主文字 `0xFFF3F5F8`、次要 `0xA6FFFFFF`（:40–41）。

**1.3 首屏最多 5 条，超出可滚动并给出提示**

- `MAX_VISIBLE_ROWS = 5`（ClipPanelPolicy.kt:13）；`ROW_STRIDE_DP = 62`（:16）。
- `visibleRows` 封顶 5（:19–20）；`scrollHeightPx` 按整行收缩（:36–47）。
- `hasMore(total) = total > 5`（:23–24）；`moreLabel` 输出「还有 N 条，下滑查看」（:27–30）。
- 面板接线：`refresh` 中 >5 条时 footerHint 可见并带 ↓ 前缀（ClipboardPanel.kt:185–191）；不足 5 条按实际条目数收缩（:155、:162），不留大片空白。
- 测试：`firstScreenShowsAtMostFiveRows`、`fewerThanFiveItemsShrinkListWithoutBlank`、`scrollHeightClampsToAvailableHeight`、`moreHintOnlyWhenMoreThanFive`。

**1.4 按钮触控尺寸 / 空态 / 索引一致**

- 页头操作按钮与条目「固定 / 取消固定 / 删除」均 `minHeight = 40dp`、`minWidth = 48dp`（:128–129、:292–293），带 `contentDescription`（:132、:296）。
- 空态卡片：标题「剪贴板是空的」+ 副提示「复制文字后会自动出现在这里」（:314–343）。
- 索引一致：`refresh` 用 `forEachIndexed`（:184），`onPin(i)` / `onDelete(i)` 复用同一序号；ImeService 侧有越界判断（ImeService.kt:2527、2535）。
- 预览截断：`safePreview` 超 200 字预截断加省略号（:233、:349–356）；预览 `maxLines = 1`（:236），满足 ≤2 行要求。

**1.5 隐私 / 持久化兼容**

- `privateInput` 判断在位：敏感输入框直接 `return`，不采集不落盘（ImeService.kt:2477）。
- 向后兼容旧 JSON 字符串数组：`decode` 对 `String` 元素按 `ClipEntry(el, 0L, false)` 入账（ClipboardStore.kt:184）；解析失败回空列表不抛异常（:190–192）。
- 排序：pinned 永远在前，区块内时间倒序（:128–139）；超 30 条优先丢未固定最旧（:142–151）；纯本地 SharedPreferences，无网络/权限引用。
- 测试：`decodeLegacyStringArray`、`decodeNullOrBlankOrBrokenReturnsEmpty`、`pinnedBlockStaysFrontAndSortedByTimeDesc`、`truncateDropsOldestUnpinnedFirst` 等共 21 例全绿。

**1.6 ImeService 接线真实使用新面板，关闭后键盘恢复、不撑高**

- `ensureClipboardPanel` 懒创建并 `attachOverlay`（ImeService.kt:2513–2546）。
- `openClipboard`：先 `captureClipboard()` 再 `refreshClipboardPanel()`，键盘 `INVISIBLE` 占位，面板 VISIBLE（:2548–2558）。
- `closeClipboard`：面板 GONE，键盘恢复 VISIBLE（:2560–2567；NativeInputView.kt:170–177）。
- `pickClipboard`：先关面板再上屏（:2570–2581）。
- 覆盖层只占键区：`overlayHost` topMargin = 折叠栏高（NativeInputView.kt:81–83），不覆盖候选栏；高度恒 = 折叠栏 + 键区，窗口不跳（`PanelLayoutPolicy.panelHeightPx`，见第 3 项）。

### 2) Shift / CapsLock / 功能键激活态高亮 —— PASS

**2.1 色板与规则**

- 纯色模式激活底 `ACTIVE_FILL_FLAT = 0x4D7FA6E8`（30% 蓝灰）；玻璃模式 `ACTIVE_FILL_GLASS = 0x6687AEE8`（40%）（KeyHighlightPolicy.kt:12–15）。
- 描边 `ACTIVE_STROKE = 0x73C4D8F5`（:18）；前景 `ACTIVE_TEXT = 0xFFEAF2FF`（:21）。
- `isActive`：Shift = `effectiveShift || capsLocked`；数字/符号页键按当前页；语言键 = `!chineseMode`（:45–57）。
- 对比度：`contrastRatio` WCAG 实现（:83–89）；`activeComposite` 叠在 `KEYBOARD_BG = 0xFF050505` 上（:27、:92）。

**2.2 KeyboardView 接入**

- 逐键调用 `KeyHighlightPolicy.isActive(...)`（KeyboardView.kt:1044–1047）。
- 玻璃模式：激活底 `activeFill(glassMode=true)`（:1053）；激活描边 `drawActiveStroke`（:1059、:1125–1133）。
- 纯色模式：激活底 `activeFill(glassMode=false)`（:1069）；描边（:1080）；按下叠加 `ACTIVE_PRESS_OVERLAY`（:1082–1083）。
- 前景：激活态统一 `activeText()`（:1091）；语言键激活前景同步（:1232–1237）。
- Caps Lock 圆点提示用激活前景色（:1117–1120）。

**2.3 旧纯白实底已移除**

- 旧 `colorKeyGlassSolid = 0xE35586D8` 仅剩声明（KeyboardView.kt:273），无任何使用点；未发现 `0xFFFFFFFF` 纯白实底填充分支。
- 测试：`activeFillIsTranslucentTintNotOpaqueWhite`（alpha 区间 + 禁纯白/近白）、`activeTextReadableOnTintOverDarkKeyboard`（对比度 ≥4.5、亮度 <0.35）、`compositeOverAndContrastSanity`、`activeStateRules` 共 4 例全绿。

### 3) 候选栏 —— PASS（附风险）

**3.1 无 topChevron / 箭头进入预编辑行的分支**

- 全文件无 `topChevron` / `needsTopChevron` 调用残留（`CandidateSpacing.needsTopChevron` 已不在生产路径）。
- 折叠箭头与收起箭头矩形均由 `CandidateSpacing.slotFixedChevronRect` 计算（CandidateBar.kt:646、:697；CandidateSpacing.kt:157–177）：
  - `chevronRectRight == widthPx`；`chevronCx == widthPx - 20dp·density`；
  - `chevronRectTop == rowTop(contentTop)`；`chevronRectBottom == contentTop + rowH·density`；
  - 竖线 `dividerX == widthPx - 42dp·density`。
- 矩形 top 恒在候选行内，不进入预编辑行 `[0, contentTop)`。
- 测试：`chevronAnchorPinnedToRightEdgeOfCandidateRow`、`anchorDoesNotIntersectSlotWhenSlotStaysLeftOfDivider`、`anchorGeometryIndependentOfCandidateCountAndFont`。

**3.2 候选槽位不越竖线、文字裁剪在槽内**

- 候选区可用宽 `dividerX - sidePad·density`（CandidateBar.kt:529–530、:653）；`layoutRow` 槽位右界 ≤ `availablePx`（CandidateSpacing.kt:101）。
- 候选文字 `drawFixedText` 逐槽 `clipRect(rect)`（CandidateBar.kt:904–909），不溢出到箭头/竖线。
- 槽位全局下标 = `rowOffset + i`（:660），点击映射与上屏 index 一致。

**3.3 高度恒定，三态不跳窗**

- 折叠高度 `foldedHeightPx()` 仅由 `topPad+preH+bottomPad+rowH` 决定，不随候选数/箭头变化（:107）。
- 展开态 `onMeasure`：`target = foldedH + injectedKbH`（:626–634）；`kbH` 来自宿主注入的 `keyboard.height`（:70、:631），**不取父级 AT_MOST 最大值**；为 0 时回退封顶 260dp（:632）。
- 等高策略：`PanelLayoutPolicy.panelHeightPx(folded, keyboard)`（:633）；`overlayHeightPx == keyboard`；`clampScroll` 钳制滚动范围。
- 测试：`panelHeightEqualsFoldedBarPlusKeyboard`、`panelHeightStableAcrossFoldedExpandedClipboard`、`overlayHeightEqualsKeyboardHeight`、`scrollClampedToContentRange`、`noScrollWhenContentFitsArea`、`expandedGridStartsBelowPreeditRowAndCoversKeyboardArea`、`panelHeightUnchangedWhetherGridOrClipboardOpen` 共 7 例全绿。

**3.4 横滑窗口：归零 / 钳制 / 不误上屏**

- 新候选集合 `rowOffset = 0`（:478）；`rowDragAccum`、`rowPaging` 复位（:479–480）。
- MOVE 累计位移翻窗，`clampOffset` 钳到 `[0, total-slots]`（:1119–1124、:1151–1156）。
- 翻页手势抬手：`rowPaging` → `resetPress()`，**不上屏任何候选**（:1203–1208）；长按抬手同样不上屏（:1210–1214）。
- 命中坐标还原：展开态 `ry = y + gridScrollY` 仅用于 `KIND_SELECT`，固定层用原始 y（:1022–1024）。
- 测试：`offsetClampedToZeroBasedRange`、`swipeStepPagesForwardAndBackwardWithinBounds`、`freshCandidateSetResetsOffsetToZero`。

**3.5 槽位规则与固定字号**

- 单字 → 上限（默认 8）；两字词 → ≤6；三/四字 → ≤5（`PreferenceRules.candidateSlotLimit`，PreferenceRules.kt:32–37）。
- `slotCountForWidths` 按实际文字宽度 + 最小间距递减槽位，**不压缩字号/字距**（CandidateSpacing.kt:49–62）；`candTextSize` 固定取偏好值（CandidateBar.kt:311、:165）。
- 等距：`layoutRow` 相邻边缘间距一致（CandidateSpacing.kt:93–103）；首候选 left = sidePad（:96）；外扩间距被 `MAX_SLOT_GAP_DP` 截断（:94）。
- 超长短语最低回退 1 槽，不返回 0/负（:55–61）。
- 测试：`singleCharCandidatesFitEightSlots`、`twoCharCandidatesDefaultSixThenReduceByWidth`、`threeFourCharCandidatesCappedAtFive`、`superLongCandidateDoesNotBreakSlotCount`、`fitsChecksTotalWidthWithMinGap`、`rowLayoutFirstCandidateStartsAtSidePad`、`rowLayoutKeepsUniformEdgeGaps`、`rowLayoutCapsOuterExpansionWhenFewCandidates`。

**3.6 展开网格向下覆盖键区**

- 网格首行 `top0 = contentTop`（CandidateBar.kt:681）；绘制 `clipRect(0, contentTop, width, height)`（:814），不向上展开到预编辑行。
- 网格滚动 `clampGridScroll` 钳制（:620–622）；收起按钮固定层最后绘制，滚动后垫同色底（:827–848）。

### 4) 设置页 —— PASS

- **无**「液态玻璃预览 / Vitro / Compose / 外观模式」块：`SettingsActivity.kt` 内仅 `setContentView`（:555、:576），无 `setContent` / Compose 依赖；无 `Vitro` / `vitro` / `外观模式` / `glassPreview` 字符串。
- 页头副标题：`settings_subtitle = milanime`（strings.xml:9），渲染于主标题下方（SettingsActivity.kt:173–179）。
- 关于区：`about_name_en = 英文名：milanime`（strings.xml:10），由 `bodyText` 输出（SettingsActivity.kt:526）。
- 不透明度 / 模糊滑杆深浅色均生效：`sliderRow("背景不透明度…", … Prefs.bgOpacity)`、`sliderRow("高斯模糊强度…", … Prefs.blurDp)`（:362–363）；`GlassSettingsPolicy` 不对深色短路（见第 5 项）。
- 仅原生 View：imports 为 `LinearLayout / ScrollView / SeekBar / Switch / TextView / EditText` 等（:13–18），无 Compose 控件。

### 5) 深色模式 opacity / blur 透传 —— CONDITIONAL（部分 FAIL）

**5.1 已透传的部分（PASS）**

- `panelColor()` 把 `darkTheme`、`bgOpacity`、`blurDp`、`glassBlurActive` 全部交给 `GlassSettingsPolicy.panelStyle`（ImeService.kt:1060–1068）；深色基色 `#050505`，透明度跟随滑杆。
- `applyAppearance()`：
  - `composeInput.setGlassOpacity(Prefs.bgOpacity)`（:1108）；
  - `setBackdropBlur(blurDp·0.55·density)`，钳制 8–32dp（:1109–1112）；
  - 非玻璃模式深色子键底 `panelColor()`（:1118、:1122）。
- `syncGlassBlur()` 透传 `blurDp`（:1182、:1208）；blurDp=0 / 系统不支持 / 被降级时关模糊回退半透明暗底（:1183–1187）。
- 策略测试：`darkBlurAvailableHonorsOpacitySlider`（模糊可用时滑杆 0→全透、50→50%）、`darkThemeIsNotShortCircuitedForBlur`（深色 + blurDp>0 不被短路 useBlur）、`blurDisabledWhenDpZeroRegardlessOfAvailability`、`lightPathKeepsLegacyOpacityMapping`、`opacityIsClamped`、`darkBlurredOutfallKeepsReadableFloor` 共 6 例全绿。

**5.2 未达标的部分（FAIL / 风险）**

- **深色扁平模式键帽不随不透明度滑杆变半透明**：
  - `KeyboardView.setGlassOpacity` 仅在 `glassMode` 下 `invalidate`（KeyboardView.kt:716–721）；`glassOpacity` 实际只在玻璃路径 `glassWhiteColor() / glassBlueColor()` 消费（:1003、:1009）。
  - 深色（`glassEnabled = !night`，ImeService.kt:1155）走 flat 分支：键帽用固定 `colorKey = 0xFF2A2A2A`（KeyboardView.kt:259、:1076），完全不透明；滑杆调小不会让深色键帽变通透。
  - 这与用户反馈「深色键帽仍是实色灰块」一致：**面板背景透传了 opacity，键帽本身没有透传**。
- 建议：flat 分支把 `glassOpacity`（0..1）折算进 `colorKey` 的 alpha（例如 `colorKey` 按 `0.30 + 0.55·opacity` 合成，复用玻璃路径已有系数），或在深色也启用半透明激活/键帽 tint。

---

## 三、FAIL / 风险清单（按优先级）

| 级别 | 位置 | 问题 | 建议 |
|---|---|---|---|
| 中（部分 FAIL） | KeyboardView.kt:1068–1077、716–721、1003–1009 | 深色 flat 键帽固定 `0xFF2A2A2A`，不随「背景不透明度」滑杆变半透明；`glassOpacity` 仅玻璃模式消费 | flat 分支按 opacity 折算键帽 alpha；或深色统一走半透明 tint 键帽 |
| 低 | CandidateBar.kt:631–632 | 首帧 `keyboard.height == 0` 时展开高度回退 `AT_MOST-size - folded` 并封顶 260dp，非键区实测高；极端测量顺序下网格可能偏矮/底部裁切 | 首帧展开延迟到键盘首测完成后再 requestLayout；或回退改用折叠栏 + 保底两行键高 |
| 低 | SafeInputView.kt:316–319 | 兜底视图剪贴板打开时仅 overlay 显隐，未做键盘 `INVISIBLE` 占位（NativeInputView 路径有） | 兜底路径对齐 `setKeyboardHiddenForClipboard` 占位语义（风险仅限诊断兜底场景） |
| 低 | KeyboardView.kt:268–273 等 | `colorKeyGlassFn / colorKeyGlassSpace / colorActionGlass / colorKeyGlassSolid` 为仅声明未用字段（Kotlin 告警，不报错） | 清理死字段；避免后续误用 |
| 低 | ClipboardPanel.kt:236 | 预览 `maxLines = 1`（需求为 ≤2 行），已满足下限；记录备查 | 如需两行预览，改 `maxLines = 2` |

## 四、最高风险的 5 个潜在运行时问题

1. **深色键帽实色不透**：不透明度滑杆在深色模式只改面板底，键帽仍是 `0xFF2A2A2A` 实色灰块；观感与「液态玻璃」目标不符，是最可能被真机再次反馈的问题。
2. **展开首帧 0 高回退**：键盘尚未测出高度时，展开网格高度按 260dp 封顶回退，可能出现网格底部候选被裁、收起按钮错位。
3. **剪贴板 header/列表重叠**：当前由 `ClipPanelPolicy.layout`（listTop==headerBottom）+ onMeasure EXACTLY 量 scroll 双重隔离；若后续改动测量顺序或去掉 header 预量，标题栏会重新压到第一条卡片上。
4. **横滑翻页与滑选竞争**：`rowPaging` 优先判定防误上屏；斜向大位移、快速连滑时 offset 钳制边界需真机复测，确保翻页不吞点按、滑选不被翻页打断。
5. **三态等高边界**：折叠/展开/剪贴板总高恒 = 折叠栏 + 键区；若注入的 `keyboard.height` 在 INVISIBLE 占位路径上回 0，剪贴板面板可能被压到折叠栏高度（窗口高度不跳，但面板内容被裁）。

## 五、未完成 / 未能核实项

- 本回合为只读静态审查，**未实际运行 JUnit 套件**；上述测试通过结论基于磁盘既有 `test-results` XML（2026-12-19 00:36，6 套件 0 失败）。建议在编译/打包流程中复跑 `testDebugUnitTest` 复核。
- 未做真机视觉比对；截图反馈中的「十年间被裁 / 键盘被拉大」在静态层面已由锚点固定 + 注入高度策略覆盖，需真机回归确认。
