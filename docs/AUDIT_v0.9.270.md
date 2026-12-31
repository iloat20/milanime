# v0.9.270：深色透明键盘去掉亮描边，改柔和边缘

## 现象
v0.9.269 的键盘面板顶部圆角（19dp）与参考截图逐像素重合，但纯黑背景（如深色笔记 App）下，圆角外圈那条 0.8dp 浅色发丝线会把弧线勾成一条生硬的亮弧，看起来「圆角弧度不对」。

## 修改
- `ImeAppearanceController.panelDrawable()`：深色玻璃面板不再 `setStroke(0.8dp, DARK_GLASS_HAIRLINE)`；返回 `LayerDrawable`，在渐变背板之上叠三层同心圆角描边（半径逐层内缩 0 / 0.8 / 1.8dp），由外向内渐淡：
  - `DARK_GLASS_RIM_OUTER = 0x0EFFFFFF`（约 5.5% 白，0.6dp）
  - `DARK_GLASS_RIM_MID = 0x08FFFFFF`（约 3.1% 白，0.9dp）
  - `DARK_GLASS_RIM_INNER = 0x04FFFFFF`（约 1.6% 白，1.4dp）
- `KeyboardPalette`：删除 `DARK_GLASS_HAIRLINE`，新增上述三个柔边常量。
- 背板透明度映射、19dp 顶部圆角、`GlassBlurWindow` 圆角 Outline 裁剪、键帽 15% 白与 0.8dp 细描边均保持不变。

## 验收
- `./gradlew testDebugUnitTest assembleRelease`、`scripts/verify-all.sh` 通过；
- 纯黑背景下顶部圆角不再出现单条亮弧，边缘呈柔和渐淡；彩色背景仍由毛玻璃子窗口透出模糊内容。

## 版本
- versionCode `310` → `311`，versionName `0.9.269` → `0.9.270`。
