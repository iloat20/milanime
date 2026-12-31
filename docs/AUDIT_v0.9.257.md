# v0.9.257 结构化评估遗留项：拆分 ImeCorrectionController

## 1. 纠错子系统迁出（P2-3 续）

- 新增 `ImeCorrectionController.kt`（183 行）：把 `ImeService` 中拼音纠错相关的状态与逻辑整体移出：
  - 纠错词缓存 `correctionPreedit/correctionWords`、`wordsFor(preedit)` 的隐私门控（敏感框/空串直接返回）与变更时清空 native 侧纠错词；
  - `PinyinSeq2SeqCorrector` 模型提示的后台预计算、64 条 LRU 缓存 `ModelHintCache`（null 值同样缓存，模型不可用/无纠错时不反复调度）与在途任务集合（上限沿用 `EngineExecutor.MODEL_QUEUE_CAPACITY`，满载直接跳过，按键路径绝不阻塞）；
  - 引擎线程异步纠错探测 `NativeBridge.probeAutoCorrection`，回主线程校验 destroyed / `engineInputGeneration` / `currentPreedit` 后回填候选、同步 native 并刷新候选栏；上下文联想命中时把纠错候选置前。
- 通过 `Host` 接口回连服务（应用上下文、销毁态、敏感框、引擎可用与自动纠错开关、当前 preedit/代次/上一上屏词、预测门控、engine/main/correction 三类调度、native 纠错词同步、候选栏刷新、本地预测与日志）。
- `ImeService` 只保留 `clearCorrectionState() = correctionController.clear()` 与各处 `resetLocal()/clearCache()` 薄调用；同时移除已无引用的 `MAX_MODEL_HINT_IN_FLIGHT` 常量。`ImeService` 3022→2916 行（累计较 v0.9.254 的 3262 行减少 346 行）。

## 2. 测试

- 新增 `ImeCorrectionDelegationSourceTest`：锁定旧字段/方法不再留在 `ImeService`，控制器保留隐私门控、自动纠错门控、在途上限、代次/preedit 校验；新增 `ModelHintCache` 纯 JVM 单测（LRU 淘汰、null 值缓存、clear）。
- `AutocorrectToggleV09161Test` 对 `!cachedAutocorrect` 的源码断言改为检查 `ImeCorrectionController` 的 Host 门控（该字符串原先只是恰好出现在旧 `scheduleCorrectionProbe` 中）。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（333 个 JVM 单测）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh`、aapt2 badging（`com.milanime` versionCode 298 / versionName 0.9.257）通过。
