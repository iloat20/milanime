# Milanime v0.9.100（versionCode 141）工具栏图标轻量化变更报告

日期：2026-12-20（Asia/Shanghai）
基线：v0.9.99 / versionCode 140
本版目标：响应用户反馈与截图——**“工具栏的图标参考这样的，虚一点，不要那么实”**，把键盘上方候选栏空闲态工具栏图标（左工具箱/设置入口、剪贴板、收起/展开箭头）做成更轻、更虚、更通透的线稿；保持玻璃圆钮背景/毛玻璃、可点击热区、图标可辨性与所有布局几何不变，不改键盘主体、拼音功能或性能路径。

## 1. 改动内容

### 1.1 新增统一色调 `ToolbarIconTone.kt`
- 浅色液态玻璃工具栏线稿：`#181818` 100% 实黑 → `#2C2C32` **58% alpha（0x94）** 柔和炭灰；
- 深色主题工具栏线稿：`#DEDEDE` 100% 实白 → `#E8E8EC` **60% alpha（0x99）** 柔白；
- 候选行展开/收起小箭头：浅色 `0xCC17171A`（80%）→ `0x992A2A2E`（60%）；深色 `0xFFE7E7E7`（100%）→ `0xA6E7E7EA`（65%）；
- 线稿线宽收细：玻璃工具栏 **2.4dp → 1.8dp**；深色工具栏 **1.55dp → 1.45dp**；候选小箭头 **1.15dp → 1.05dp**；
- 按压态仍保留反馈，但不再回到 100% 实黑/实白：浅色 `0xBF242428`（75%）、深色 `0xCCFFFFFF`（80%）。
- `ToolbarIconTone.contrastOver()` 按 source-over 合成并计算 WCAG 对比，用于单测守住“虚但可辨”：浅色工具图标合成后约 **3.6:1**（旧约 16.2:1），深色约 **5.2:1**（旧约 10.7:1），均 ≥3:1 非文本图标可辨下限且明显更轻。

### 1.2 `CandidateBar.kt` 工具栏/箭头绘制
- `setGlassMode` 与 paint 默认色改用 `ToolbarIconTone`，去掉浅色 `0xFF181818` / 深色 `0xFFDEDEDE` 实色残留；
- `drawToolIcon` 使用共享色调与更细线宽；仅按压态略加深，圆钮与阴影不变；
- 左侧设置入口图标按参考截图从齿轮 `drawGear` 改为圆角**工具箱/手提箱线稿** `drawToolbox`（圆角箱体 + 顶部提手 + 中缝横线与小锁扣，包围盒约 14×14dp），与用户截图中的工具箱图标一致；点击回调、语义路由与热区不变；
- `drawHideChevron` 移除原先硬编码的 `2.4dp` 覆盖，沿用工具栏轻线宽；几何仍为 12.6×6.9dp；
- `drawChevron`（候选展开/收起）改用共享浅色/深色箭头色与 1.05dp 线宽；按压态使用共享按压色；
- 剪贴板 `drawClipboard` 尺寸与线稿几何不变，仅随共享色调/线宽变轻。

### 1.3 明确保持不变
- 玻璃圆钮：`toolRadius = 15.7f`、`toolSize = 31.4f`、浅色底 `0xD9FFFFFF` / 按压 `0xFFFFFFFF`、深色底 `0xFF2A2A2A` / 按压 `0xFF3E3E3E`、浅色阴影 `0x12000000` + `BlurMaskFilter(2.4dp)`；
- 工具栏中心距、`TOOLBAR_EDGE_LEFT_DP=31.4`、`TOOLBAR_EDGE_RIGHT_DP=32`、`TOOLBAR_GAP_CLIPBOARD_TO_HIDE_DP=42.6`、`TOOLBAR_HIT_TOLERANCE_DP=12` 与 `CandidateSpacing` 命中逻辑全部未改；
- 图标包围盒/候选箭头锚点（`width-24dp`）与文本布局未改；
- **Rust/JNI/拼音引擎/神经重排/键盘主体零改动**；`libmilanime.so` 与 v0.9.99 stripped 产物逐字节一致（SHA-256 `08140a7d5e6e9ed9adb4f408eaa0fcd300962dda6b84d5a55f9c52953e19da40`）。

## 2. 测试与评测

| 项目 | 结果 |
|---|---|
| 新增 Kotlin 单测 `ToolbarIconToneTest` | 2 tests / 0 failed：锁定双主题 alpha、线宽、合成对比（≥3:1）、工具箱图标替换、旧实色不再残留、玻璃背景/半径/热区常量不变 |
| Kotlin 全量单测 | **303 tests / 0 failures / 0 errors / 0 skipped**（51 个测试类；v0.9.99 为 301 + 新增 2） |
| Rust 全量单测 | **9 个测试二进制 / 19 passed / 0 failed / 0 ignored**（代码未改，回归确认） |
| 全量构建 | `:app:testDebugUnitTest :app:assembleRelease :app:assembleDebug` **BUILD SUCCESSFUL**（`work100base/gradle100-full.log`） |
| 中文原始引擎 `eval_baseline` | `eval/eval_report_zh.txt`：**39/45/45**（62 例，与 v0.9.99 一致） |
| 中文产品路径 `eval_engine` | `eval/eval_report_engine_on.txt` / `_off.txt`：均 **39/48/48**；rerank ON `loaded=true/enabled=true/calls=725/scored=5800/reranked=50`（与 v0.9.99 一致） |
| 中文产品路径 Kotlin 层（快照重生成后复跑 `ZhProductEvalTest`） | 原标签 raw 39/48/48 → product **42/49/49**；人工复核 40/49/50 → **43/50/51**；留出集 20/24/26 → **23/27/29**；与 v0.9.99 完全一致；快照 63/63/41 行 |
| 隐私检查 | `scripts/check-privacy.sh Milanime-v0.9.100.apk`：**9 项全部 OK**（零权限、仅 arm64-v8a、无网络/音效/震动/URL 残留、依赖白名单通过） |
| 构建/测试日志 | `work100base/gradle100-full.log`、`gradle100-alltests.log`、`gradle100-tooltone.log`、`gradle100-zheval.log`、`rust-test100.log`、`privacy100.log` |

## 3. 交付物

| 文件 | 大小（字节） | SHA-256 |
|---|---:|---|
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.100.apk`（release） | 77,698,510 | `8d9478bdf91fc8c18d2aef5eedccfff014b0bbb4af9bee995039f855cc98c61f` |
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.100-debug.apk`（debug） | 81,203,944 | `041e94b384b77a6454fc631779b3d78a680c335c9c7a215d9885f51a7a1358e2` |
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.100-toolbar-preview.png`（宿主端 UI 预览） | 196,568 | `f6baf3166fb8f1303a5a177f0ee4f050c3b80e1e0173c2ab434a4f062020f419` |
| `/home/user/Doubao/chats/38460722808620290/milanime/eval/eval_report_v0.9.100.md`（本报告） | — | — |

APK 校验：release/debug 均为 `versionCode 141` / `versionName 0.9.100`；`aapt2` 仅 `arm64-v8a`；`zipalign -c -v 4` 通过；`apksigner verify` 通过，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。

## 4. 截图验证说明
- **宿主端 UI 预览已生成**：`Milanime-v0.9.100-toolbar-preview.png`，按 `CandidateBar.kt` 的实际几何、颜色 alpha 与线宽，以 Python/PIL 渲染浅色/深色 v0.9.99 vs v0.9.100 对照（旧齿轮/实黑实白 vs 新工具箱/柔和半透明）。该图是**宿主端按代码参数生成的示意图，不是真机截图**。
- **真机截图 BLOCKED**：当前执行环境为 Linux VM，未连接 Android 真机/模拟器，无 ADB 或设备可执行安装与截图；未伪造真机截图或真机帧率/触控数据。真机效果需安装 `Milanime-v0.9.100.apk` 后确认。

## 5. 已知边界
- 颜色与线宽变化只影响候选栏空闲态工具栏与展开/收起箭头的绘制；未触碰键盘主体、候选文本、拼音引擎、JNI 快照、神经重排或任何布局/命中几何。
- 浅色对比从约 16:1 降至约 3.6:1，属于有意“变虚”；若真机仍需更淡/更明显，可在 `ToolbarIconTone` 单处继续微调 alpha/线宽，无需改业务逻辑。
