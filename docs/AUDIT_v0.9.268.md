# v0.9.268：深色模式透明磨砂键盘（背板透明 + 半透明键帽）

## 需求
用户给出参考截图：深色键盘背板强烈模糊且透明，App 的红/绿/蓝光斑可透出但不可辨内容；键帽为半透明浅灰玻璃（约 15% 白，背景色染色透出），统一圆角、白色文字，动作键保持 #5789DA 蓝，工具栏为半透明圆钮，面板顶部 26dp 圆角与细发丝线。

## 根因（旧实现）
- `ImeAppearanceController` 深色走实色链路：`glassEnabled = !night`，`GlassSettingsPolicy.panelStyle(isDark=true)` 固定 alpha=255/`#2C2E2F`/useBlur=false，`syncGlassBlur` 深色直接隐藏毛玻璃子窗口；
- `KeyboardView`/`CandidateBar` 深色非玻璃分支使用实色 `#5C5E5F`/`#3A3C3D` 键帽与 `#2C2E2F` 底板，导致深色无法透出背景。

## 修复
1. **策略层**（`KeyboardPalette` / `GlassSettingsPolicy`）：
   - 新增深色玻璃色板：背板基色 `#0E0F11`、键帽 `0x26FFFFFF`（15% 白）、细描边 `0x1FFFFFFF`、工具栏圆钮同键帽、分隔线/角标/禁用态/展开底/发丝线；
   - `panelStyle(isDark=true)` 透明度随滑杆映射 0~255，模糊可用时 `useBlur=true`；模糊不可用/关闭时抬到 `MIN_DARK_FALLBACK_ALPHA=225` 兜底保证白字可读；新增 `darkGlassTopAlpha`/`darkGlassBottomAlpha`（默认 50 档约 50%/55% 暗罩）。
2. **外观控制器**（`ImeAppearanceController`）：
   - 深/浅色都启用玻璃链路与 `GlassBlurWindow` 真模糊，由 `darkTheme` 选择配色；
   - 深色 `panelDrawable` 输出 `#0E0F11` 上下渐变 + 强制顶部 26dp 圆角 + 0.8dp 发丝描边；模糊子窗口圆角随主题同步（深色 26dp / 浅色 0）；浅色路径保持不变；
   - `applyAppearance` 同步 `setDarkTheme`；入口视图 `NativeInputView` 背景保持透明。
3. **键盘自绘**（`KeyboardView` / `ImeInputView`）：
   - 新增 `darkTheme` 与玻璃层缓存签名；深色玻璃键帽统一 15% 白半透明 + 0.8dp 细边，圆角 7.5dp（浅色玻璃仍 6dp）；
   - Shift/普通键用半透明玻璃，动作键实色 `#5789DA`（禁用时半透明白），文字/符号/语言键为白色系；
   - 逗号长按浮层、按键放大预览同步深色半透明配色；深色玻璃不透明度不再二次叠加（沿用 v0.9.249 经验）。
4. **候选栏**（`CandidateBar`）：
   - 新增 `darkTheme`/`setDarkTheme`，统一由 `applySurfaceTheme` 应用三套配色（浅色玻璃/深色透明玻璃/实色兜底）；
   - 深色玻璃：面板透明、白字白拼音、首候选蓝、箭头与工具栏线稿用近白 `DARK_*` 色调、圆钮 15% 白半透明、分隔线白色半透明；
   - 展开候选网格使用 `DARK_GLASS_BACKDROP_BG`（原生 Backdrop 生效）或 `DARK_GLASS_EXPANDED_BG`（回退）。
5. **设置页文案**同步为深色透明磨砂说明。
6. **测试**：重写 `GlassSettingsPolicyTest` 覆盖深色透明映射与模糊不可用兜底；更新 `Ios27KeyboardPaletteTest` 校验 `DARK_BASE_RGB=DARK_GLASS_PANEL_RGB` 与深色玻璃常量。

## 验收
- `./gradlew testDebugUnitTest` 通过；
- `./gradlew assembleRelease` 成功，Release APK 仅含 release 构建，已通过签名/隐私/资产体积门禁；
- 深色默认（不透明度 50%、模糊 150px 上限）下：背板半透明 + 真模糊、键帽 15% 白玻璃、动作键 #5789DA、工具栏半透明圆钮、面板顶部 26dp 圆角。

## 版本
- versionCode `308` → `309`，versionName `0.9.267` → `0.9.268`。
