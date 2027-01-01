# 米兰键盘 v0.9.281 审计：键帽视觉对齐参考截图

## 目标
用户提供深色键盘参考截图，要求「键的设计要像图片」。按参考截图（OPPO PLJ110 竖屏 1256×2760 @density 3.25）逐项实测并落地到 `KeyboardPalette` / `KeyboardView` / `LangKeyPolicy`。

## 实测与改动
- **色板**：底板 `#161616`；字母/逗号/空格/拼英键 `#393939`；Shift/退格/123/动作键 `#242424`；键帽描边 `#414141`（0.8dp）；主文字 `#ECECEC`；键顶符号 `#868686`；禁用动作文字 `#5C5C5C`；工具栏圆钮 `#393939`。
- **深色玻璃键帽**：由 15% 半透明白改为参考截图实色键帽，背景模糊背板仍保留（`DARK_GLASS_PANEL_RGB = #161616`），顶部高光收淡到 4% 白，避免被亮背景洗成灰白。
- **几何**：`SIDE_PAD_DP=8.3`、`GAP_DP=5.5`、`ROW_GAP_DP=10.8`、`KEY_ASPECT=1.346`、圆角 `8dp`；`fnWeight=1.585`（Shift/退格 165px@3.25），行 3 首尾间隙统一 5.5dp；实测 1256px 宽下键宽 104.1px、键高 140.1px、间隙 17.9px、行距 35.1px。
- **底行**：`LANG_WEIGHT=1.21` 与逗号键同宽（126px@3.25），`SPACE_WEIGHT=4.40`，底行总权重 10.86 不溢出屏幕；空格键中央绘制 5 柱波形图标（高约 18.2dp，与参考图 59px@3.25 一致；仅装饰，输入语义不变）。
- **字号**：字母 `0.45×键高`、基线 `0.735×键高`；键顶符号 `0.16×键高`、中心 `0.182×键高`；底行文字 `0.46×键高`；拼/英主字 `0.285×键高`、副字 `0.195×键高`、弧线半径 `0.06×键高`。
- **浅色主题**：保留既有浅色液态玻璃材质，仅随全局几何/字号/空格波形调整。

## 验证
- 更新并跑通 `Ios27KeyboardPaletteTest`、`GlassSettingsPolicyTest`、`GlassPanelPolishV09274Test`、`KeyboardGeometryV0993Test`、`NumericKeypadPolicyTest`、`ToolbarIconToneTest`、`CandidateSpacingTest` 等定向单测；全量 `testDebugUnitTest`、`scripts/run-selftest.sh`、`scripts/verify-all.sh` 与 release APK 构建见提交/发布记录。
- 模拟器 API34 安装 release APK 实机核对深/浅色键盘截图、点击/上滑/退格/空格波形/语言键/动作键与候选输入回归。
