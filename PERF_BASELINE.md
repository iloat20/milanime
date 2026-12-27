# 米兰键盘（milanime）流畅性落地与基线（v0.9.70 / versionCode 112）

> **历史归档说明（v0.9.218 标注）**：本文记录的是当时版本（v0.9.70）的实测与设计状态，其中提到的 ONNX Runtime、英文校对/英文滑行、`pushSequenceSnapshot`、个人短语表等均已在后续版本移除或替换；当前性能门禁请以 `scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh` 与最新 `README.md` 为准。

APK 与构建验证结果见文末；Rust 7/7、`scripts/perf-regression.sh` 全部 PASS。

## 按优先级的真实状态

| 优先级 | 子项 | 状态 | 代码 / 证据 |
|---|---|---|---|
| 第一步 | 词典查询/解码移出主线程 | 已落地 | `ImeService.kt` 专用单线程 `engineWorker`（`milanime-engine`）串行全部 `NativeBridge` 调用；快照异步回传，主线程只应用最新一代结果 |
| 第一步 | `KeyboardKeyArea` 键间死区 | 已落地（v0.9.66） | `KeyHitArea.kt` 最近键命中 + MOVE/UP 同偏移；`KeyHitAreaTest` 4 项 |
| 第一步 | `SelectionEchoTracker` 选区回声竞争 | 已落地（v0.9.68） | `SelectionEchoTracker.kt` 预期光标/组字范围匹配→回声，5 项单测 |
| 第二步 | 异步预解码 + 结果缓存复用 | 已落地（v0.9.65/0.9.69） | `correctionWorker` + 64 条 LRU `modelHintCache`；`engineWorker` 快照式解码；Rust 重排层前缀 KV 缓存（最长公共前缀复用，只解码新增 token） |
| 第二步 | 亚毫秒级重排层（0.14 ms 量级） | 已落地并换为非随机统计权重（v0.9.70） | `rust/src/rerank.rs`：单层因果 Transformer（VOCAB=1024 / D_MODEL=32 / HEADS=2 / LAYERS=1 / MAX_LEN=32），36,944 B `msime-rerank.bin` 只读 mmap、aarch64 NEON `sdot` 行点积、log-Z 标量回归头、`RERANK_MARGIN=0.85` 保留首选仅改尾部。权重由 `tools/build_rerank_weights.py` 基于本地词典 23 表字频统计离线构建：960 个高频汉字独立 token（`rust/src/common_chars_table.rs` 二分查表）+ 32 个 hash 桶，嵌入 dim0 编码 log1p 字频、dim1 恒偏置，单层 V/O 单位阵 + 零 Q/K 实现均匀因果池化，不再使用随机权重。实测：`host_bench nihao 300` 1500 键总解码 avg 243.3 µs / P50 263 µs / P95 355 µs / P99 427 µs；重排层 **P50 53 µs / P99 137 µs**；多词 3720 键夹具重排层 **P50 48 µs / P99 97 µs**（均低于 0.14 ms，x86_64 主机口径） |
| 第二步 | 重排离线语义评估 | 已评估（v0.9.70） | `rust/examples/eval_rerank.rs` 在导出候选池 335 keys / 训练 267 + hold-out 68 上按量化后真实 log-Z 评估：**hold-out 成对排序 307/340 = 90.29%，首位一致 58/68 = 85.29%**（train 0.8689 / 0.8052）。权重为字频先验统计编码，长距离上下文语义仍由 4 MB int8 整句重排与 TFLite Seq2Seq 纠错承担；不宣称通用语义提升 |
| 第三步 | 非逐帧 WindowInsetsAnimationListener | 已落地（v0.9.61） | `ImeInsetsAnimation.kt`：Android 17 QPR2 用 `ViewTreeObserver.WindowInsetsAnimationListener`（仅 `onPrepare`/`onEnd`，无逐帧回调）并请求 220/180 ms 覆盖时长；API 30–36 回退 |
| 第三步 | 候选栏差分绘制 | 已落地（v0.9.69） | `CandidateBarDirtyView` + `CandidateDiffPlanner`：按槽位新旧矩形并集算脏区，`clipRect+CLEAR` 局部重画并 `invalidate(l,t,r,b)`；光标闪烁只刷光标小矩形；`CandidateDiffPlannerTest` 5 项 |
| 第三步 | 键盘只重绘变化键区域 | 已落地（v0.9.69） | 静态键面层 + 每键独立小 Canvas/`graphicsLayer` + 独立预览重组作用域，按下/抬起只重绘该键 |
| 第三步 | 复杂皮肤独立渲染链路 | 已落地（v0.9.69） | `KeyboardSkinRenderer` 专用 `milanime-skin` 线程离线渲染静态键面 ARGB_8888 Bitmap，代际计数丢弃过期请求，主线程只 `drawBitmap`；玻璃模糊走独立子窗口 `GlassBlurWindow` |
| 持续 | 每键延迟 / 帧异常 P50/P99 基线 | 真机 FrameTimeline+Perfetto BLOCKED；已建立主机确定性回归门禁 | 端侧 `PerformanceMetrics.kt` 采集每键/解码/`FrameMetrics` 帧耗时，不写盘。`scripts/perf-baseline.sh` 负责真机 adb `dumpsys gfxinfo framestats` + Perfetto（含 FrameTimeline/Input 轨道），当前云主机与 Windows 主机 `adb devices` 均为空 → 明确 BLOCKED。可执行替代门禁：`scripts/perf-regression.sh` 运行 `frame_timeline_bench`（多词 3720 键，真实引擎耗时驱动 120Hz/60Hz 虚拟 vsync 网格）与 `eval_rerank`，对照 `perf/host-frame-baseline.json` 检查 P50/P99/掉帧与 hold-out 下限。基线：基线（`perf/host-frame-baseline.json`）：引擎每键 P50 247.8 µs / P99 1107.0 µs，重排 P50 48 µs / P99 97 µs，120Hz 呈现延迟 P50/P99 8333.3 µs、60Hz 16666.7 µs，jank 0/3720，KV 前缀复用 13160 / 新算 5040 / 重排触发 1820；复跑门禁实测引擎 P50 204.5 µs / P99 1025.0 µs、重排 P99 85.0 µs、jank 0、hold-out 指标一致，全部 PASS |

## 复现命令

```bash
rm -rf /tmp/milanime-bench && mkdir -p /tmp/milanime-bench/files && cp -r app/src/main/assets/dict /tmp/milanime-bench/files/dict
cd rust && cargo run --release --example host_bench -- /tmp/milanime-bench/files/dict nihao 300
# 主机确定性 FrameTimeline + 重排语义回归门禁（对照 perf/host-frame-baseline.json）
cd .. && ./scripts/perf-regression.sh
# 真机 FrameTimeline/Perfetto（需要已授权 adb 设备）
./scripts/perf-baseline.sh
# 全量门禁
./scripts/verify-all.sh && ./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk && ./scripts/run-selftest.sh
```

## 未完成 / 风险（如实说明）

- **真机 FrameTimeline + Perfetto 基线 BLOCKED**：当前云主机 SDK 无 emulator/system-images、无 /dev/kvm、`adb devices` 为空；Windows 主机 `C:\tools\android-sdk\platform-tools\adb.exe` 存在但无已授权设备。因此真机每键 P50/P99、FrameTimeline 帧异常、键盘弹出/收起与皮肤线程/每键小层在 ColorOS 上的实际帧时间尚未实测。`frame_timeline_bench` 是主机确定性门禁，只度量引擎工作是否超出虚拟帧预算、不包含 Compose/GPU/合成耗时，**不能替代真机 Perfetto 轨迹**。
- **重排层语义口径**：新权重为词典字频先验统计编码（不是随机权重，也不是深度神经网络端到端训练所得），hold-out 成对排序 90.29%、首位一致 85.29%，低于直接逐字精确字频启发式（约 97.6%/90%），差距来自 960 高频字之外的 hash 桶冲突与 int8 量化；它提供的是可审计的轻量排序先验，通用上下文语义仍依赖 4 MB int8 整句模型和 TFLite 纠错。
- **调度取舍**：`selectSnapshot` 等上屏路径仍需主线程等待引擎线程结果以保证顺序，快速连打后立刻点选可能等待队列中按键解码完成。
- **皮肤首帧与内存**：新皮肤 Bitmap 就绪前会回退一次主线程绘制；旧图延迟 200 ms 回收，频繁切换需真机确认无明显抖动。

## 构建与门禁结果（v0.9.70）

- Gradle：`:app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleRelease` BUILD SUCCESSFUL（3m22s）；JUnit 54/54；lint 0 error / 43 warning。
- Rust：`cargo test --offline` 7/7；`scripts/verify-all.sh` exit 0；`scripts/run-selftest.sh` 93/93；`scripts/check-privacy.sh` 9 项全 OK（无 INTERNET/业务权限、无网络代码）。
- APK：`app-release.apk` 57,344,758 B，sha256 `575aec439acbefc2334feb89f183a3925c54a44037140fe747336467fdde18a8`；aapt2 核对 `com.example.milanime` versionCode 112 / versionName 0.9.70 / minSdk 26 / compileSdk 37；内含 `assets/dict/msime-rerank.bin` 36,944 B、`lib/arm64-v8a/libmilanime.so` 7,513,272 B。
- `scripts/perf-regression.sh`：PASS（主机确定性 FrameTimeline + hold-out 语义门禁；真机 FrameTimeline+Perfetto 仍 BLOCKED）。


## v0.9.122 真机口径增强（脚本已就绪，真机仍待连接）

- `scripts/perf-baseline.sh` 现会记录机型/厂商/SDK/分辨率/刷新率峰值，清零 gfxinfo 后采集 FrameTimeline + Perfetto 轨迹与 `dumpsys gfxinfo`，并由 `scripts/parse-gfxinfo.py` 解析总帧数、Janky frames、掉帧率、P50/P90/P95/P99 与各 Jank 类型计数，写入 `summary.json`。
- 首次在固定机型采集时设 `MILANIME_SAVE_DEVICE_BASELINE=1` 可保存 `perf/device-frame-baseline.json`；后续同机型复跑自动按 P50/P90/P95/P99 与 janky_percent 升高超过 10%（或绝对 +0.5）判回归并返回非零退出码。不同机型会明确 `SKIP_COMPARE`，不混用口径。
- 端侧 `PerformanceMetrics` 增加帧 P90，并由 `ImeService` 按设备真实刷新率传入单帧预算（60Hz=16.67ms、120Hz=8.33ms），避免 120Hz 屏仍按 60Hz 阈值低估掉帧。
- 当前云主机/Windows 主机仍无已授权 adb 设备，真机 FrameTimeline 数据仍为 **BLOCKED**；脚本无设备时以退出码 2 明确输出，不生成伪造基线。
