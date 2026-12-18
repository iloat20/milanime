# MiniIME 流畅性落地与基线（v0.9.69 / versionCode 111）

APK 57,348,706 B，sha256 `18ecba08cbe1f57cc6871b081b8fb76126a20c21b9a52e6d8772e69882962764`。
验证：`assembleDebug/testDebugUnitTest/lintDebug/assembleRelease` BUILD SUCCESSFUL（4m13s）；JUnit 54/54；Rust 7/7；selftest 93/93；lint 0 error / 43 warning；verify-all 全 OK；隐私体检 9/9。

## 按优先级的真实状态

| 优先级 | 子项 | 状态 | 代码 / 证据 |
|---|---|---|---|
| 第一步 | 词典查询/解码移出主线程 | 已落地 | `ImeService.kt` 专用单线程 `engineWorker`（`MiniIME-engine`）；全部 `NativeBridge` 调用串行到该线程（满足 Rust `thread_local` 会话归属）；`pushLetter`/退格/中文滑行走 `pushSnapshotAsync`，主线程不等待词典查询与解码，`engineInputGeneration` 只应用最新一代快照 |
| 第一步 | `KeyboardKeyArea` 键间死区 | 已落地（v0.9.66） | `KeyHitArea.kt` 的 `locateKey` 最近键命中 + `shiftX/shiftY` 后续 MOVE/UP 偏移；`KeyHitAreaTest` 4 项 |
| 第一步 | `SelectionEchoTracker` 选区回声竞争 | 已落地（v0.9.68） | `SelectionEchoTracker.kt` 预期光标/组字范围匹配→回声；仅光标明确移出有效组字范围才取消组字，接入 `onUpdateSelection` 与 `commitText`；5 项单测 |
| 第二步 | 异步预解码 + 结果缓存复用 | 已落地（v0.9.65） | `correctionWorker` 后台跑 TFLite Seq2Seq 纠错，64 条 LRU `modelHintCache`，按键路径只查内存；另 `engineWorker` 快照式解码让候选打分与输入事件解耦 |
| 第二步 | 因果模型 KV 缓存复用 | 已落地（v0.9.69） | 新增 `rust/src/rerank.rs`：单层因果 Transformer（VOCAB 64 / D_MODEL 32 / HEADS 2 / LAYERS 1 / MAX_LEN 32），`prefix_kv` 保存每个上下文 token 的 K/V；`update_prefix` 取最长公共前缀复用 KV，仅解码新增 token，候选打分复制 prefix KV 后继续前向；KV 状态约 8 KiB。`Engine::rerank_metrics()` 暴露 prefix 复用/计算计数，`host_bench` 实测 1500 键 `prefix_kv_reused=4159`、`prefix_computed=1601` |
| 第二步 | 亚毫秒级重排层（0.14 ms 量级） | 已落地（v0.9.69） | 独立 log-Z 回归头（`w·h+b`，非全词表 softmax）；权重 `app/src/main/assets/dict/msime-rerank.bin`（6,224 B）经只读 `mmap`（`PROT_READ/MAP_PRIVATE`）加载，失败回退只读 `Vec`；int8 行点积在 aarch64 走 NEON `sdot`，其他平台标量；`Engine` 在快照路径应用，保留引擎首选只对尾部候选按置信阈值 `RERANK_MARGIN=0.85` 改序。开发机 x86_64 `host_bench nihao 300`（1500 键）：总解码 avg 0.194 ms、P50 0.219 ms、P95 0.252 ms、**P99 0.258 ms**；其中重排层 **P50 45 µs / P99 74 µs** |
| 第三步 | 非逐帧 WindowInsetsAnimationListener | 已落地（v0.9.61） | `ImeInsetsAnimation.kt`：Android 17 QPR2（SDK_FULL ≥ 3700002）用 `ViewTreeObserver.WindowInsetsAnimationListener`（仅 `onPrepare`/`onEnd`，无逐帧回调），并 `setImeShow/HideAnimationDurationOverrideMillis` 请求 220/180 ms；API 30–36 回退 `View.setWindowInsetsAnimationCallback`，`onProgress` 不触发布局 |
| 第三步 | 候选栏差分绘制 | 已落地（v0.9.69） | 新增 `CandidateBarDirtyView`（自绘 View，AndroidView 承载）与纯 Kotlin `CandidateDiffPlanner`：内容缓存为 ARGB Bitmap；候选/拼音变化只按槽位新旧矩形并集算脏矩形，逐块 `clipRect + CLEAR + 局部重画` 并 `View.invalidate(l,t,r,b)`；光标闪烁只 invalidate 光标小矩形，不进入内容 Bitmap；`CandidateDiffPlannerTest` 5 项单测验证“单候选变化只脏对应槽位、光标闪烁 0 脏区、拼音变化仅顶部小区域、尺寸变化全量” |
| 第三步 | 键盘只重绘变化键区域 | 已落地（v0.9.69） | `KeyboardCanvas` 从「整张按压层」改为「静态键面层 + 每键独立小层 + 独立预览层」：每个键有独立 `graphicsLayer` Canvas，以 `derivedStateOf { pressedIds.contains(id) }` 隔离按压态，按下/抬起只重绘该键自己的小矩形；预览层拆成独立重组作用域 `KeyboardPreviewOverlay` |
| 第三步 | 复杂皮肤独立渲染链路 | 已落地（v0.9.69） | 新增 `KeyboardSkinRenderer`：专用单线程 `MiniIME-skin` 将静态键面渲染到 ARGB_8888 Bitmap（代际计数丢弃过期请求、统计 `lastRenderThread/lastRenderUs/renderedFrames`），主线程只做 `drawBitmap` 合成；旧皮肤延迟 200 ms 回收；首帧皮肤未就绪时仅回退一次主线程绘制。液态玻璃模糊继续走独立子窗口 `GlassBlurWindow`（TYPE_APPLICATION_MEDIA）+ `backdropView` |
| 持续 | 每键延迟 / 帧异常 P50/P99 基线 | 端侧采集已落地，真机基线 BLOCKED | `PerformanceMetrics.kt` 内存环形缓冲记录每键延迟、引擎解码耗时、`Window.OnFrameMetricsAvailableListener` 帧总耗时与 jank 率（不写盘、不记录输入内容）；`host_bench` 输出 P99 与重排层分位数；`scripts/perf-baseline.sh` 自动探测 PATH / `ANDROID_HOME/platform-tools` / `ANDROID_SDK_ROOT` 的 adb，无设备时输出 BLOCKED。云主机 adb 无设备；本地 Windows 主机 `C:\tools\android-sdk\platform-tools\adb.exe` 已安装但 `adb devices` 为空，真机采集仍 BLOCKED |

## 复现命令

```bash
# 开发机解码/重排基线（含 KV 复用计数与重排 P50/P99）
rm -rf /tmp/miniime-bench && mkdir -p /tmp/miniime-bench/files && cp -r app/src/main/assets/dict /tmp/miniime-bench/files/dict
cd rust && cargo run --release --example host_bench -- /tmp/miniime-bench/files/dict nihao 300
# 真机 FrameTimeline/Perfetto（需要已授权 adb 设备）
./scripts/perf-baseline.sh
# 门禁
./scripts/verify-all.sh && ./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk && ./scripts/run-selftest.sh
```

## 未完成 / 风险（如实说明）

- **真机基线 BLOCKED**：当前云主机与本地 Windows 主机均无已授权安卓设备，真机每键 P50/P99、FrameTimeline/Perfetto 帧异常、键盘弹出/收起观感、独立皮肤线程与每键小层在 ColorOS 上的实际帧时间均未实测。`PerformanceMetrics` 已具备端侧采集能力，但尚无导出到外部/UI 的通道，真机可用 adb logcat/Perfetto 抓取或后续加调试页。
- **重排权重未训练**：`msime-rerank.bin` 是固定种子的确定性生成权重（6,224 B），用于验证 mmap、NEON、KV 复用与亚毫秒延迟链路；`train_rerank_head.rs` 的弱监督尝试（692 对、385/692）未达标未采用。当前靠 `RERANK_MARGIN=0.85` 与“保留首选、仅尾部改序”抑制噪声，语义重排质量尚未评估，不能宣称提升输入准确率。
- **0.14 ms 量级口径**：重排层实测为 P50 45 µs / P99 74 µs（x86_64 开发机），低于 0.14 ms；但这是主机基准，未在 arm64 真机测量，不能当作真机数据。
- **调度取舍**：`engineWorker` 串行化后，选词/标点路径的 `selectSnapshot` 仍由主线程等待引擎线程结果（保证上屏顺序正确），快速连打后立刻点选可能等待队列中按键解码完成，需真机验证。
- **皮肤首帧与内存**：新皮肤 Bitmap 就绪前会回退一次主线程绘制；每次页面/皮肤切换产生一张新 Bitmap，旧图延迟 200 ms 回收，频繁切换时需真机确认无瞬时内存抖动。
