# v0.9.129 打字丝滑度优化实测

口径：同一台 Linux VM、同一份全新词典副本；`smooth_bench` 为 Rust 主机逐键引擎热路径（不含 Android UI/JNI 转换），`SmoothnessJvmBenchTest` 为 Kotlin 候选处理管线（不含 Android Canvas/JNI 完整耗时）。两者均不是真机帧时间。

## Rust 逐键热路径（`smooth_bench`，rounds=8）

| 指标 | v0.9.128 基线 | v0.9.129 | 变化 |
|---|---:|---:|---:|
| key_nihao avg / p99 (us) | 88.1 / 158 | 81.2 / 149 | -7.8% / -5.7% |
| key_nihao alloc/op | 276.9 | 84.9 | **-69.3%** |
| key_nihao bytes/op | 20,001 | 18,657 | -6.7% |
| key_zhonggou avg / p99 (us) | 115.7 / 264 | 112.6 / 172（16 轮稳定值） | -2.7% / -34.8% |
| key_zhonggou alloc/op | 484.2 | 136.3 | **-71.9%** |
| key_zhonggou bytes/op | 50,342 | 20,742 | **-58.8%** |
| key_long avg / p99 (us) | 116.3 / 207 | 81.5 / 159 | -29.9% / -23.2% |
| key_long alloc/op | 374.0 | 126.7 | **-66.1%** |
| key_single_d avg (us) | 67.0 | 29.1（16 轮） | -56.6% |
| backspace_nihao alloc/op | 250.3 | 68.3 | **-72.7%** |
| burst_type_backspace avg / p99 (us) | 164.8 / 1,127 | 147.4 / 1,162；16 轮 112.7 / 1,006 | -10.6% / 持平 |
| burst_type_backspace alloc/op | 843.9 | 567.6（8 轮）；354.5（16 轮） | **-32.7% ~ -58.0%** |

所有 `smooth_bench` 场景 `over_8.3ms=0`、`over_16.6ms=0`。

## Kotlin 候选管线（`SmoothnessJvmBenchTest`）

| 输入 | v0.9.128 avg / p99 (us) | v0.9.129 avg / p99 (us) | alloc B/op |
|---|---:|---:|---:|
| nihao | 59.0 / 130 | 39.0 / 99 | 3,661 → 3,375（-7.8%） |
| zhonggou | 10.6 / 30 | 6.9 / 13 | 3,816 → 3,480（-8.8%） |
| zhegeshoujibanbendetiyanfeichangliuchang | 21.8 / 64 | 27.9 / 42 | 4,016 → 3,600（-10.4%） |

## 质量回归

- 重跑质量评测流程：准确率 Top1/Top5 14/14（100%）、简拼 Top1/Top5 19/19（100%）、纠错 Top1/Top5 13/13（100%）；联想平均 29.6、最少 16、17/17 有效上屏（达标线 ≥25、≥15、100%）。
- Rust 优化前后（同一词典副本）`eval_typing_quality` 产出的 `typing_quality_snapshots.tsv` 与 `typing_quality_predictions.tsv` 逐字节一致（diff 为 0）。
- Rust `cargo test --offline` 全量通过；Android `testDebugUnitTest` 330 项通过。

## 改动摘要

- Rust：整串简拼直查改为栈上变体展开 + 借用码查倒排索引 + 共享 pinyin SharedString + 64 项有界缓存（含空结果）；合并去重不再建 HashSet；候选分类/模糊简拼匹配改为栈上固定数组，去掉每候选 Vec/String 分配。
- Kotlin：`enforceQuota` 常见路径零分配；移除快速重排整份映射 `copyOf`；`SnapshotWords` 只读切片 + 复用来源草稿数组；过滤延迟归一化、记忆键归一化免分配；延迟任务与 LLM 提示词改为真正触发时才构造并入参复用。
- UI：修复候选栏折叠态每次按键都调用 `NativeBackdrop.clear()`（unregister + setBackdropRenderEffect(null)）的问题；折叠槽位 RectF/刚性行偏移缓冲原地复用；联想槽位计算不再复制头部 FloatArray；候选栏无障碍管理器缓存。
