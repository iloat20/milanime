# 基准与性能记录（已压缩，2026-12-27）

> 本文原为 v0.9.37 时代的逐轮实测长文（已含 ONNX Runtime、英文校对/滑行、小 LLM 等已移除组件），现只保留现行入口；需要历史原始数据请查 `git log` / 对应版本 tag。

当前基准与门禁：

- `scripts/bench-host.sh`：主机端 `host_bench` 解码基准（真实词库，确定性输入夹具）。
- `scripts/perf-regression.sh`：主机确定性 FrameTimeline + 重排 hold-out 回归，对照 `perf/host-frame-baseline.json` 检查 P50/P99/掉帧与排序下限。
- `scripts/perf-baseline.sh`：真机 adb FrameTimeline / Perfetto 采集（无设备时输出 `BLOCKED`）。
- `scripts/verify-all.sh`：全量门禁（含源码级隐私/依赖白名单、Rust/Python/Android/JVM 回归、词典清单、依赖来源校验；APK 级隐私体检由 CI 在构建后执行）。

现行性能设计要点：

- 热路径在 Rust 引擎内完成候选生成/排序，JNI 契约只传 `String`/`String[]`/`int`/`boolean`；错音提示随快照第 4 槽返回；主线程只保留带 session 校验的轻量方案状态机 JNI（`schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit`），解码/学习/词典调用仍全部在专用引擎线程。
- 重排权重 `msime-rerank.bin`（36,944 B int8 mmap + 前缀 KV 缓存）与 4.5 MiB `sentence-model.safetensors` 在后台线程评分/缓存，按键线程不等待长推理。
- 词典与索引全部只读 mmap；完整词库为 415,126 条（词典版本 2.4.39；版本号以 `tools/lexicon/DICT_VERSION` 为单一真源）。
