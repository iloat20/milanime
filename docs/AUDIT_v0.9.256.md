# v0.9.256 结构化评估遗留项：继续拆分 ImeService 与热路径清理

## 1. 空闲态本地助手迁出（P2-3 续）

- 新增 `ImeIdleAssistController.kt`：把邮箱后缀 / 算式结果候选的状态（mode / emailMatch / arithmetic）、延迟刷新 Runnable、`refresh()` 判定与 `select()` 点击处理从 `ImeService` 整体移出；通过 `Host` 接口回连服务（输入视图、销毁/动作等待/组字/剪贴板打开/敏感框/中文模式状态、读取光标前文本、展示/恢复候选栏、删除与提交、日志、异常保护刷新）。
- 行为保持不变：只读光标前 ≤64 字符；仅 `Prefs.emailSuffixEnabled` / `Prefs.arithmeticResultEnabled` 开启时命中；密码框/组字中/动作等待/剪贴板打开时不触发；命中只临时切换候选栏，未命中且非辅助态不触碰候选栏；点击在辅助态内消费、不会落入中文引擎候选。
- `ImeService` 只保留 `clearAuxState/scheduleIdleAssistRefresh/showAuxCandidates/deleteBeforeCursor/restoreIdleCandidateBar` 视图衔接薄委托；`onSelect` 改为 `if (idleAssistController.select(index)) return`。

## 2. 移除无消费者的触点偏移热路径状态

- 删除 `recentTouchDx` / `recentTouchDy` 两个 `ArrayDeque<Float>`：它们只被写入/清空，从未被任何纠错或解码逻辑读取，却在每次字母键回调里做入队、裁剪和分配。
- 移除 `ImeService.wireInputView` 对 `onKeyTouchListener` 的注册与 `onLetterTouch` 方法；`clearRecentTouches` / `popRecentTouch` 合并为语义准确的 `clearCorrectionState()`（只清纠错探测缓存并在需要时同步清空 native 纠错词）。
- 修正类注释里“引擎队列固定容量 256 / 满时背压”的过期描述，与 v0.9.254 的 512 立即拒绝策略一致。

## 3. 测试

- 新增 `ImeIdleAssistDelegationSourceTest`：锁定辅助态字段与延迟 Runnable 不再留在 `ImeService`、控制器持有邮箱/算式策略与隐私门控、死触点偏移与逐键回调解已移除。
- 既有 `LifecycleCleanupSourceTest` / `ImeClipboardDelegationSourceTest` / `MultiAbiPackagingContractTest` 保持通过。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（330 个 JVM 单测，新增 `ImeIdleAssistDelegationSourceTest`，更新 `LocalToolsIntegrationTest`、`ImeClipboardDelegationSourceTest`）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 297 / versionName 0.9.256）通过。
- APK：52,781,370 B。
