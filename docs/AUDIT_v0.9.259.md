# v0.9.259 结构化评估遗留项：拆分 ImePresentationController

## 1. 候选展示子系统迁出（P2-3 续）

- 新增 `ImePresentationController.kt`（ 行），把候选展示与异步回填相关状态和逻辑从 `ImeService` 整体移出：
  - 按键热路径异步解码 `pushSnapshotAsync`（严格 FIFO 入引擎队列、仅主线程回写按 `engineInputGeneration` 丢弃陈旧展示，不丢已接收按键）与代次作废 `invalidateSnapshots`；
  - native 打包快照解码 `applySnapshot`（组字/预编辑/联想/错音提示四槽协议、`SnapshotDigest` 去重、`SnapshotWords` 只读切片、本地联想合并、空态提前返回与空闲助手联动）；
  - 长句句模型空闲轮询（20ms 间隔、Rust 防抖/缓存/超时、展示代次与组字态校验）、联想异步就绪 32/96/240ms 三次回填、`clearPresentation`；
  - 展示状态：`composingNow`、`currentPreedit`、`displayMap`、`localWordsByDisplay`、`presentationSeq`、`lastAppliedSnapshotDigest`。
- 通过 `Host` 接口回连服务（销毁态/中文模式/引擎就绪/动作等待/敏感框/输入视图/会话代次/上一上屏词、预测与已上屏记忆查询、纠错词同步、空闲助手联动、引擎/主线程调度、性能计数、日志）。
- `ImeService` 保留同名属性与薄方法委托（`refreshCandidateBar/clearPresentation/showLocalPredictions/cancelPredictionRefill/applySnapshot/engineIndex/localWordAt/invalidateEngineSnapshots/pushSnapshotAsync`），调用点零改动；`ImeService` 2579→ 行（较 v0.9.254 的 3262 行累计减少 3262 行）。

## 2. 测试

- 新增 `ImePresentationDelegationSourceTest`：锁定旧展示/轮询/回填状态不再留在 `ImeService`，控制器保留主线程代次校验、会话代次校验、动作等待门控、四槽快照协议与三次回填，服务状态委托到控制器。
- 同步更新 `CandidateCap40ProtocolTest`、`EngineOrderingTest`、`LongPressCancelAndSJMappingTest`、`PredictionRefillSourceTest` 的源码断言到 `ImePresentationController.kt`（断言语义不变，仅迁移检查对象）。
- 修复拆分过程中误删的 `typedHistoryAllowed/rememberTyped`（已回补到服务，供选择上屏记录使用）。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（339 个 JVM 单测）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 300 / versionName 0.9.259）通过。
