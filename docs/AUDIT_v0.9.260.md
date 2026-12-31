# v0.9.260 结构化评估遗留项：拆分 ImeEngineController

## 1. 引擎生命周期与执行器子系统迁出（P2-3 续）

- 新增 `ImeEngineController.kt`（ 行），把引擎启动、初始化与执行器相关状态和逻辑从 `ImeService` 整体移出：
  - 专用单线程引擎执行器（`EngineExecutor.newEngineExecutor()`，有界队列 512、满时立即拒绝、严格 FIFO、拒绝不在调用线程执行）及 `enginePost/enginePostResult`；
  - 启动单飞：首帧 `postOnAnimation` 后建会话 + 500ms 兜底，词典解压/校验、`msime-rerank.bin` 补齐、`NativeBridge.prepare`、词库代次只读副本硬链接去重全部在后台线程；
  - `doInit`：专用引擎线程预设学习/神经重排/模糊音/自动纠错开关并 `NativeBridge.init`，回主线程切 `engineReady`、回调服务刷新模式/候选栏/大写态、按 FIFO 回放冷启动按键；失败清空暂存队列；
  - 冷启动 64 键暂存（`queuePendingKey` 返回 QUEUED/OVERFLOW/IGNORED，满队列仅提示一次）与切换输入框/隐藏/销毁清空；
  - 学习库容量维护 `maybePruneLearning`（首次隐藏检查一次、条件不满足不置位、失败可重试）。
- 通过 `Host` 接口回连服务（上下文、销毁/敏感态、`initWorker`、初始化偏好与成功回调、预热/诊断/阶段标记/按键回放、主线程调度与日志）。
- `ImeService` 通过 `engineController` 懒加载持有实现，并保留 `engineReady/engineStarting/engineWorker` 只读委托与 `scheduleEngineStart/enginePost/enginePostResult` 薄方法，调用点保持稳定；`ImeService` 2338→ 行（较 v0.9.254 的 3262 行累计减少 3262 行）。

## 2. 测试

- 新增 `ImeEngineDelegationSourceTest`：锁定旧字段/方法不再留在 `ImeService`，控制器持有单飞启动、64 键上限与一次性溢出提示、代次硬链接、`NativeBridge.init`、按键回放与学习库维护，服务保留队列/清理/维护委托。
- `AutocorrectToggleV09161Test` 的 `NativeBridge.setAutocorrectEnabled` 断言迁移到 `ImeEngineController.kt`（初始化预设参数）。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（342 个 JVM 单测）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 301 / versionName 0.9.260）通过。
