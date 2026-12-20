# Milanime v0.9.101（versionCode 142）性能 · 40 候选上限 · 真正累计频率排序报告

日期：2026-12-20（Asia/Shanghai）
基线：v0.9.100 / versionCode 141
本版同时落地三项改动：(1) Rust/JNI 热路径性能优化，同时保留 v0.9.100 工具栏轻量化与全部几何；(2) **每键最多 40 个候选**；(3) **越常用的越靠前**——按 `(编码/上下文, 候选词)` 持久累计选择次数并稳定排序。交付 release/debug APK、测试与评测、宿主/JVM 基准。

## 1. 改动内容

### 1.1 Rust / Android-JNI 热路径性能优化
- `vendor/msime-engine/src/quanpin/dictionary.rs`：新增 `HOT_FUZZY_ARC_CACHE`（模糊规则 → `Arc<Vec<WordItem>>`，按 `&str` 查询不分配 key String）与 `fuzzy_candidates_arc`；`query_into` 写入调用方复用缓冲；`query_exact_into` / `query_exact_projected_impl(..., out: Option<&mut Vec<WordItem>>)` 在 series 命中时直接 `out.clear() + extend_from_slice(cached)`，避免每键克隆整套 `WordItem`；`expanded_initial_cache` 命中按 `row_limit` 只克隆需要的前缀（`cached[..min(len,row_limit)].to_vec()`）。
- `vendor/msime-engine/src/quanpin/series.rs`：新增 `merge_series_by_coverage_borrowed`，`n<=512` 使用栈上 cover 数组稳定插入排序 + `retain_unique_sorted_rows`，消除每键约 15KB 的归并临时缓冲；旧函数保留。
- `vendor/msime-engine/src/quanpin/engine.rs`：新增 `query_into`；`ime/registry.rs` 新增 `query_quanpin_into`；`ime/mod.rs` 的 `refresh_candidates` 增加 `None if SchemeType::Quanpin` 分支，直接复用 `state.candidates` 容量。
- Host `UiSnapshot` 删除 `encoded_candidates` / `write_encoded_at`；JNI 协议改为：快照 `[composing, preedit, prediction, sources("012…"), 干净候选…]`（`total=4+n`），选词结果 `[上屏文本, composing, preedit, prediction, sources, 干净候选…]`（`total=5+n`），新增 `source_digits`。`ImeService.applySnapshot` 改为 `start=offset+4`、`sources=s[offset+3]`，逐候选直接取词面，不再逐候选截取前缀；选词下标与来源映射保持同步。
- **未改动 v0.9.100 工具栏轻量化与几何**：`ToolbarIconTone.kt`、`CandidateBar.kt` 的玻璃圆钮/虚化图标/工具箱/箭头线宽、候选栏布局与命中几何全部保留；本轮 `CandidateBar` 仅调整候选上限注释/委托。键盘布局几何不变。

### 1.2 每键最多 40 个候选
- `rust/src/engine.rs`：`MAX_CANDIDATES = 40`；init 预热与 `expand_single_letter_from_buf` 的 `expand_initial_candidates_limited` 由 160 收为 80（覆盖 40 候选 + 过滤余量）；单字母展开输出最多 40 条去重单字。
- Kotlin：`UiConstants.MAX_CANDIDATES = 40`（`CandidateBar` 委托 `CandidateUi.MAX_CANDIDATES`，`SafeInputView` 取前 40）；单字母展开、整句/词组、展示快照、限流、选词下标映射全部收敛到 40；JNI 数组只传 40 个候选 + 单串来源标签。
- 网格口径：标准展开网格 `ExpandedGridPolicy.COLS == 5`，单测锁定 40 候选 = 8 行；**单字母展开沿用既有的首行 8 槽位（8 列）几何不变**（40 个单字 = 5 行），避免 UI 几何突变；`SingleLetterExpansionV0994Test` 已按“40 条、首行 8 槽、内容超面板才要求可滚动”更新。
- 测试/基准/示例断言同步：`single_letter_expansion_regression`、`host_smoke`、`single_expand_bench`、`eval_snapshots`、`smooth_bench`、`SingleLetterExpansionV0994Test`、`CandidateSpacingTest`、`ExpandedGridPolicyTest`、`ZhProductEvalTest`、`SmoothnessJvmBenchTest`。

### 1.3 真正累计频率排序（“越常用的越靠前”）
- **关闭 vendor Pin 调频**：host 初始化 `FrequencyAdjustmentOptions { mode: Disabled, ... }`，不再把“最近一次选中”钉到首位；后选的 B 不会仅因更近压过选过 3 次的 A。
- **持久计数表**：`msime_user.db` 新增
  `candidate_usage_counts(context TEXT, word TEXT, use_count INTEGER, updated_at INTEGER, PRIMARY KEY(context, word))`，并建 `context` 索引；上下文由预编辑串归一化为纯小写字母（`ni'hao` 与 `nihao` 同一 context；常见纯小写用 `Cow::Borrowed` 零分配）。
- **记录时机**：`select_snapshot_with` 与旧 `select(index)` 在非联想态、学习开启、实际上屏文本==选中词时，对当前 `(context, word)` 计数 +1；`learning=false`（敏感输入）不记录也不重排。
- **排序算法**：`apply_usage_order` 接在 `refresh_snapshot` 与 `push_key_snapshot_with` 的静态/神经重排 `rerank_snapshot_buf`、句模型 `sentence_keyboard_rerank_buf` **之后**；仅在已截好的前 40 候选池内按 **`use_count` 降序 → 原有静态/神经/句模型顺序** 做稳定排序（次数相同保持原相对顺序），使用无分配下标置换同步移动 `candidates`/`sources`；`usage_any_learned == false` 时零分配提前返回。选词展示下标与上屏词一致。
- **覆盖范围**：单字展开/首字母、词组（如 `nihao`）、模糊音（如 `zongguo`）、简拼（如 `zg`）、全拼、换会话/重启后均保持计数与排序；`reset_learning()` 先 drop 引擎（flush 并 join 写线程），再由 vendor `reset_learned_data` 换新空 journal，自动清空 `candidate_usage_counts`，用户配置页“重置学习数据”恢复基线；`LEARNING_EVICTION` 已加入该表（先清 `use_count` 低的旧记录）。
- **持久化不阻塞选词**：初版同步 SQLite 写在 HPFS 上 `select_commit_nihao` p95 达 **5192µs**（基线 55µs），已消除：
  - `init` 一次性把全表载入内存 `usage_cache`（`load_usage_cache`），按键/选词/排序热路径只读写内存、零 SQLite 访问，避免与写线程争锁；
  - 首次选择才懒启动 `milanime-usage-writer` 后台线程，channel 发送 `Upsert{context,word,count,updated_at}`，worker 合并事务批量落盘（`MAX(existing, excluded)` 防读锁漏读回退）；空闲 **250ms**（用户停顿）或积压 **128 条**才 flush，Drop/Shutdown 发送 Shutdown 并 join，保证重启/重置前落盘；
  - 写连接使用 `PRAGMA journal_mode=MEMORY; PRAGMA synchronous=OFF`，消除 HPFS/慢盘上单次 fsync 5–15ms 的长尾（commit 仍 write 到数据库文件，正常进程退出/重建/重启可读；掉电级强持久不在本表语义内）；
  - 表在 worker 首次启动时 `ensure_usage_table` 创建，`init` 不再做 DDL/fsync；建表/事务失败时保留 pending 重试，不丢弃计数。
- **回归测试**：新增 `rust/tests/candidate_usage_frequency_regression.rs`（3 tests）：① A 选 3 次、B 选 1 次，B 后选仍 A 在前；重启保持；重置恢复基线；② 未用词过滤后顺序不变；单字母展开 40 上限且学习字置前；③ 词组/模糊音/简拼/全拼学习、重启、重置、选词展示下标全覆盖。

## 2. 测试与评测

| 项目 | 结果 |
|---|---|
| Rust 全量单测（最终代码） | **10 个测试二进制 / 22 passed / 0 failed / 0 ignored**：unit 8 + `candidate_usage_frequency_regression` 3 + `correction_probe` 3 + `fuzzy_pinyin` 1 + `jianpin_prefix` 1 + `jianpin_sentence` 1 + `prediction_abundance` 1 + `select_display_index` 1 + `sentence_alternatives` 1 + `single_letter_expansion` 2 |
| 新增 Kotlin 锁定测试 | `CandidateCap40ProtocolTest` 2 tests（40 上限 Kotlin/Rust 一致、5 列/单字母 8 槽、JNI 干净词面+来源单串协议帧对齐、无逐候选 substring）；`ExpandedGridPolicyTest` 新增 40 候选/5 列 `rowCount==8`；`SingleLetterExpansionV0994Test` / `CandidateSpacingTest` 更新 |
| Kotlin 全量单测 | **52 个测试类 / 305 tests / 0 failures / 0 errors / 0 skipped**（v0.9.100 为 303 + 新增 2） |
| 全量构建 | `:app:testDebugUnitTest :app:assembleRelease :app:assembleDebug` **BUILD SUCCESSFUL**（2m25s，`work101base/gradle101-full.log`） |
| 中文原始引擎 `eval_baseline`（最终代码复跑） | `eval/eval_report_zh.txt`：**39/45/45**（62 例，Top1/Top5/Top8，与 v0.9.100 一致） |
| 中文产品路径引擎 rerank on/off（最终代码复跑） | `eval/eval_report_engine_on.txt` / `_off.txt`：均 **39/48/48**；ON `loaded=true enabled=true calls=725 scored=5800 reranked=50 positive_margin=210` |
| 中文产品路径 Kotlin 层（快照重生成后复跑 `ZhProductEvalTest`） | 原标签 raw 39/48/48 → product **42/49/49**；人工复核 40/49/50 → **43/50/51**；留出集 20/24/26 → **23/27/29**；与 v0.9.100 完全一致；快照 63/63/41 行 |
| 隐私检查 | `scripts/check-privacy.sh ../Milanime-v0.9.101.apk`：**9 项全部 OK**（零权限、仅 arm64-v8a、无网络/音效/震动/URL 残留、依赖白名单通过） |
| 日志 | `work101base/{gradle101-full,gradle101-jvmbench,gradle101-zheval,rust-test101,build-rust101,privacy101,eval101}.log` |

## 3. 性能基准（宿主与 JVM；非真机）

### 3.1 Host `/tmp`（`eval_perf_v0.9.101_host_tmp.txt` vs v0.9.100）
| 指标 | v0.9.100 | v0.9.101 | 变化 |
|---|---:|---:|---|
| key nihao p50 / p95 | 108 / 127 µs | **93 / 127 µs** | p50 −13.9% |
| key nihao alloc / bytes | 66.7 / 52119 B | **61.4 / 18601 B** | bytes **−64.3%** |
| key zhonggou p50 / p95 | 86 / 155 µs | **78 / 139 µs** | p50 −9.3% |
| key zhonggou alloc / bytes | 110.1 / 45008 B | **105.1 / 14458 B** | bytes **−67.9%** |
| key long p50 / p95 | 127 / 184 µs | **111 / 168 µs** | p50 −12.6% |
| key long alloc / bytes | 118.2 / 60412 B | **111.9 / 21592 B** | bytes **−64.3%** |
| key single_d p50 / p95 / cands | 60 / 67 µs / 80 | **45 / 55 µs / 40** | p50 −25.0%，bytes 31365→9896 (−68.4%) |
| backspace p50 / p95 / bytes | 107 / 157 µs / 56369 B | **90 / 105 µs / 10263 B** | p50 −15.9%，bytes −81.8% |
| burst p50 / p95 / bytes / over8.3ms | 102 / 173 µs / 64006 B / 0 | **99 / 159 µs / 31730 B / 0** | bytes −50.4% |
| select_commit p50 / p95 / p99 / max | 6 / 52 / 61 / 144 µs | **7 / 55 / 73 / 231 µs** | 无 8.3ms 以上回退；bytes 1299→1162 |

### 3.2 Host HPFS（`eval_perf_v0.9.101_host_hpfs.txt` vs `eval_perf_v0.9.100_host_hpfs.txt`）
| 指标 | v0.9.100 | v0.9.101 | 说明 |
|---|---:|---:|---|
| key nihao p50 / p95 / bytes | 229 / 251 µs / 52359 B | **186 / 258 µs / 18791 B** | bytes −64.1% |
| key zhonggou p50 / p95 / bytes | 212 / 292 µs / 45248 B | **167 / 225 µs / 14648 B** | bytes −67.6% |
| key long p50 / p95 / bytes | 240 / 323 µs / 60652 B | **205 / 260 µs / 21782 B** | bytes −64.1% |
| key single_d p50 / p95 / cands | 220 / 241 µs / 80 | **132 / 156 µs / 40** | bytes 31605→10086 (−68.1%) |
| select_commit avg / p50 / p95 / p99 / max / over8.3ms | 16.5 / 7 / 55 / 62 / 229 µs / 0 | **21.6 / 6 / 58 / 93 / 266 µs / 0** | 同步 SQLite 中间版 p95 5192µs/max19093 已消除；与基线同级 |
| backspace p50 / p95 / bytes | 270 / 287 µs / 56609 B | **339 / 359 µs / 10453 B** | bytes −81.5%；HPFS 单次运行波动，over8.3ms 0 |
| burst p50 / p95 / bytes / over8.3ms | 325 / 457 µs / 64246 B / 38 | **249 / 316 µs / 31922 B / 38** | HPFS 共享盘固有偶发长尾（基线同为 38 次），非本版引入 |

### 3.3 生命周期 / 分配（`eval_perf_v0.9.101_lifecycle_tmp.txt`、`eval_perf_v0.9.101_key_alloc_tmp.txt`）
- 初始化：冷启动 212.0ms（基线 203.1ms，同量级）；暖启动 **41.0 / 34.1ms**（基线 178.3 / 195.9ms）；`model_loaded=true`（4.5MiB 句模型），`model_load_us` 4.4–7.7ms。
- 首次按键 `key=n`：cands 40，428–692µs，alloc **125**（基线 257，−51.4%），bytes **19682**（基线 51005，−61.4%）；暖首键 55–71µs / alloc **41** / bytes **9955**（基线 68–69µs / 45 / 31505，bytes −68.4%）。
- 常驻 RSS：42.7–43.2MB（基线 42.9–43.3MB，基本不变）；关闭后 RSS 35.8–36.4MB、after_shutdown_us 571–867µs（基线 651–720µs）。
- `key_alloc_probe`：`key=n` 31,494→**9,971 B**（−68.3%），alloc 46→42；`key=h` 51,488→**5,386 B**（−89.5%），80 候选大 Vec 克隆/排序分配消失。

### 3.4 JVM 层基准（`eval/eval_smoothness_jvm_after.txt`、`eval_perf_v0.9.101_jvm_tmp.txt`、`eval/eval_smoothness_jvm_decode_v099.txt`）
| 指标 | v0.9.100（80 候选） | v0.9.101（40 候选） |
|---|---:|---:|
| 候选过滤/排序 pipeline nihao p50 / p95 / alloc | 61 / 91 µs / 6461 B | **21–23 / 33–39 µs / 3533 B** |
| pipeline zhonggou p50 / p95 / alloc | 12 / 17 µs / 6576 B | **8–10 / 9–13 µs / 3688 B** |
| pipeline long p50 / p95 / alloc | 55 / 68 µs / 6816 B | **26–28 / 31–34 µs / 3888 B** |
| JNI 选词/快照解码 nihao alloc | 80 候选 inline 6480 B | 旧编码串 40 候选 3266 B → **干净词面直取 376 B**（vs 基线 −94.2%） |
| JNI 解码 zhonggou alloc | 80 候选 inline 6456 B | 旧编码串 40 候选 3256 B → **干净词面直取 376 B** |
说明：JVM 基准首行偶有 JIT/GC 长尾（p99 千µs 级），中位数与分配稳定改善；`eval_smoothness_jvm_after.txt` 头部模板仍写 v0.9.98，数据为 v0.9.101。

## 4. 交付物

| 文件 | 大小（字节） | SHA-256 |
|---|---:|---|
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.101.apk`（release） | 77,747,662 | `95a4c8842613cc8b7c7b2fc84a1f2d97720549b744edff2396a8c77c714552ac` |
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.101-debug.apk`（debug） | 81,253,096 | `80d89a8ab5693d00a5565a4778ccd02976b6eedaa9527cc344afec4d2688f935` |
| `/home/user/Doubao/chats/38460722808620290/milanime/eval/eval_report_v0.9.101.md`（本报告） | — | — |

APK 校验：release/debug 均 `versionCode 142` / `versionName 0.9.101`；`aapt2` 仅 `arm64-v8a`；`zipalign -c -v 4` 通过；`apksigner verify` 通过，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`；release/debug 包内 stripped `libmilanime.so` SHA-256 均为 `20d36938ace0601114c72f553b523d2cb7e9598692510297ad04853b93a286d7`（与 `jniLibs/arm64-v8a/libmilanime.so` 未 strip 源码产物 `ffe20fd80a44461d80086c6701ea5b44a71ab1389c62f47e581b52c0b3773513` 对应，Gradle 打包时自动 strip）。

## 5. 已知边界与口径
- **真机数据 BLOCKED**：当前 Linux VM 无 Android 真机/模拟器、无 ADB 设备，未伪造真机帧率/触控/截图数据；全部性能数字来自宿主 host 二进制与 JVM 基准，真机效果需安装 APK 后确认。
- **40 候选与网格**：每键最多 40 已统一到 Rust/Kotlin/JNI/测试；标准 5 列展开网格 40=8 行有单测锁定；单字母展开沿用既有首行 8 槽位几何（40 字=5 行），未改 UI 几何。
- **频率持久化**：计数表与 vendor 学习日志同在 `msime_user.db`；异步写线程在停顿/退出时落盘，正常重启/换会话/重置前可读一致；为消除慢盘 fsync 长尾写连接使用 `MEMORY` 日志+`synchronous=OFF`，不做掉电级强一致保证（计数仍写入数据库文件）。
- **vendor 独立单测**：`vendor/msime-engine` 作为独立 crate 离线跑 `cargo test` 因 dev-dependency `wana_kana` 不在离线缓存而无法解析（`work101base/vendor-tests101.log`）；vendor 改动由 milanime 全量 Rust 测试、中文评测与宿主/JVM 基准实际覆盖。
- **v0.9.100 工具栏**：虚化图标/工具箱/玻璃圆钮与几何保持不变。
