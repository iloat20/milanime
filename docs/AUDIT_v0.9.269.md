# v0.9.269：深色透明键盘圆角修正

## 现象
装上 v0.9.268 后，深色透明键盘左上角圆角外仍可见一小块方形暗色背景，且圆角弧度过大，与参考图不一致。

## 根因
1. **圆角外的方形底色**：`GlassBlurWindow` 只给 `GradientDrawable` 设置了 `cornerRadii`（且填色为全透明，outline alpha=0），系统背景模糊按子窗口矩形 surface 渲染，未按圆角裁剪，模糊层在圆角外留下方形底色。
2. **弧度不对**：`PANEL_CORNER_DP` 取 26dp（约 91px@3.5x），而参考截图实测弧线半径约 66–67px ≈ 19dp@3.5x。

## 修复
- `ImeAppearanceController.PANEL_CORNER_DP`：`26f` → `19f`（面板渐变圆角与模糊子窗口顶部圆角共用）。
- `GlassBlurWindow`：背景由全透明 `GradientDrawable`（非均匀 cornerRadii 不进 Outline，且 alpha=0）改为自定义 `BlurWindowBackground`，其 `getOutline` 输出统一 19dp 圆角矩形 Outline（系统 BackgroundBlurDrawable 只认 `Outline.getRadius()`，非均匀 Path 不生效；底部圆角与屏幕圆角重合）；decorView 设 `outlineProvider` + `clipToOutline=true`，圆角/边界变化时 `invalidateOutline()`。系统按窗口背景 Outline 裁剪背景模糊区域，圆角外不再出现方形模糊底色。

## 验收
- `./gradlew testDebugUnitTest`、`assembleRelease`、`scripts/verify-all.sh` 通过；
- 深色透明键盘顶部圆角弧度与参考图一致（19dp），圆角外不再出现方形模糊底色。

## 版本
- versionCode `309` → `310`，versionName `0.9.268` → `0.9.269`。
