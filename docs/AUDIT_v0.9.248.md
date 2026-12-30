# v0.9.248 暗黑模式外观校准

按用户提供的暗色键盘截图逐项取色并落到统一色板 `KeyboardPalette`：

| 元素 | v0.9.247 | v0.9.248（截图实测） |
|---|---|---|
| 底板 | `#060606` | `#2C2E2F` |
| 字母键 / 空格键帽 | `#2B2B2B` | `#5C5E5F` |
| 功能键帽（Shift/退格/123/逗号/拼英） | `#2B2B2B` | `#3A3C3D` |
| 动作键蓝 | `#007AFF` | `#5789DA` |
| 主文字 / 候选文字 | `#EEEEEE` | `#FFFFFF` |
| 分隔线 | `#2B2B2B` | `#4A4C4E` |
| 工具栏圆钮 | `#2B2B2B` | `#3A3C3D` |
| 工具栏图标 / 箭头 | 60% / 65% 白 | 90% 白（高对比） |

- 浅色液态玻璃主题、全拼逻辑、零权限与离线约束不变。
- 新增 `DARK_KEY_FUNCTION` / `DARK_ACTION_BLUE` 仅用于深色路径，浅色 `SYSTEM_ACTION_BLUE` 保持 `#007AFF`。
- 更新 `Ios27KeyboardPaletteTest`、`ToolbarIconToneTest` 断言，`testDebugUnitTest` 全绿。
