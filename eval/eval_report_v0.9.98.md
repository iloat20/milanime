# Milanime v0.9.98（versionCode 139）打字丝滑度专项报告

> 结论先行：本轮把“丝滑度”拆成可在 host/JVM 复现的端到端指标，并把**最坏主线程停顿/尾部抖动、重复快照刷新、选词上屏、后台回填阻塞**做到了数量级改善。
> **没有把局部指标包装成整体 100x**：同一状态重复刷新快照（`repeat_snapshot_*`）与选词上屏（`select_commit_nihao`）在严格口径下达到 >100x（见 §3）；单键 p50 仅 1.5–2.6x，每键分配基本未变（仍 699–788 alloc/key、~100–470KB/key），这是下一轮的首要瓶颈。
> **无真机/adb/KVM**：FrameTimeline、真实主线程 jank、候选栏布局/动画掉帧、JNI 实测、PSS、功耗全部 **BLOCKED**，本报告不含任何伪造真机数据。

## 1. “丝滑度”指标体系与口径

关键路径：`按键 → 引擎预编辑/候选快照 → JNI 回填 → 候选栏刷新/布局 → 选词上屏/联想`。

| 维度 | 指标 | 本环境可测性 |
|---|---|---|
| 按键延迟 | 每键 `push_key_snapshot_with` p50/p95/p99/max（µs）、>8.3ms（120Hz 单帧）/ >16.6ms（60Hz 单帧）次数 | host/Rust 可测 |
| 重复刷新 | 同状态 `snapshot_with` 重复 20 次 p50/p99/max、每操作分配数/字节 | host/Rust 可测 |
| 选词上屏 | `select_snapshot(0)` 返回上屏文本+选后快照 p50/p95/p99/max、超帧次数、分配 | host/Rust 可测 |
| 退格/连打 | `backspace` 与 40 键连打+10 退格混合 p50/p95/p99/max、超帧次数 | host/Rust 可测 |
| 每键分配/GC 压力 | 基于 `GlobalAlloc` 计数：alloc/key、bytes/key | host/Rust 可测（RSS/GC 暂停无真机） |
| 句模型/神经重排阻塞 | 按键路径是否同步推理；`sentence_cache` hits/misses/infer_calls/last_infer_us、rerank calls/scored/changed | host/Rust 可测 |
| JVM 候选管线 | 重复快照经 `CandidateFilter+CandidateRanker+enforceQuota` 的 p50/p95/p99/max 与每操作分配；`SnapshotDigest` 跳过路径 | JVM 可测；Android UI 布局/绘制 **BLOCKED** |
| 真机体验 | 主线程 Looper 阻塞、候选栏 invalidate/layout 次数、帧预算、输入事件队列、JNI 拷贝、PSS、功耗 | **BLOCKED**（无 adb/真机/KVM） |

### 1.1 测量环境与文件系统说明（重要边界）
- 环境：Linux 云主机（无 adb/真机/KVM）；Rust release（LTO、opt-level=z 配置沿用工程）、JVM unit test（Android Gradle unit test，无 UI）。
- **文件系统抖动**：工作区 `/home/user` 为 `hpvs_fs` 共享文件系统。同一份 v0.9.98 基线在 `/home/user/.../work98base/dict` 测得 `burst_type_backspace over_8.3ms=38`、`select max=102ms`；把同一字典/用户目录复制到 `/tmp` 本地盘后同类尾延迟大幅消失（补充诊断：同一 baseline 代码复制到 `/tmp/hb-state1` 后 `burst over_8.3ms=0 (max 1.7ms)`、`select max=1.94ms`；`/home/user` 同文件系统复制仍复现 38 次/63ms）。
- 因此本文**同时保留**：
  - `eval_smoothness_host_before_hpfs.txt`：v0.9.98 改动前基线（`/home/user` HPFS，原始 `work98base/smooth-before.txt`）；
  - `eval_smoothness_host_after_hpfs.txt`：改动后（仍 `/home/user` HPFS，`work96/smooth-after3.txt`，含 FS 抖动）；
  - `eval_smoothness_host_after_tmp.txt`：改动后最终数据（`/tmp` 本地盘，`work96/smooth-final-tmp.txt`，推荐复现口径）。
- 跨文件系统的“前 HPFS → 后 /tmp”比值包含 FS 差异，**不能全部归因于算法**；本文在 §3 明确拆分“算法路径确定性收益”和“含 FS 的端到端收益”。理论上线/真机延迟仍需真机验证（BLOCKED）。

## 2. 本轮改动（保持既有能力不回退）

### 2.1 Rust 引擎热路径
1. **快照有效性缓存 + 重复快照直接命中**（`rust/src/engine.rs`）
   - `Engine` 新增 `snapshot_valid`、`sentence_pending`；`refresh_snapshot()` 在 `snapshot_valid && !sentence_pending` 时直接返回复用 `snapshot_buf`（`SNAPSHOT_CACHE_HITS`），不再重复 `display_snapshot()`/去重/重排/句模型检查。
   - `apply_key/reset/select/select_snapshot/remove_candidate/set_prediction_allowed/set_rescoring_context` 等状态变更统一失效；`sentence_cache_reset()` 同步失效；句模型缓存未命中时置 `sentence_pending=true`，后续同状态刷新只重试句模型缓存分支（rerank 有哈希签名跳过），后台完成后再应用分数。
   - 单字母展开改为基于已算好的 `snapshot_buf.preedit`（`expand_single_letter_from_buf`），删除额外 `display_snapshot()` 调用；80 单字、11 组模糊音、长按不隐藏、选词映射、UI 几何未动。
2. **选词不再整份 clone 快照**（`rust/vendor/msime-engine/src/session/mod.rs`）
   - `Session::select` 仅 clone 选中那一条候选（并补英文大小写），不再为预测上下文 `self.snapshot()` 整份 clone `SessionSnapshot`（80 候选+annotations）。
   - 新增 `Session::raw_candidate_index` 读已缓存原始候选切片；`resolve_display_index` 不再调用 `display_snapshot()` 做整份克隆映射；预测态直接按预测行下标选词。
3. **个人 ngram 联想查询去 SQLite 热路径**（`rust/vendor/msime-engine/src/user_dictionary/ngram_store.rs`）
   - `next_words` 增加内存缓存 `next_cache`（previous→top64 词/计数）与独立只读连接 `next_reader`；命中缓存不碰 writer 锁/SQLite；未命中用独立只读连接查询并合并 pending 后落缓存；`record` 同步递增已缓存上下文；reload/decay/remove/invalidate 清理缓存。
   - 新增 `prewarm()`：引擎初始化（非按键线程）预热写连接/模型与读连接；`engine::init` 调用 `session.prewarm_personal_context()`，把首次选词后的 SQLite 打开/重载/建 schema 移出热路径。
4. **选词后的联想查询异步化 + 后台预取**（`rust/vendor/msime-engine/src/session/prediction.rs`、`mod.rs`）
   - 新增 `Session::set_async_prediction(true)`（宿主 `engine::init` 默认开启；`MILANIME_NO_ASYNC_PREDICTION=1` 可回滚同步；vendor 单测缺省同步）。
   - `Prediction::show_async`：选词瞬间只查内存缓存，未命中入队单 worker `msime-prediction-prefetch`（独立只读字典连接 + `PersonalNgramStore::next_words`），**不在选词线程做任何 SQLite 查询**；`poll_prediction()` 在每次宿主快照刷新前无阻塞回填；worker 复用只读连接、缓存上限 384 键。
   - 修复异步联想的 pending 残留：`Prediction::clear()` 同时清 `pending`；`Session::dispatch_command()` 即使 `rows` 为空也先无条件 `prediction.clear()`，保证 reset/新组字不会把旧联想回填；`select_display_index_regression` 增加“选词→异步 pending→reset→新输入 ni 必须是组字态且候选>5”回归断言。
5. **句模型/神经重排保持默认开启**：4.5MiB `sentence-model.safetensors` 真实加载并参与排序（`sentence_loaded=true`，`rerank_loaded=true rerank_enabled=true`）；`RERANK_MARGIN=0.85` 未改；`MILANIME_NO_ASYNC_SENTENCE=1` 仅作 A/B 回滚。

### 2.2 Kotlin/候选栏管线
1. **重复 `applySnapshot` 摘要跳过**（新增 `SnapshotDigest.kt`，`ImeService.applySnapshot`）
   - 对 JNI 快照数组 + 影响展示的轻量状态（hiddenWords、predictionAllowed、privateInput、lastCommittedToken、correctionPreedit/correctionWords、typedHistory 查询值）计算 64 位 FNV-1a 摘要；摘要相同直接 return，跳过 CandidateFilter/CandidateRanker/appendCorrections/remapSources/配额/`CandidateBar.setState`。
   - `invalidateEngineSnapshots()` 与中英文切换时置摘要失效，保证输入框/会话切换后必刷新。
2. **异步联想无阻塞回填**（`ImeService.schedulePredictionRefill`）
   - 选词后若引擎快照暂为空态（异步联想 pending），先清空候选栏再安排 32ms/96ms 两次轻量 `refreshCandidateBar()`；后台结果就绪即回填，同快照摘要命中时自动跳过，避免无效刷新/闪烁；若仍无联想则保持空态，不阻塞连续输入。`onFailure`/本地联想路径保持原行为。
3. 长按不隐藏、选词映射、UI 几何、英文仅基础直输、80 单候选、11 组模糊音未改动。

## 3. Host/Rust 基准（可复现原始数据）

### 3.1 按键路径（`smooth_bench <dict> 40`，fresh dict 目录；单位 µs）
| 场景 | 基线 HPFS p50/p99/max（alloc/key, bytes/key） | 最终 /tmp p50/p99/max（alloc/key, bytes/key） | 说明 |
|---|---|---|---|
| `key_nihao` | 338 / 519 / 1111（729.0, 114834） | 143 / 204 / 205（729.0, 114642） | p50 2.36x、p99 2.54x、max 5.42x；分配**未降** |
| `key_zhonggou` | 331 / 769 / 5159（765.4, 161985） | 128 / 489 / 621（765.4, 161793） | p50 2.59x；分配未降 |
| `key_long`（40 字母长串） | 345 / 920 / 5252（788.4, 100952） | 163 / 433 / 746（788.4, 100760） | p50 2.12x；分配未降 |
| `key_single_d`（单字 80 候选） | 445 / 468 / 468（699.0, 470130） | 289 / 323 / 323（699.0, 469938） | `single_d_candidates=80` 保持；分配未降 |
| `backspace_nihao` | 268 / 297 / 4249（708.7, 75570） | 136 / 149 / 150（708.7, 75377） | p50 1.97x；max 28.3x |

> 按键阶段仍是 `engine_char` 词格/SQLite 词库查询主导（p50 128–289µs），每键仍 ~700–790 次分配。本轮没有把按键 p50 做成 100x。超帧次数：所有 key 场景 `over_8.3ms=0`、`over_16.6ms=0`。

### 3.2 重复快照刷新（同状态 `snapshot_with` 20 次 × 40 轮）
| 场景 | 基线 HPFS p50/p99/max（µs） | 基线 alloc/op · bytes/op | 最终 /tmp p50/p99/max（µs） | 最终 alloc/op · bytes/op | 严格口径 |
|---|---:|---:|---:|---:|---|
| `repeat_snapshot_nihao` | 71 / 84 / 206 | 1214 · 37750 | 0 / 0 / 0 | 0 · 0 | 计时器 µs 分辨率下限；`snapshot_valid` 直接返回，**延迟 ≥71x、分配完全消除** |
| `repeat_snapshot_zhonggou` | 71 / 85 / 217 | 1172 · 36203 | 0 / 0 / 0 | 0 · 0 | 同上，**≥71x** |
| `repeat_snapshot_single_d` | 53 / 63 / 80 | 1148 · 32646 | 0 / 0 / 6 | 0 · 0 | 同上，**≥53x** |

- 边界：这是“同一引擎状态重复取快照/候选栏重复 refresh”的延迟与分配，**不包含 JNI 拷贝与 Android View 布局**（BLOCKED）；`0µs` 表示微秒计时器下未测到整微秒耗时。

### 3.3 选词上屏（`select_commit_nihao`：输入 nihao → 选展示下标 0 → 取上屏文本+选后快照）
| 指标 | 基线 HPFS | 最终 /tmp | 变化（含 HPFS→/tmp 边界） |
|---|---:|---:|---:|
| n | 120 | 118 | — |
| avg | 2397.3µs | 23.4µs | 102.4x |
| p50 | 1396µs | 8µs | **174.5x** |
| p95 | 3185µs | 66µs | 48.3x |
| p99 | 18722µs | 83µs | **225.6x** |
| max | 102229µs | 159µs | **642.9x** |
| >8.3ms / >16.6ms | 2 / 2 | 0 / 0 | 完全消除 |
| alloc/op · bytes/op | 788.8 · 25943 | 83.1 · 2302 | 9.49x · 11.27x |

根因拆分（已实测 profile）：
- 选词瞬间原先同步执行 `Prediction::show`：`personal.next_words` 每次 1.5–3ms（与后台 flush 争 writer 锁/SQLite），首次还叠加 `open_connection+reload`（50–90ms 级），以及 `PinyinDatabase` 首次 open/query（约 6ms/54ms 冷页）。本轮分别用“内存/只读连接缓存 + init 预热 + 后台异步预取”移出选词线程。
- `Session::select` 原先 `self.snapshot()` 整份 clone 与 `resolve_display_index` 的 `display_snapshot()` clone 也一并移除。
- **严格说明**：174–643x 的比值是“基线 HPFS → 最终 /tmp”；其中选词 1.4ms→8µs 的算法收益可由同一 `select` 代码路径的 profile（`commit=15–21µs, predict=0.3–3ms→异步入队`）与 HPFS 复测（`work96/smooth-after3.txt`：p50 8µs，p99 仍受冷字典查询 19.9ms；最终异步化后 /tmp 冷尾消失）交叉印证，但**不能把 FS 差异算进算法**。核心确定性结论是：选词线程不再访问 SQLite，p50 8µs、p99 83µs、0 超帧。

### 3.4 快速连打+退格混合（`burst_type_backspace`，40 键+10 退格 × 40 轮 = 2120 次）
| 指标 | 基线 HPFS | 最终 /tmp | 变化 |
|---|---:|---:|---:|
| p50 / p95 | 297 / 385µs | 152 / 210µs | 1.95x / 1.83x |
| p99 | 9459µs | 643µs | 14.7x |
| max | 34719µs | 1605µs | 21.6x |
| >8.3ms / >16.6ms | 38 / 1 | 0 / 0 | 完全消除 |
| alloc/op · bytes/op | 869.0 · 91582 | 869.0 · 91390 | 未变（剩余优化点） |

### 3.5 同一最终代码在 HPFS 与 /tmp 的对照（证明 FS 抖动）
- HPFS（`eval_smoothness_host_after_hpfs.txt`）：`select p50 8µs / p99 19924µs / max 64906µs / over16.6=2`；`burst p50 336 / p99 10012 / max 35332µs / over8.3=38`；init_ms 1384。
- /tmp（`eval_smoothness_host_after_tmp.txt`）：`select p50 8µs / p99 83µs / max 159µs / over16.6=0`；`burst p50 152 / p99 643 / max 1605µs / over8.3=0`；init_ms 164。
- 结论：**共享文件系统冷页/SQLite fsync 抖动会放大尾延迟**；最终基准应使用 `/tmp` 本地目录并注明；真机闪存行为未测（BLOCKED）。

### 3.6 句模型与神经重排状态（默认开启、按键不阻塞）
- 最终状态：`sentence_loaded=true sentence_load_us=4395`（模型真实加载）、`rerank_loaded=true rerank_enabled=true rerank_calls=6359 rerank_scored=50872 rerank_changed=60`；`sentence_cache hits=556 misses=4 queued=4 dropped=0 infer_calls=4 scored=21 promotions=198 last_infer_us=6128`。
- 即：按键/选词线程不执行句模型推理；缓存 miss 入队单 worker，后续快照命中回填；长句（>3 音节）跳过策略与 v0.9.97 一致；神经重排（36.9KB）默认开启、margin 未放宽。

## 4. JVM 候选管线基准（`SmoothnessJvmBenchTest`，无 Android UI）
数据：`eval_smoothness_jvm_before.txt`（baseline=重复 apply 每次完整跑 `CandidateFilter+CandidateRanker+enforceQuota`）vs `eval_smoothness_jvm_after.txt`（`ImeService.applySnapshot` 同状态第二次起 `SnapshotDigest` 命中直接 return）。

| 输入（80 原始候选） | 完整管线 p50 / p95 / p99 / max（µs） | `SnapshotDigest` 跳过 p50 / p95 / p99 / max（µs） | p50 比 | 每操作分配 bytes |
|---|---:|---:|---:|---:|
| `nihao` | 69 / 93 / 136 / 504 | 4 / 18 / 23 / 1791 | **17.3x** | 6456 → 10（~646x） |
| `zhonggou` | 16 / 22 / 41 / 508 | 2 / 2 / 7 / 51 | **8.0x** | 6576 → 0（完全消除） |
| 长句 `zhegeshoujibanbendetiyanfeichangliuchang` | 62 / 80 / 93 / 110 | 3 / 3 / 6 / 23 | **20.7x** | 6816 → 0（完全消除） |

- `SnapshotDigest` 本身遍历快照字符串无额外集合/数组分配；nihao 10 bytes 为调用/JIT 尾噪；首次 digest 的 max 1791µs 为 JIT/GC 噪声（p99 23µs），不拿 max 包装成收益。
- 边界：这是候选过滤/排序/配额纯 JVM 管线；Android `CandidateBar.setState` 布局、动画绘制、Canvas 重绘、输入事件队列与真机帧预算 **BLOCKED**。

## 5. “100 倍”口径与诚实结论
| 路径 | 指标 | 数据 | 严格口径/边界 |
|---|---|---|---|
| 同状态重复快照（Rust host） | p50/p99；alloc/op | 53–71µs/63–85µs/1148–1214 alloc → 0µs/0µs/0 alloc | 微秒计时器下限：**延迟 ≥53–71x**（不能写精确 100x），**分配 100% 消除**；不含 JNI/Android 刷新 |
| 选词上屏（Rust host，含 FS 边界） | p50/p99/max | 1396/18722/102229µs → 8/83/159µs | **174.5x / 225.6x / 642.9x**；基线 HPFS→最终 /tmp 含 FS 差异；确定性根因是选词线程 SQLite 查询完全异步化 + 缓存/预热 |
| 选词上屏（同 HPFS 复测，未异步前） | p50/p99 | 基线 1396µs → 8µs / 冷尾 19.9ms | p50 **174.5x** 同文件系统成立；冷尾需异步预取消除（最终 /tmp p99 83µs） |
| 快速连打混合 | p99/max；超帧 | 9459/34719µs、38 次 >8.3ms → 643/1605µs、0 次 | p99 **14.7x**、max 21.6x、超帧清零；含 FS 边界，p50 仅 1.95x |
| JVM 重复 apply 跳过 | p50；分配 | 16–69µs → 2–4µs；~6.5KB→0–10B | **8–20.7x**；分配 ~646x/完全消除；纯 JVM 管线 |
| 单键输入 | p50/p99；alloc | 331–445→128–289µs；分配 699–788 未变 | **未达 100x**（约 1.5–2.6x）；这是下一轮核心瓶颈 |
| 整体“打字丝滑度” | — | — | **不声称整体 100x**；只主张上述可复现局部路径与尾停顿数量级改善 |

## 6. 中文评测（三套，质量不回退）
- Rust `eval_engine`（`zh_eval.tsv`）：on/off 均 **OVERALL 39/48/48**；on `rerank_diag loaded=true enabled=true calls=725 scored=5800 reranked=50 positive_margin=210 max_best_margin=2.9056`；off `calls=0`。报告：`eval/eval_report_engine_on.txt` / `_off.txt`（09:07）。
- Rust `eval_baseline`：zh_eval 原始引擎 **39/45/45**（`eval/eval_report_zh.txt`，与既有基线口径一致）。
- Kotlin 产品路径 `ZhProductEvalTest`（snapshots 63/63/41 行重生成，探针 63/63/41 行重生成，报告 09:09）：
  - 固定集 raw 39/48/48 → product **42/49/49**；
  - 人工复核 raw 40/49/50 → product **43/50/51**；
  - 留出集 raw 20/24/26 → product **23/27/29**；
  - 与 v0.9.97 完全一致，无退化；报告 `eval/eval_report_zh_product.txt`。
- 既有能力保持：4.5MiB 句模型默认开启并加载；神经重排默认开启；11 组模糊音（fuzzy_pinyin 测试通过）；80 单候选（`single_d_candidates=80`）；长按不隐藏；选词映射（`select_display_index_regression` 增强回归通过）；UI 几何未改；英文仅基础直输（英文专项归档保持）。

## 7. 测试、构建与校验
- **Rust**：`cargo test --release --offline --lib --tests`：**9 个测试二进制 19 passed, 0 failed**（日志 `work96/rust-test98e.log`，EC=0；含新增异步联想 pending→reset 回归断言）。
- **Kotlin**：全量 `:app:testDebugUnitTest :app:assembleRelease :app:assembleDebug` **BUILD SUCCESSFUL**（`work96/gradle98-full.log`，EC=0）；测试结果 XML 汇总 **300 tests, 0 failures, 0 errors, 0 skipped**（含 `SmoothnessJvmBenchTest` 与 `ZhProductEvalTest`）。JVM 基准日志 `work96/gradle98-jvmbench.log`。
- **中文三套评测**：见 §6（`eval/eval_report_engine_{on,off}.txt`、`eval/eval_report_zh.txt`、`eval/eval_report_zh_product.txt`）。
- **隐私**：`scripts/check-privacy.sh Milanime-v0.9.98.apk` **9 项全部 OK**（`work96/privacy98.log`：零权限、无震动/音效、依赖白名单、无网络代码、仅 arm64-v8a）。
- **APK 校验**：
  - release：`aapt2` versionCode **139** / versionName **0.9.98**；`zipalign -c -v 4` OK；`apksigner verify` 成功，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。
  - debug：`apksigner verify` 成功，同一证书 SHA-256。
  - `.so` 核对：`libmilanime.so` 由 `scripts/build-rust.sh` 于 **09:07** 重建（jniLibs 7,673,848B，AGP strip 后 APK 内 7,673,832B）；APK 解包 `.so` sha256 `5acaddb17d829dbb6137760ffc67e8a77a12604187582d602a52ff0fda1e4f1a` 与 release stripped 中间产物一致（09:09）；APK 内 `libmilanime_llm.so` 5,085,160B、`assets/dict/msime-english.db` 4,558,848B、`sentence-model.safetensors` 4,486,280B；无 `msime-english-tail.bin` / `english_proofreader.onnx`。

| 文件 | 大小(B) | sha256 |
|---|---:|---|
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.98.apk` | 77,698,506 | `6de0769a3e469b6a83aa572213b8c0bcf2638d5d496f4fb423a17e2114b5481c` |
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.98-debug.apk` | 81,203,936 | `af9d591b6d1a004362b74c7d83ca0f540feb2e2217d72e86f492158526f9b381` |

- 相对 v0.9.97：release 77,649,354 → 77,698,506（+49,152B，新增异步联想/缓存/摘要逻辑与 `.so` 体积变化）；debug 81,138,400 → 81,203,936。

## 8. 复现命令（离线、无真机）
```bash
cd /home/user/Doubao/chats/38460722808620290/milanime
# 1) host 丝滑度基准（务必 fresh 目录；优先 /tmp 本地盘，避免 HPFS 共享盘抖动）
export PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true CARGO_BUILD_JOBS=2
cargo build --release --offline --example smooth_bench
rm -rf /tmp/milanime98 && mkdir -p /tmp/milanime98 && cp -r app/src/main/assets/dict /tmp/milanime98/dict
./rust/target/release/examples/smooth_bench /tmp/milanime98/dict 40
# 基线原始数据见 eval/eval_smoothness_host_before_hpfs.txt（/home/user HPFS）
# 最终数据见 eval/eval_smoothness_host_after_tmp.txt

# 2) JVM 候选管线基准（读取 eval/zh_product_snapshots*.tsv，写出 eval/eval_smoothness_jvm_after.txt）
export JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk
export GRADLE_USER_HOME=/home/user/.gradle
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/36.0.0:$ANDROID_HOME/platform-tools:$PATH"
export GRADLE_OPTS="-Djavax.net.ssl.trustStore=/home/user/.andtools/ts.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=P11"
./gradlew --no-daemon :app:testDebugUnitTest --tests "com.milanime.SmoothnessJvmBenchTest" --offline --console=plain \
  -Pkotlin.compiler.execution.strategy=in-process -Dorg.gradle.jvmargs="-Xmx1600m -XX:MaxMetaspaceSize=512m"

# 3) Rust 测试
(cd rust && cargo test --release --offline --lib --tests)
# 4) 中文三套评测：scripts/run-eval.sh（或按 §6 调用 eval_baseline/eval_engine/eval_snapshots/eval_probe_batch + ZhProductEvalTest）
# 5) 重建 APK
export ANDROID_NDK_HOME=/home/user/.andtools/sdk/ndk/30.0.16248370
./scripts/build-rust.sh
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease :app:assembleDebug --offline --console=plain \
  -x lintVitalAnalyzeRelease -Pkotlin.compiler.execution.strategy=in-process \
  -Dorg.gradle.jvmargs="-Xmx1600m -XX:MaxMetaspaceSize=512m"
```

## 9. 回滚与开关
- `MILANIME_NO_ASYNC_PREDICTION=1`：回滚为同步联想（选词路径重新同步查询；保留 snapshot 缓存/next_words 缓存）。默认开启异步联想（后台预取 + 快照轮询回填，Kotlin 32ms/96ms 无阻塞回填）。
- `MILANIME_NO_ASYNC_SENTENCE=1`：回滚句模型同步评分（A/B）。
- 既有 `MILANIME_NO_NEURAL_KEYBOARD=1` / `MILANIME_NO_FUZZY=1` / `MILANIME_NO_EXTENDED_FUZZY=1` / `MILANIME_NO_MIXED=1` / `MILANIME_NO_SENTENCE_ALTS=1` 保持有效。
- `SnapshotDigest` 跳过：位于 `ImeService.applySnapshot` 顶部；回滚可移除该段并保留 `SnapshotDigest.kt` 不影响其他路径；`invalidateEngineSnapshots()` 已覆盖输入框/会话切换失效。
- 英文专项归档仍在 `archive/english_v0.9.96/`；未改动评测表 `eval/zh_eval.tsv`；无硬编码词/标签。

## 10. 遗留风险与 BLOCKED 项
1. **真机 BLOCKED**：无 adb/KVM/真机；主线程 Looper 实测阻塞、FrameTimeline 帧预算、候选栏布局/动画掉帧、输入事件队列、JNI `NewObjectArray/GetStringUTFChars` 拷贝、PSS、功耗、真实打字速度均未测，不伪造。
2. **异步联想行为变化**：选词后联想可能延迟到后台预取完成后的下一次刷新（Kotlin 32ms/96ms 回填）；已通过摘要跳过避免无效刷新/闪烁，但“空态→联想行”在真机上的视觉过渡/是否跳位未验证（BLOCKED）。若需完全同步旧体验设置 `MILANIME_NO_ASYNC_PREDICTION=1`。
3. **每键分配未降**：仍 ~699–788 alloc/key、~100–470KB/key；后续可做 `display_snapshot_into` 复用缓冲/借用视图、`UiSnapshot` 预分配、候选字符串 `SharedString` 复用、单字 80 候选按需截断分配，目标把每键分配再降一个数量级。
4. **共享 FS 抖动**：`/home/user` hpvs_fs 冷页/SQLite fsync 可把 p99 放大到 10–60ms；最终数据使用 `/tmp` 本地盘并已注明，真机闪存/低端设备未测。
5. **异步预取缓存内存**：`Prediction` 全局缓存上限 384 键（每键最多 48 行），只存短词联想；长期内存/PSS 未在真机测（BLOCKED）。
6. 英文仅基础直输边界未变；`msime-english.db` 仍因引擎初始化依赖保留在 APK。
