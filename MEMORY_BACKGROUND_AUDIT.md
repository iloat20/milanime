# 内存、生命周期与按键热路径审计（v0.9.72）

> **历史归档说明（v0.9.218 标注）**：本文记录的是当时版本（v0.9.72）的实测与设计状态，其中提到的 ONNX Runtime、英文校对/英文滑行、`pushSequenceSnapshot`、个人短语表等均已在后续版本移除或替换；当前性能门禁请以 `scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh` 与最新 `README.md` 为准。

对照文章《内存与生命周期 / 功耗与后台 / 按键路径 / 候选栏与网格 / 架构韧性》逐项给出代码证据与改动。

| 文章项 | 米兰键盘（milanime）现状与证据 | 处理 |
|---|---|---|
| `onTrimMemory` 区分 `UI_HIDDEN` 与真实内存压力 | `TrimMemoryPolicy.kt`：`isHidden` 只认 `TRIM_MEMORY_UI_HIDDEN`；`shouldReleaseLlm` 只对 RUNNING_MODERATE/LOW/CRITICAL、BACKGROUND、COMPLETE 返回 true。`ImeService.onTrimMemory` 先判隐藏，仅清展示与取消重排；真实压力才 `llmEnhancer.configure(false, null)`，窗口再次可见按需重载。`TrimMemoryPolicyTest` 3 项。 | 已实现并测试 |
| 键盘隐藏时保留暖缓存、停止后台工作 | `ImeService.onWindowHidden` 调 `clearLlmPresentation()`（取消 380 ms debounce、清空待执行队列、序号失效）；不卸载已加载模型；`onWindowShown` 恢复 `syncLlmPack()`。项目没有 `Timer`/`scheduleAtFixedRate` 周期性轮询，全部 `postDelayed` 均为一次性按键/延迟任务；光标闪烁仅在 `preedit` 非空且 `windowVisible` 时调度。 | 已实现（静态核对） |
| 重排队列限流 / 背压 | 新增 `LlmPendingQueue.kt`：同一时间至多 1 个执行中 + 1 个待执行；执行期间新请求覆盖唯一待执行槽位，只保留最新序号，旧序号丢弃。`LlmEnhancer` 用单线程 `drain()` 循环消费，模型慢时输入线程不排队。`LlmPendingQueueTest` 4 项覆盖合并、执行期间覆盖、旧序号丢弃、clear 后重调度。 | 本轮新增 |
| 九键热候选「先筛后复制」 | 米兰键盘只有 26 键全拼/双拼 + 滑行输入，无九键布局与九键候选刷新路径（`app/src/main/java` 与 `rust/src` 检索无九键/keypad 实现），不存在深复制全部 `WordItem` 的浪费。`msime-engine` 自带九键模块未被本应用启用。 | 不适用（仅 26 键） |
| 全拼前缀不解注定被丢弃的整句 | 米兰键盘不在按键路径单独触发整句解码：`rust/src/engine.rs` 只把 `sentence_association.neural_keyboard` 交给引擎，由引擎在生成整句候选时内部重排；小 LLM 也不是整句解码，只在停顿 380 ms 后对已有前 5 个**词候选**批量打分，且连打/前缀被下一键覆盖时 `llmSeq` 递增直接丢弃，不启动第二次前向。 | 机制已具备，本轮补齐说明与队列 |
| 候选栏跨帧复用 | `CandidateBarDirtyView` 已有内容 ARGB Bitmap + `CandidateDiffPlanner` 脏矩形差分（光标闪烁不重绘候选）；本轮新增 `CandidateLayoutCache.kt`：以候选列表/空闲态/inline/宽度/密度/字号/可见槽数为 key 缓存 `collapsedSlots` 几何与 chevron 判定，preedit 文本变化与光标闪烁不触发 `measureText` 重算。`CandidateLayoutCacheTest` 3 项。 | 本轮新增布局缓存 |
| 候选网格分批建格 | `rust/src/engine.rs` 的 `MAX_CANDIDATES = 30` 限制单次快照最多 30 个候选；展开网格 `ExpandedGridContent` 是单个 ComposeCanvas 直接绘制 `gridSlots`，不创建每格 View，30 个槽位低于文章首批 48 格阈值，不存在「一次建几百个视图」问题。 | 已受限，不适用分批视图 |
| 大词典/索引落盘 + mmap，不反序列化进堆 | `DictInstaller` 首次把 assets 词典复制到 `filesDir/dict` 持久化，后续启动直接复用；`msime-engine` 词库为 SQLite 并设置 `PRAGMA mmap_size`，`msime-bigram/trigram` 与 `.gram` 索引经 `memmap2::Mmap` 只读映射；米兰键盘 36,944 B 重排权重经只读 mmap；小 LLM GGUF 权重由 llama.cpp mmap 只读映射，不反序列化进 Java 堆。整句模型 `sentence-model.safetensors`（4.5 MB）仍由第三方引擎一次读入，属剩余优化项。 | 主路径已 mmap；整句模型为已知剩余项 |
| 候选栏阴影九宫格复用 | 候选栏使用位图 + 脏矩形自绘，不包含每帧高斯模糊；展开层的背景模糊由 `NativeBackdrop` 原生层在展开时应用一次，不随每键重算，因此不存在 D2D 每帧两遍模糊型开销。 | 不适用当前渲染路径 |
| 独立推理进程 + 基线回退 | 小 LLM 运行在独立线程 `milanime-llm`（非独立进程），加载失败/无包/关闭/内存压力均回落现有词库 + n-gram + 整句引擎候选；不采用独立进程是 Android 零权限 + 单 APK 约束下的折中，`LlmEnhancer.state` 暴露 `no_pack/native_unavailable/load_failed`，不阻塞输入。 | 线程级隔离 + 基线回退；独立进程未做 |
| 按键路径裁剪（候选过滤/早退） | `ImeService.presentComposingCandidates` 统一快照；`filterCandidates` 先构造隐藏词集合再按需过滤（无命中直接返回原列表，不复制）；`LlmRerankPolicy` 仅前 `min(count, scores.size, 5)` 有效候选参与排序，尾部原序追加。 | 既有实现 + 本轮审计确认 |

## 验证

- JVM 单测：新增 `CandidateLayoutCacheTest`(3)、`LlmPendingQueueTest`(4)，合计 68/68。
- 真机内存占用、后台耗电、帧时间仍因无 adb 设备 BLOCKED；静态证据不等同于真机测量。