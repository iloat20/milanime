# v0.9.271：深色透明键盘柔边只保留顶部

## 需求
v0.9.270 的三层柔边沿整个圆角矩形一圈绘制，纯黑背景下键盘左右两侧仍各有一条竖向亮边。用户要求：左右两边不要亮边，上面的亮边可以有。

## 修改
- `ImeAppearanceController.panelDrawable()`：三层同心柔边不再铺满整圈，改为 `LayerDrawable(base, TopOnlyDrawable(rim, r))`。
- 新增 `TopOnlyDrawable : DrawableWrapper`：绘制前 `clipRect` 到 `[top, top + 圆角半径]`，只保留上沿横边和顶部左右圆角（切在圆角与竖边相切处），左右竖边与底部不画。
- 背板渐变填充、19dp 顶部圆角、毛玻璃子窗口圆角 Outline、键帽 15% 白 + 0.8dp 细边不变。

## 验收
- `./gradlew testDebugUnitTest assembleRelease`、`scripts/verify-all.sh`、隐私体检、41 项逻辑自测、文档一致性全部通过。

## 版本
- versionCode `311` → `312`，versionName `0.9.270` → `0.9.271`。
