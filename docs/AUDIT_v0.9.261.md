# v0.9.261 结构化评估遗留项：拆分 ImeTextController

## 1. 文本编辑与上下文子系统迁出（P2-3 续）

- 新增 `ImeTextController.kt`（324 行），把上屏、退格与本地记忆相关状态从 `ImeService` 整体移出：
  - `commitText`：非方案路径回调 `schemeExternalCommit`、上屏前录制选区回声预期（`selectionEchoTracker`）、提交后按需刷新动作键、按 `LocalPredictor.normToken` 维护上一上屏词并做本地下一词学习、追加 64 字符上下文并同步重排器/下一词预测；组字中不触发空闲助手刷新；
  - `deleteBackward`：`deleteSurroundingText` 失败回退 DEL 键，通知 Rust `noteBackspace` 学习撤销，按码点删除上下文（代理对整体删除），重算末尾最多 6 个汉字 token 并同步重排上下文；
  - `quickDeleteBeforeCursor`：退格上滑快删，组字态先 `reset` 清预编辑，再按 4096 字符批次最多 256 轮删除；完成后清空上下文/token/选区并通知引擎；
  - 成对标点 `appendPairedClosing`/`stepOverPairedClosing`、方案删除替换 `replaceBeforeForScheme`、光标前后文本读取；
  - 上下文与本地记忆状态：`contextHistory`、`lastCommittedToken`、`LocalPredictor`/`TypedHistoryStore` 懒加载、`rememberTyped`/`syncTypedHistoryToEngine`/`syncContextPredictionsToEngine`/`syncRescoringContextToEngine`。
- 通过 `Host` 接口回连服务（上下文/销毁/敏感态/学习开关/语言/引擎就绪/会话代次/动作门控、输入连接与选区/组字态读写、选区回声/动作刷新/空闲助手/清除辅助/重置方案/候选栏恢复/引擎快照失效、外部提交通知/发送 DEL/引擎队列/日志）。
- `ImeService` 通过 `textController` 懒加载持有实现，保留 `contextHistory`/`lastCommittedToken`/`localPredictor`/`typedHistoryStore`/`localPredictorInitialized`/`typedHistoryInitialized` 同名委托属性与 `commitText`/`deleteBackward`/`quickDeleteBeforeCursor` 等薄方法，既有调用点与测试无需改动；`ImeService` 2152→1960 行（较 v0.9.254 的 3262 行累计减少 1302 行）。

## 2. 纯 JVM 上下文逻辑与测试

- 新增 `TextContextOps.kt`：把 64 字符裁剪（不切开代理对）、末尾码点删除、末尾最多 6 个汉字 token 提取、末尾计数裁剪（修正边界判断为检查裁剪点低位代理，避免残留孤立高位代理）抽成不依赖 Android 的纯 JVM 函数。
- 新增 `TextContextOpsTest`（4 项）：64 字符裁剪与代理对边界、BMP/代理对退格、标点截断与 6 字上限、尾部裁剪不残留孤立高位代理。
- 新增 `ImeTextDelegationSourceTest`：锁定旧状态/方法不再留在 `ImeService`，控制器持有上屏/退格/快删/成对/方案替换/JNI 同步与裁剪调用。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（349 个 JVM 单测）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 302 / versionName 0.9.261）通过。
