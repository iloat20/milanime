# v0.9.273：白天（浅色）透明磨砂键盘

## 背景
v0.9.268–271 深色模式改为透明磨砂玻璃并迭代出「顶部 19dp 圆角 + 圆角裁剪真模糊 + 顶部三层柔边（左右无亮边）+ 半透明键帽」后，
白天（浅色）模式仍是旧样式：方角、近白实色键帽、工具栏圆钮不透明白、无顶部柔边。用户要求「白天的键盘 UI 也修改」。

## 修改
### `app/src/main/java/com/milanime/KeyboardPalette.kt`
- 新增浅色透明磨砂色板 `LIGHT_GLASS_*`：
  - 键帽半透明白 `0xADFFFFFF`（约 68%），细边 `0x14000000`（8% 黑），工具栏圆钮 `0xB3FFFFFF` / 按下 `0xD9FFFFFF`；
  - 分隔线 `0x1F000000`、拼音角标 `0xFF6E7276`、禁用动作键 `0x66FFFFFF` / 文字 `0xFF8C9093`；
  - 展开候选底 `0xE6F8F8F8`（无 Backdrop）/ `0x8CF8F8F8`（叠加 Backdrop）；
  - 顶部柔边 `LIGHT_GLASS_RIM_OUTER/MID/INNER = 0x80FFFFFF / 0x4DFFFFFF / 0x24FFFFFF`。
- 实色回退用的 `LIGHT_PLATTER / LIGHT_KEY_FILL / LIGHT_PREDICTION_CAPSULE …` 常量保留。

### `app/src/main/java/com/milanime/GlassSettingsPolicy.kt`
- 新增 `lightGlassTopAlpha(opacity, blurAvailable)` / `lightGlassBottomAlpha(opacity, blurAvailable)`：模糊可用时沿用 50%→50%/70% 白罩映射；
  模糊不可用或关闭时抬到 `MIN_LIGHT_FALLBACK_ALPHA (235 ≈ 92%)` 可读浅底兜底。

### `app/src/main/java/com/milanime/ImeAppearanceController.kt`
- 面板圆角：`corners = glass || Prefs.corners(ctx)` —— 透明磨砂下深浅色统一 19dp 顶部圆角，实色回退才听设置项。
- 浅色面板渐变改用上述 `lightGlassTopAlpha/BottomAlpha`。
- 柔边不再只给深色：浅色同样三层同心柔边 + `TopOnlyDrawable`（只画顶部上沿与两圆角，左右两侧与底部不画亮边）。
- `syncGlassBlur`：`cornerTopPx = PANEL_CORNER_DP * density`（不再区分深浅色），浅色模糊子窗口也按 19dp 顶部圆角裁剪。

### `app/src/main/java/com/milanime/KeyboardView.kt`
- 浅色玻璃键帽由不透明 `LIGHT_KEY_FILL` 改为半透明 `LIGHT_GLASS_KEY_FILL`（字母/功能/空格/Shift 同材质）。
- 玻璃细边 `drawDarkGlassKeyBorder` → `drawGlassKeyBorder(color)`，浅色用 `LIGHT_GLASS_KEY_STROKE`。
- 浅色禁用动作键改用半透明 `LIGHT_GLASS_ACTION_DISABLED` / `LIGHT_GLASS_ACTION_DISABLED_TEXT`；键顶角标改用 `LIGHT_GLASS_SUB_TEXT`。
- 删除不再使用的 `colorGlassActionDisabled / colorGlassActionDisabledText`。

### `app/src/main/java/com/milanime/CandidateBar.kt`
- 浅色玻璃：工具栏圆钮底色/按压态改用 `LIGHT_GLASS_TOOL_FILL / PRESSED`，分隔线用 `LIGHT_GLASS_DIVIDER`，
  展开候选底（有/无原生 Backdrop）改用 `LIGHT_GLASS_BACKDROP_BG / EXPANDED_BG`。

## 测试
- 新增 `app/src/test/java/com/milanime/LightGlassThemeTest.kt`：浅色玻璃色板半透明、圆角/模糊/顶部柔边接线、半透明键帽与工具栏、模糊不可用兜底。
- `Ios27KeyboardPaletteTest` 更新浅色键帽断言为 `LIGHT_GLASS_KEY_FILL`。

## 版本
- versionCode `313` → `314`，versionName `0.9.272` → `0.9.273`。
