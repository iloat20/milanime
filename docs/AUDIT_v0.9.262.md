# v0.9.262 结构化评估遗留项：拆分 ImeSchemeController 与 ImeActionController

## 1. 按键方案子系统迁出（P2-3 续）

- 新增 `ImeSchemeController.kt`，把按键入口与 Rust 方案状态机宿主从 `ImeService` 整体移出：
  - `onKey`：隐藏策略交互通知、按键前清理（内联建议/空闲助手/剪贴板面板）、中英切换与动作键路由、引擎未就绪时 64 键暂存队列处理；
  - `schemeFlags`：中文/智能标点/成对/弯引号/空格转换/双击空格/组字态/联想态位组装；
  - `schemeKey` JNI 调用与 `PerformanceMetrics.recordSchemeJni` 耗时计量，异常时 `schemeFallback`（字母/空格/退格/直上屏仍可用）；
  - `executeSchemeCommands`：顺序执行 `push_letter/push_backspace/select_first/commit/commit_aux/replace_before/delete_backward/dismiss_prediction/step_over`；
  - `schemeReset/schemeCursorMoved/schemeExternalCommit` 三个主线程同步 JNI 入口（均带会话/耗时计量）。
- 服务保留 `onKey/resetSchemeState/schemeCursorMovedState/replaceBeforeForScheme` 薄委托，以及冷启动未就绪队列 `handleNotReadyKey`、`pushLetter`、`commitAuxiliaryText`。

## 2. 交互子系统迁出（P2-3 续）

- 新增 `ImeActionController.kt`，把语言切换、动作键与候选选择从 `ImeService` 移出：
  - `toggleLanguage`：中英切换、快照失效、重置方案、清空组字与上一上屏词、异步 `NativeBridge.reset/setPredictionAllowed`、主线程恢复空闲助手/候选栏/大写态；
  - `performActionKey`：`ActionKeyCommitPolicy.plan/execute`，预编辑原文先行上屏、`actionCommitPending` 门控与 `pendingActionToken` 代次防过期动作、显式结束组字、换行/`performEditorAction`；
  - `onSelect/selectCandidate`：空闲助手候选优先、英文/未就绪拦截、展示下标映射、本地联想直上屏并重置引擎上下文、异步 `selectSnapshot` 在途 `selectInFlight` 防连点与会话 `inputSessionToken` 校验；
  - 状态 `actionId/actionNeedsText/actionCommitPending/pendingActionToken/selectInFlight` 归控制器所有，服务保留同名属性委托，`applyEditorAction/updateActionEnabled/onStartInput` 等调用点不变。
- `ImeService` 通过 `actionController` 懒加载持有实现；`ImeService` 1960→1779 行（较 v0.9.254 的 3262 行累计减少 1482 行）。

## 3. 测试

- 新增 `ImeSchemeDelegationSourceTest`：锁定方案入口/命令脚本/同步 JNI 不再留在服务、控制器计量与安全兜底完整、服务保留冷启动队列与辅助文本提交。
- 新增 `ImeActionDelegationSourceTest`：锁定动作/选择状态与实现迁出、动作门控与异步选词防重/会话校验仍在控制器。
- 同步更新 `LocalToolsIntegrationTest`、`EngineOrderingTest`、`LongPressCancelAndSJMappingTest`、`ImeIdleAssistDelegationSourceTest` 的源码断言位置。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（354 个 JVM 单测）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 303 / versionName 0.9.262）通过。
