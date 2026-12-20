# milanime v0.9.106 性能优化与验证报告

日期：2026-12-20  
版本：`versionCode 147` / `versionName "0.9.106"`  
仓库：`/home/user/Doubao/chats/38460722808620290/milanime`

## 1. 本轮目标与结论

针对 v0.9.105 后用户指出的两个问题继续拆解并修复：

1. `engine_char` 只占总 p50 的 36–42%，非引擎部分约占 60%；
2. 长句 p99 尾部偏长（v0.9.105 同机 A/B 下 p99/p50≈1.82）。

**拆解结论**：在 `host_bench` 中 `total = engine_char + snapshot + rerank`。v0.9.105 长句非引擎约 114µs，其中神经重排 `rerank≈86µs` 是大头，`snapshot≈19µs`（收集/分层/截断）不是主因；固定四桶分层本身仍为 O(n) 计数排序，耗时约 0.14–0.3µs。长句尾部尖峰经 `MILANIME_PROFILE_DICT=1` 定位到 `mark_autocorrect_candidates` 中重复整串读音折叠扫描（`mark` 尖峰 76–138µs），属于引擎内部；同时重排与合并路径存在可消除的冗余工作量。

**结果**：同主机交替 A/B 三轮中位，长句 `qingniyihuierdaoanzhuoshangzhaodao` 的 p50/p95/p99 从 191/286/347µs 降至 130/174/196µs，尾部差 p99−p50 从 156µs 收窄至 66µs，p99/p50 从 1.82 降至 1.51；非引擎（snapshot+rerank）占长句总 p50 比例从约 55% 降至约 41%。注意本机存在宿主调度快慢窗口波动，以上采用同窗口交替 A/B 的保守数据。

## 2. 具体改动

### 2.1 神经重排 `rerank`（`rust/src/rerank.rs`、`rust/src/engine.rs`）
- 只对第 2..8 位中与第 2 候选字符长度相同的可重排候选评分；第 1 位永不改序；无可重排候选时整段跳过评分。长句 `scored_candidates` 从 38080 降到 24220（约 −36% forward 步骤）。
- 所有候选共享一份 `prefix_kv`，不再为每个候选复制整份 8KB KV；候选只覆盖追加的尾部槽位，逐位结果等价。
- prefix token 改为栈上 `[u16; MAX_LEN]` 填充，去除每键一次 `Vec` 分配。
- 真正改序时只用 `mem::take` 原地搬运 eligible 槽位的字符串，不再 clone 前 n 条。
- 未改序时复用第一次 `rerank_signature`，只有真实改序才重算全候选哈希。
- x86_64 新增 SSE2 `dot_i8_sse2`（16×i8 符号扩展 + `_mm_madd_epi16`），与标量整数结果逐位一致；新增单测 `sse2_dot_matches_scalar_bitwise` 覆盖长度 0/1/7/15/16/17/31/32/33/48/64 与 `i8::MIN`。

### 2.2 长句尾部根因 `mark_autocorrect_candidates`（`vendor/msime-engine/src/quanpin/series.rs`）
- 原实现每个候选 × 每个纠错切分重复调用 `folded_reading_equal` 扫描整串读音。
- 改为：raw 折叠一次，primary + corrected_cuts 各折叠一次并过滤等于 raw 的切分存入 `Vec<String>`；为空直接返回；候选 `item.pinyin` 复用同一 `String` 缓冲折叠一次再比较；仅命中时惰性 clone raw。
- 效果（profile）：pos19 dict 130→约30µs、pos23 165→约39µs、pos28 85→约24µs；长句 `engine_char` p99 从约229–243µs 降至约105–109µs。

### 2.3 模糊合并与简拼门禁（`series.rs`、`dictionary.rs`）
- `merge_series_by_coverage_borrowed` 由栈上稳定插入排序改为栈上计数排序（cover 0..511）+ 原地环置换（`WordItem: Default`），超出范围/≥512 回退 `sort_by_key`，保持稳定降序与重复项保留首次的语义；`dict_profile` merge 从约19µs 降至典型 4–20µs。
- `initialism_sentence_rows` 先按字节流做去撇号长度 4..8、全小写、无 a/e/i/o/u 门禁，仅潜在纯声母串才构造 `letters`，长句每键不再预先分配收集 34 字的 `String`。
- 曾试验 `CACHE_CAPACITY` 128→256，位置尖峰不变（表明不是 FIFO 淘汰），已恢复 128。

### 2.4 诊断埋点（仅 `examples/host_bench.rs`，不进入 APK）
- 新增输出 `engine_char p50/p99`、`rerank_prefix p50/p99`、`rerank_score p50/p99`。
- `MILANIME_BENCH_POS=1` 输出每位置 `pos_p50` 与 `pos_hot` 阶段中位，用于定位长句尖峰。

## 3. 同主机公平 A/B（交替运行 v0.9.105 真基线与 v0.9.106，三轮中位）

| 输入 | v105 p50/p95/p99 (µs) | v106 p50/p95/p99 (µs) | v105 尾部差 | v106 尾部差 | v105 p99/p50 | v106 p99/p50 |
|---|---|---|---|---|---|---|
| 长句 `qingniyihuierdaoanzhuoshangzhaodao` | 191 / 286 / 347 | 130 / 174 / 196 | 156µs | 66µs | 1.82 | 1.51 |
| `nihao` | 163 / — / 205 | 112 / — / 134 | 42µs | 22µs | 1.26 | 1.20 |
| `a` | 89 / — / 124 | 66 / — / 98 | 35µs | 32µs | 1.39 | 1.48 |
| `s` | 91 / — / 121 | 68 / — / 88 | 30µs | 20µs | 1.33 | 1.29 |

长句阶段拆分（p50，µs）：

| 阶段 | v105 | v106 |
|---|---:|---:|
| engine_char | 77 | 71 |
| snapshot（收集/分层/截断） | 19 | 19 |
| rerank | 86 | 35 |
| 其中 rerank_prefix | 5 | 3 |
| 其中 rerank_score | 70 | 22 |
| 总 p50 | 191 | 130 |

长句 p99：v105 engine≈229 / snapshot 45 / rerank 162µs；v106 engine≈105–109 / snapshot 46 / rerank 71µs。

非引擎占比：
- 长句：v105 `(19+86)/191≈55%` → v106 `(19+35)/130≈41%`；
- `nihao`：v105 约 101/164≈62% → v106 45/112≈40%。

**宿主噪声说明**：测量期间观察到宿主机快慢窗口绝对耗时差约 1.8×（同一 v106 长句曾在快窗口测到 p50/p99=71/118µs）。因此报告只采用同一时间窗口内交替运行的 A/B 三轮中位，不把快窗口数字当作对比结果。

## 4. 验证

- **Rust 单测**：`cargo test --release --offline --lib --tests -j 1` 全部通过（24 passed，0 failed；含新增 SSE2 逐位一致测试）。最终 aarch64 `dot_i8_scalar` 回退条件编译小修后已重跑。
- **Kotlin 单测**：`./gradlew testDebugUnitTest --rerun-tasks --no-daemon --offline` 通过，53 个测试类、311 个测试、0 failed / 0 error / 0 skipped。
- **行为快照**：`eval_snapshots` 三套（`zh_eval`、`zh_eval_reviewed`、`zh_eval_holdout`）当前输出与 v0.9.105 对比，仅 `sj` 行的时间候选随时钟自然变化（12:25 → 15:30），其余逐字节一致；`zh_eval_holdout` 完全一致。
- **Clean Guard**：`python3 scripts/check_clean_guard.py`：145 clean inputs，top1_changed=1，exact_fixes=1（`lin'zi'han` 林子方→林子含），mis_corrections=0，0.0000% ≤ 0.10% PASS。
- **构建**：使用 NDK 30.0.16248370 交叉编译 arm64-v8a 成功；Release/Debug APK 重新打包成功。

## 5. 交付物与校验

| 产物 | 大小 | SHA-256 |
|---|---:|---|
| `Milanime-v0.9.106.apk`（Release） | 77,764,046 B | `adddfb641a0b8ed07af5bf56d821de79ce7fec434b5a46cdda4fa67c63658c79` |
| `Milanime-v0.9.106-debug.apk`（Debug） | 89,015,085 B | `45b6f0c007385bdf29107ba0e8b5eed768563c82dc27d0c90c8ec2061fad9246` |
| `app/src/main/jniLibs/arm64-v8a/libmilanime.so`（strip 前） | 7,742,800 B | `2dffde96bbda0b7b0c78a472a93403cd0e2e9e7edb366d1bf6a9b0ad8f6a719f` |
| APK 内 strip 后 `libmilanime.so` | 7,742,784 B | `e6efe865c46308e51d8df31ac4ccbfba08df12d38e1f32bc71f029a9ca96a7f3` |

- `aapt2 dump badging`：`package com.milanime`，`versionCode=147`，`versionName=0.9.106`，minSdk 26。
- `zipalign -c 4`：Release/Debug 均通过。
- `apksigner verify --print-certs`：Release/Debug 证书 SHA-256 均为 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。
- `scripts/check-privacy.sh`：9 项全部 OK（无权限、仅 arm64-v8a、无网络代码/URL、无震动音效、依赖白名单通过）。
- 预编译库保持不变：`libmilanime_llm.so` SHA-256 `228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`；`libtensorflowlite_jni.so` SHA-256 `ac03d4398fef782eb004438bdf56f3e2cc240d99f00c17e0f6d6910f01e4ab63`。

## 6. 未解决与限制（如实说明）

- **无 Android 真机/模拟器**：Perfetto / FrameTimeline 和 40 候选跨 JNI 序列化成本仍无法实测，本轮所有数字均来自 host `host_bench`，不代表真机端到端延迟。
- `host_bench` 的 `total` 不包含跨 JNI 传参与 Kotlin 侧解析/渲染；JNI 侧是否每键全传 40 个候选、是否改为 16 个 + 按需翻页，仍需真机 profile 或 Kotlin 侧代码审计后决定，本轮未擅自改动协议。
- 长句 `snapshot≈19µs`（v106 总 p50 约 15%）与 `rerank≈35µs`（约 27%）仍有优化空间；长句 p99 尾部差已从 156µs 收窄到 66µs，但未归零。
- `check_clean_guard.py` 中 `lin'zi'han` 的一个 top1 变化为既有词典/模型行为差异，已作为 exact fix 记录；快照仅 `sj` 时间行随当前时刻变化。