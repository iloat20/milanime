# v0.9.275：白天（浅色）玻璃对比参考图修正

## 背景
用户贴出 v0.9.274 白天键盘实机截图并要求「对比参考图修改」。对照深色参考图（透明磨砂背板 + 半透明键帽透出背景模糊色、
圆润键帽、柔和玻璃边）逐项比对，浅色版存在：
1. 键帽 68% 白 + 30% 顶光叠成近实白（实测 #F3F3F3），背景模糊色透不过键帽；
2. 键帽和工具栏圆钮用 8% 黑描边，呈现灰黑"贴纸线"，参考图没有这种暗描边；
3. 浅色键帽圆角 6dp，比参考图/深色的 7.5dp 更方；
4. 浅色键投影 6% 黑 + 2.2dp 模糊，在浅底上把键缝染成一条条灰带；工具栏圆钮投影同样偏重。

## 修改
### `KeyboardPalette.kt`（浅色玻璃色板）
- `LIGHT_GLASS_KEY_FILL`：`0xADFFFFFF`（68% 白）→ `0x8CFFFFFF`（55% 白）；
- `LIGHT_GLASS_KEY_STROKE`：`0x14000000`（8% 黑）→ `0x66FFFFFF`（40% 白玻璃高光边）；
- `LIGHT_GLASS_KEY_SHEEN_TOP`：`0x4DFFFFFF`（30%）→ `0x29FFFFFF`（16%），顶光保留但不压成实白；
- `LIGHT_GLASS_TOOL_FILL` `0xB3FFFFFF` → `0x8CFFFFFF`，`LIGHT_GLASS_TOOL_PRESSED` `0xD9FFFFFF` → `0xB8FFFFFF`。

### `KeyboardView.kt`
- `keyGlassRadiusDp`：`6f` → `7.5f`，浅色玻璃键帽圆角对齐深色/参考图的圆润度（其余布局不变）。
- 玻璃键投影按深浅色分开：浅色用 `glassShadowFilterLight`（1.6dp 模糊）+ `0x0B000000`（约 4.3% 黑）+ 更小下移，
  键缝不再被灰影填满；深色保持原 2.2dp / 6% / 偏移不变。

### `CandidateBar.kt`
- 浅色玻璃工具栏圆钮：投影由 `0x12000000` 降到 `0x0C000000`；未按下态叠 0.8dp `LIGHT_GLASS_KEY_STROKE` 白高光边
  （`toolBorderPaint`），与浅色键帽同一套玻璃轮廓；深色圆钮与按下态不变。

## 未改动
- 面板顶部 19dp 圆角 + 圆角裁剪真模糊 + 顶部三层柔边、浅色面板渐变公式（`lightGlassTopAlpha/BottomAlpha`）不变；
- 深色所有色板/圆角/阴影不变，仅新增浅色分支。

## 测试
- `LightGlassThemeTest` 更新浅色键帽/圆钮/描边断言到新色值；
- `GlassPanelPolishV09274Test` 更新浅色顶光常量断言为 `0x29FFFFFF`。

## 版本
- versionCode `315` → `316`，versionName `0.9.274` → `0.9.275`。
