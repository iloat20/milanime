# MiniIME 流畅性落地与基线（v0.9.68 / versionCode 110）

commit `9f9ef4f`，APK 57,278,772 B，sha256 `48385270089316fe115740a3995f2dabc9dc3ed6c6d4ece45e639711e0205b2f`。
验证：JUnit 49/49、Rust 4/4、selftest 93/93、lint 0 error / 35 warning、verify-all 全 OK、隐私体检 9/9。

## 按优先级的真实状态

| 优先级 | 子项 | 状态 | 代码 / 证据 |
|---|---|---|---|
| 第一步 | 词典查询/解码移出主线程 | 已落地 | `ImeService.kt` 新增专用单线程 `engineWorker`；全部 `NativeBridge` 调用串行到该线程（满足 Rust `thread_local` 会话归属）；`pushLetter`/退格/中文滑行走 `pushSnapshotAsync`，主线程不等待词典查询与解码，`engineInputGeneration` 只应用最新一代快照 |
| 第一步 | `KeyboardKeyArea` 键间死区 | 已落地（v0.9.66） | `KeyHitArea.kt` 的 `locateKey` 最近键命中 + `shiftX/shiftY` 后续 MOVE/UP 偏移；`KeyHitAreaTest` 4 项 |
| 第一步 | `SelectionEchoTracker` 选区回声竞争 | 已落地 | 新增 `SelectionEchoTracker.kt`（预期光标/组字范围匹配→回声；仅光标明确移出有效组字范围才取消组字），接入 `onUpdateSelection` 与 `commitText`；5 项单测 |
| 第二步 | 异步预解码 + 结果缓存复用 | 已落地（v0.9.65） | `correctionWorker` 后台跑 TFLite Seq2Seq 纠错，64 条 LRU `modelHintCache`，按键路径只查内存，未命中后台计算后回主线程刷新 |
| 第二步 | 因果模型 KV 缓存复用 | 未落地 | 当前 `pinyin_seq2seq.tflite` 是 271 KB 非因果 3 槽位 Encoder-Decoder（每键全量前向），没有自回归 KV 状态；需要重训因果解码器后再接 KV cache，本次未伪造 |
| 第二步 | 亚毫秒级重排层（0.14 ms 量级） | 部分证据 / 专用层未落地 | 现有 4 MB int8 `chinese-ime-lm` 神经整句重排已包含在 `push_key_snapshot` 中：开发机 x86_64 `host_bench nihao 300`（1500 键）avg 0.150 ms、P50 0.168 ms、P95 0.194 ms、**P99 0.241 ms**、max 1.299 ms；论文式 log-Z 回归头、mmap int8 权重、ARM NEON、338 KiB 神经堆的独立重排层尚未实现（无权重/论文实现可复用） |
| 第三步 | 非逐帧 WindowInsetsAnimationListener | 已落地（v0.9.61） | `ImeInsetsAnimation.kt`：Android 17 QPR2（SDK_FULL ≥ 3700002）用 `ViewTreeObserver.WindowInsetsAnimationListener`（仅 `onPrepare`/`onEnd`，无逐帧回调），并 `setImeShow/HideAnimationDurationOverrideMillis` 请求 220/180 ms；API 30–36 回退 `View.setWindowInsetsAnimationCallback`，`onProgress` 不触发布局 |
| 第三步 | 候选栏差分绘制 | 部分落地 | 候选栏拆为「内容层 Canvas + 光标层 Canvas」，光标闪烁只重绘光标层；`CandidateLayoutCache` 缓存槽位布局；键盘拆为「静态键面层 + 按压/预览层」，按下/抬起只重绘按压层。真正按脏矩形裁剪的局部重绘仍未实现 |
| 第三步 | 复杂皮肤独立渲染链路 | 已有基础 | 液态玻璃模糊走独立子窗口 `GlassBlurWindow`（`TYPE_APPLICATION_MEDIA`）+ 原生 `backdropView`；键盘/候选栏各自独立 Canvas 层。尚无独立皮肤进程/渲染管线抽象 |
| 持续 | 每键延迟 / 帧异常 P50/P99 基线 | 端侧采集已落地，真机基线 BLOCKED | `PerformanceMetrics.kt` 内存环形缓冲记录每键延迟、引擎解码耗时、`Window.OnFrameMetricsAvailableListener` 帧总耗时与 jank 率；`host_bench` 增加 P99；`scripts/perf-baseline.sh` 提供 adb FrameTimeline/Perfetto 采集步骤，本机无 adb 时输出 BLOCKED |

## 复现命令

```bash
# 开发机解码基线（含神经整句重排）
cd rust && cargo run --release --example host_bench -- <dict_dir> nihao 300
# 真机 FrameTimeline/Perfetto（需要已授权 adb 设备）
./scripts/perf-baseline.sh
# 门禁
./scripts/verify-all.sh && ./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk
```

## 未完成 / 风险

- 无 adb 真机：键盘弹出/收起观感、触摸到上屏的真机每键 P50/P99、FrameTimeline 帧异常基线均未实测；`scripts/perf-baseline.sh` 在当前环境明确返回 BLOCKED。
- `engineWorker` 串行化后，选词/标点路径的 `selectSnapshot` 仍由主线程等待引擎线程结果（保证上屏顺序正确）；快速连打后立刻点选可能等待队列中按键解码完成，需真机验证。
- KV 缓存复用与专用 0.14 ms log-Z/NEON 重排层未实现，保留为后续路线。
