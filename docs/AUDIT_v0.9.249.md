# v0.9.249 暗色键盘实色修复

## 现象

v0.9.248 实机截图实测：键帽为 `#434645`（设计值 `#5C5E5F`）、底板为 `#282B2A`（设计值 `#2C2E2F`），整体比参考图暗一截。

## 根因

1. 深色键帽 `darkTint(base)` 把色板乘以 `glassOpacity`，而默认「背景不透明度」为 50%，`#5C5E5F` 以 50% 叠在深色宿主上正好得到 `#434645`。
2. 深色面板走 `GlassSettingsPolicy` 的半透明 + 毛玻璃路径，50% 被可读地板抬到 80%，`#2C2E2F` 叠在深色宿主上变成 `#282B2A`；深浅两层半透明叠加进一步放大色差。

## 修复

- `KeyboardView.darkTint` 固定返回不透明色（深色键帽/功能键/动作键均为实色）。
- `GlassSettingsPolicy.panelStyle` 深色分支固定 alpha=255、baseRgb=#2C2E2F、useBlur=false。
- `ImeService.syncGlassBlur` 深色直接关闭毛玻璃子窗口，避免被实色面板遮住的无谓 GPU 开销。
- 「背景不透明度 / 模糊强度」滑杆仅作用于浅色液态玻璃主题；浅色路径不变。

## 验证

- `GlassSettingsPolicyTest` 改为断言深色任意不透明度/模糊组合下都是实色 `#2C2E2F`。
- `testDebugUnitTest assembleRelease` 全绿，签名/隐私检查通过。
