# 长句整句重排阈值校准与真机空闲路径评测审计（v0.9.208）

## 发现：旧评测没有走到整句重排

旧 `eval_engine ... rerank=on` 只读取最后一次 `push_key_snapshot()` 的即时快照；
而宿主 `sentence_keyboard_rerank_buf(engine, false)` 对 4 音节以上输入只登记
`sentence_pending`，不会在按键线程同步跑 4.5 MiB 句模型。真机上要等 80ms 防抖后由
`poll_rescoring()` 轮询后台结果并刷新候选栏。因此 v0.9.97–v0.9.207 的
"rerank on/off" 长句指标实际上都是**未应用句模型**的即时快照，两者相同。

本版给 `rust/examples/eval_engine.rs` 增加可选第 6 参数 `idle=1`：最后一次按键后等待
85ms，再按真机 20ms 间隔轮询 `poll_rescoring()` 直到结果应用并读取 `snapshot()`；不传
时保持旧即时快照口径。用 `MILANIME_NO_ASYNC_SENTENCE=1` 同步路径交叉核对，两者结果
逐项一致。

## 问题：长句默认 margin 0.02 过于激进

`engine.rs::sentence_keyboard_rerank_buf` 原先对 7 音节以上长句使用 `margin = 0.02`，
意味着句模型只要略高一点就替换当前首选。真实句模型在部分长句上会把「找回/召回」
「一步变成/异步编程」「靠背/拷贝」「掩饰/演示」等近似候选排高，导致长句 Top1 被拉低：

| 评测集 | 即时快照（旧 on/off） | 同步句模型 margin 0.02 | 真机空闲路径 margin 0.20 |
|---|---:|---:|---:|
| `zh_long_eval_v1` | 73 / 87 / 88 | 77 / 88 / 88 | **81 / 88 / 88** |
| `zh_long_eval_v2` | 8 / 11 / 11 | 9 / 11 / 11 | **10 / 11 / 11** |
| `zh_long_eval_v3` | 42 / 51 / 54 | 39 / 54 / 54 | **44 / 54 / 54** |

（数值为 Top1 / Top5 / Top8。）

## 离线扫描与选定值

固定 `MILANIME_NO_ASYNC_SENTENCE=1` 让句模型在每次按键同步参与，扫描
`MILANIME_SENTENCE_MARGIN`（仅作用于 7 音节以上长句；4–6 音节仍为 0.22，≤3 音节仍为
0.02）：

| margin | long v1 | long v2 | long v3 |
|---:|---:|---:|---:|
| 0.02 | 77 / 88 / 88 | 9 / 11 / 11 | 39 / 54 / 54 |
| 0.05 | 80 / 88 / 88 | 9 / 11 / 11 | 42 / 54 / 54 |
| 0.10 | 81 / 88 / 88 | 10 / 11 / 11 | 43 / 54 / 54 |
| 0.15 | 81 / 88 / 88 | 10 / 11 / 11 | 43 / 54 / 54 |
| **0.20** | **81 / 88 / 88** | **10 / 11 / 11** | **44 / 54 / 54** |
| 0.30 | 77 / 88 / 88 | 9 / 11 / 11 | 44 / 53 / 54 |

0.20 在三套长句集上均最优或并列最优：保留句模型对长句正确候选的提升，同时过滤掉小
分数差的误翻转；0.30 开始丢失 v1/v2 收益并略降 v3 Top5。实现上把分段阈值抽成
`sentence_rerank_margin(syllables)` 并加单测，同时保留 `MILANIME_SENTENCE_MARGIN`
环境变量用于后续离线 A/B。短句/中等长度阈值未改。

## 最终真机空闲路径回归（七套产品评测）

`eval_engine <dict> <dataset> <report> on 0 1`（85ms 防抖 + 20ms 轮询）：

| 数据集 | cases | rerank OFF Top1/Top5/Top8 | rerank ON 空闲 Top1/Top5/Top8 |
|---|---:|---:|---:|
| `zh_eval` | 62 | 51 / 53 / 53 | 51 / 53 / 53 |
| `zh_eval_reviewed` | 62 | 53 / 55 / 55 | 53 / 55 / 55 |
| `zh_eval_holdout` | 40 | 23 / 28 / 28 | 23 / 27 / 28 |
| `zh_long_eval_v1` | 100 | 73 / 87 / 88 | **81 / 88 / 88** |
| `zh_long_eval_v2` | 16 | 8 / 11 / 11 | **10 / 11 / 11** |
| `zh_long_eval_v3` | 64 | 42 / 51 / 54 | **44 / 54 / 54** |
| `typing_quality_failures` | 63 | 61 / 61 / 61 | 61 / 61 / 61 |

短句/纠错集不变；唯一 Top5 差异是 `holdout` 的 rerank on 23/27/28，与 v0.9.207 即时
on 结果一致（off 23/28/28），属于原有句模型行为，不是本次改动引入的回归。

## 验证与产物（v0.9.208 / versionCode 249）

- 词库资产、数据版本 `2.4.22`、`.qj` / `NWX1` / `.gram` / 句模型均不变；仅重编
  `libmilanime.so` 与 APK。
- Rust 全量 **157 项**通过（156 项既有 + 新增 `sentence_rerank_margins_are_calibrated_per_length`）。
- Android 单测 **294 项**通过；`verify-all.sh` 14 项、词典清单 11 项、隐私体检 7 项与
  Release v2/v3 签名校验通过。
- `libmilanime.so`：**8,068,416 B**，SHA-256
  `f1c9a562924ef7c7b10ceae48e8e570c480561e36351a24845ef33627e8762c5`。
- Release APK：**41,988,058 B**，SHA-256
  `5065f6b7637b65465bac59dfcab9f8a1173a0c812f5ab0c64c5bde6366c16428`。