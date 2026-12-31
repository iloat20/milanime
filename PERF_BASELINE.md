# 流畅性基线（已压缩，2026-12-27）

> 原文记录 v0.9.70 的逐项验收（含已移除组件），完整历史见 git。当前以 `scripts/perf-regression.sh` 与 `perf/host-frame-baseline.json` 为准。

当前约束与验收口径：

- 主线程零同步词典查询；词典/解码/学习等引擎调用串行在 `milanime-engine` 线程，异步快照只应用最新一代；主线程仅同步调用带 session token 的轻量 Rust 方案状态机（`schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit`），耗时计入 `PerformanceMetrics.schemeJni`。
- 主机确定性回归（`scripts/perf-regression.sh`）检查多词夹具 120Hz/60Hz 虚拟 vsync 下的 P50/P99/掉帧、重排层耗时与 hold-out 成对排序/首位一致率。
- `scripts/perf-baseline.sh` 提供真机 FrameTimeline/Perfetto 采集；无 adb 设备时标记 `BLOCKED`，不伪造数据。
- 端侧 `PerformanceMetrics` 仅内存环形缓冲记录延迟/帧耗时，不写盘、不记录输入内容。
