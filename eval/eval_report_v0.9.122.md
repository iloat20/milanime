# v0.9.122 性能深挖与真机基线口径

## 改动

1. **Canvas 脏区裁剪**：`KeyboardView.onDraw` 读取 `Canvas.getClipBounds`；新增纯 Kotlin `DrawCullingPolicy`，局部脏区只绘制相交按键与按压叠层；静态键面层按脏区源/目标矩形局部拷贝。静态层失效签名未改，仍仅随尺寸/页面/主题/状态变化重建，候选栏刷新和光标闪烁不触发整张键面重烘焙。
2. **联想预取可取消**：新增 `ImeService.cancelPredictionRefill()`，在 `onStartInput`、`onFinishInput`、`onWindowHidden` 以及重新调度前移除挂起的 32ms/96ms 回填任务。
3. **刷新率感知帧指标**：`PerformanceMetrics` 增加 `frameP90Ms` 与 `frameBudgetMs(refreshRateHz)`；`ImeService` 按设备当前刷新率（60Hz→16.67ms、120Hz→8.33ms）判定 jank。
4. **生命周期清理幂等**：`ImeInsetsAnimationCompat` 两条路径的清理闭包重复调用安全。
5. **真机基线脚本**：`scripts/perf-baseline.sh` 采集设备元数据、Perfetto/FrameTimeline、`dumpsys gfxinfo`，`scripts/parse-gfxinfo.py` 解析 P50/P90/P95/P99 与 jank 比例到 `summary.json`；支持固定机型基线保存与 10% 回归门禁。

## 设计取舍

- 未加入固定 20–30ms 引擎提交合并窗口：会直接增加首屏候选延迟；当前按键引擎单键约 0.2–1ms，滑行输入已有 `pushSequenceSnapshot` 批量 JNI 入口。
- JNI 热路径每次按键已由 `pushKeySnapshot` / `selectSnapshot` 单次往返返回扁平字符串数组，本轮不改边界协议；局部引用在 native 返回后由 JVM 自动释放。

## 验证

- Kotlin 单测：新增 `DrawCullingPolicyTest`、`PerformanceMetricsV09122Test`、`LifecycleCancellationV09122Test`，全量通过（317 项，0 failures）。
- `scripts/parse-gfxinfo.py` 样例解析通过；`scripts/perf-baseline.sh` `bash -n` 通过。
- 真机 FrameTimeline/Perfetto：当前主机无已授权 adb 设备，脚本按约定输出 `BLOCKED`（退出码 2），未伪造真机数据。
