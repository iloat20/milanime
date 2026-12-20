# milanime v0.9.105 vendor 组字去污染与调度噪声拆解报告

- 版本：v0.9.105（versionCode 146），包名 `com.milanime`
- 日期：2026-12-20
- 目标：继续拆解 v0.9.104 之后的剩余延迟，剔除 vendor 热路径里的“每键固定开销”和测量工具自身污染，并把可复现的确定性 CPU 成本与 2 核主机调度噪声分开报告。

## 1. 结论先行

v0.9.104 查到分层不是长句尾延迟主因；v0.9.105 把 vendor 内部拆开后，发现剩余固定开销主要不是 SQLite 解码，而是**每键重复做文件元数据探测、构造空抑制键、解析词典路径与读取环境变量**。这些在无用户词库抑制、无固定位置行的常见路径上完全可省。

本轮改动后，固定 CPU 0、三轮中位：

- 长句总 p50 `281 → 191µs`，p99 `460 → 352µs`；
- 长句 `engine_char` p50 `206 → 77µs`，`vendor[session]` p50 约 `72–76µs`；
- `vendor[mixed]` p50 约 `153–166 → 12µs`；
- `vendor[dict]` p50 约 `114–145 → 39–42µs`；
- 单字母 `a` 总 p50 `160 → 89µs`，`s` `144 → 91µs`，此前明显的 `s` 慢 2 倍现象已收窄到 2µs 以内（p99 仍受调度抖动影响）。

剩余确定性成本中，`rerank`（int8 神经重排，签名随输入变化时真实评分）p50 约 `94µs`，已成为长句 p50 的最大单项；vendor 侧剩余主要是 `refresh` 约 `55µs`（其中请求构建约 `21µs`、查询+解码约 `24–25µs`）。

## 2. vendor 组字：拆出的污染点与修复

### 2.1 固定位置表为 0 行，仍每键整串切分和 stat

`mixed_from` 的 `apply_candidate_positions` 原先约 `28–107µs`，但 `mtmp/msime/user/msime_user.db` 的 `fixed_candidate_positions`/`pinned_candidates` 均为 0 行。开销来自每键构造 position context、切分整串并检查数据库文件戳。

- 新增 `has_any_fixed_rows_cached`：500ms TTL 缓存“表内是否有任何固定行”；
- 同进程 `set/clear` 立即失效共享缓存，写入后下一键生效；
- `apply_candidate_positions` 在没有在线候选且无任何固定行时直接返回；
- 优化后 `positions` 阶段约 `2µs`。

### 2.2 纠错抑制表为空，仍每键两次 metadata stat + 构造抑制键

`refresh` 的 `apply_autocorrect_suppression` 原先约 `54–83µs`。根因是每键 `typo_profile.refresh_if_changed()` 做两次文件元数据 stat，即使抑制表为空也会构造抑制键字符串。

- `PersonalTypoProfile` 新增 `refresh_if_changed_throttled()`（250ms TTL）和 `has_suppressions()`；
- 空表直接返回；公开 `refresh_if_changed()` 保持即时语义以兼容既有外部写入测试；
- 优化后 `suppress` 约 `2µs`。

### 2.3 词典精确查询内还有一次每键 stat（本轮最后的大头）

继续细分发现 `query_exact_projected_impl` 在 `types & TYPO_EDGE_TYPES != 0` 时仍调用即时的 `typo_profile.refresh_if_changed()`。这一处把 `query+decoded` 从约 `24µs` 拖到 `78–128µs`，也解释了 `dict` 在 114–145µs 的固定底噪。

- 改用 `refresh_if_changed_throttled()`；
- 同进程写入仍通过共享 generation 立即让系列缓存失效；
- 优化后 `refresh_profile` 中 `query+decoded≈24–25µs`，`vendor[dict]` p50≈`39–42µs`。

### 2.4 每键解析主词典路径与 `symlink_metadata`

`insert_quick_phrase_candidates` 原先每键调用 `paths.dictionary(MAIN_DICTIONARY)`，内部 `join_current_or_legacy` 每次做 `symlink_metadata`，约 30µs。

- `CandidateQueries` 新增 `main_dictionary: PathBuf`，初始化时解析一次并复用；
- 优化后 `quick_call≈14–15µs`，快捷短语阶段本身约 `2µs`；其中约 9–10µs 是 96 候选克隆，属于 `mixed_pre`。

### 2.5 测量工具自身污染热路径

- 生产热路径每键调用 `std::env::var_os("MILANIME_PROFILE_*")` 做环境探测，即使没开 profiling 也有固定成本；
- `hot.rs` 改为 `OnceLock` 缓存 `profile_mixed()`/`profile_refresh()`；
- `mixed_from`、`update_mixed_candidates`、`queries.mixed` 的 `Instant::now()` 仅在 profile 开启时执行；
- `refresh_profile`、`mixed_pre`、`mixed_profile`、`mixed_stage` 的 eprintln 诊断仅在对应环境变量开启时输出。注意打开 `MILANIME_PROFILE_MIXED=1` 时 eprintln 本身会加约 100µs，因此用于拆阶段，不用于性能结论。

## 3. 主机调度噪声：如何不污染判断

2 核共享主机上，同一输入不同轮次可波动约 100–300µs，单次 max 常见 6–28ms。软件无法消除宿主调度器，本轮采用以下口径把“代码确定成本”和“调度噪声”分开：

1. `taskset -c 0` 固定单核，三轮独立运行取中位；
2. 同时报告 p50 / p95 / p99 与 max，max 单点不参与优化前后比较；
3. 用 `vendor[..]` scope 与 `host_bench` 分层 p50 拆出阶段成本，不用总时间猜瓶颈；
4. profiling 只按阶段采样，不把 eprintln 计时结果当作基准；
5. 需要更强隔离时可在宿主使用 `isolcpus`/`nohz_full` 或实时优先级，但当前 2 核环境不具备调整条件，也未在真机/真内核上验证。

**真机 Perfetto/FrameTimeline 仍 BLOCKED：当前无 Android 真机或模拟器，未伪造真机数据。** 主机结果仅用于判断 Rust 路径确定成本，不代表 Android 端到端 16ms 预算。

## 4. 基准对照（固定 CPU 0，120 轮，三轮中位）

v0.9.104 数据引用上一版报告；v0.9.105 为本轮实测。

| 输入 | 版本 | 总 p50 | 总 p99 | engine_char p50 | snapshot p50 / p99 | rerank p50 |
|---|---|---:|---:|---:|---:|---:|
| `a` | v0.9.104 | 160µs | 237µs | 130µs | 3 / 10µs | 25µs |
| `a` | v0.9.105 | 89µs | 123µs | 37µs | 5 / 15µs | 41µs |
| `s` | v0.9.104 | 144µs | 180µs | 114µs | 4 / 8µs | 25µs |
| `s` | v0.9.105 | 91µs | 139µs | 38µs | 5 / 15µs | 41µs |
| `nihao` | v0.9.104 | 196µs | 363µs | 127µs | 15 / 24µs | 54µs |
| `nihao` | v0.9.105 | 165µs | 226µs | 59µs | 17 / 31µs | 83µs |
| `qingniyihuierdaoanzhuoshangzhaodao`（长句） | v0.9.104 | 281µs | 460µs | 206µs | 16 / 41µs | 62µs |
| `qingniyihuierdaoanzhuoshangzhaodao`（长句） | v0.9.105 | 191µs | 352µs | 77µs | 19 / 44µs | 94µs |

长句三轮实测明细（p50/p99）：

- 第 1 轮：195 / 359µs；第 2 轮：191 / 352µs；第 3 轮：190 / 340µs；max 分别 15.6ms、28.0ms、6.2ms（宿主调度尖峰）。
- 长句 `vendor[session]` p50：76 / 74 / 72µs；`vendor[refresh]` 57 / 55 / 53µs；`vendor[dict]` 42 / 40 / 39µs；`vendor[mixed]` 12 / 12 / 12µs；`vendor[quick]` 2 / 2 / 2µs；`vendor[fuzzy]` 1µs；`vendor[decode]`、`vendor[sql]` 均 0µs。

长句分阶段（prof 日志代表样本）：

| 阶段 | 优化前 | v0.9.105 |
|---|---:|---:|
| `positions` | 28–107µs | ≈2µs |
| `suppress` | 54–83µs | ≈2µs |
| `refresh query+decoded` | 78–128µs | 24–25µs |
| `dict` p50 | 114–145µs | 39–42µs |
| `mixed` p50 | 153–166µs | 12µs |
| `quick` p50 | 41µs | 2µs |
| `vendor[session]` p50 | 183µs（代表运行） | 72–76µs |

注：`refresh_profile` 的 `build≈20–27µs`、`setopts≈1µs`、`suppress≈2µs`、`shuangpin≈1µs`、`preedit≈1µs`；`mixed_pre clone≈9–10µs`、`quick_call≈14–15µs`、`queries≈1µs`、`inline≈1µs`、`positions≈2µs`。开启 profiling 日志会叠加约 100µs，不纳入上表总延迟。

## 5. 语义变化与边界

- `refresh_if_changed_throttled` 的 250ms 节流只影响**跨进程外部写入**对用户日志的可见性；同进程写入通过 invalidate/共享 state 立即生效。公开 `refresh_if_changed()` 仍即时。
- `has_any_fixed_rows_cached` 的 500ms TTL 同样只影响外部进程写入；同进程 set/clear 立即失效。
- 若用户在输入法进程外直接改 SQLite 用户库，纠错抑制/固定位置最多分别延迟 250ms/500ms 才被感知；这不是本次核心输入路径的常见场景，已在代码注释与本报告如实记录。
- 评测快照重生成：仅 `sj` 行内时钟候选随运行时刻变化（12:25→14:31），其余逐字节一致；硬分层与纠错行为未回归。

## 6. 回归验证

| 项目 | 结果 |
|---|---|
| Rust 主 crate 全量测试 | 23 passed，0 failed |
| Kotlin 全量单测（`--rerun-tasks`） | 53 个测试类、311 tests，0 failed / 0 errors / 0 skipped |
| 三套评测快照重生成对比 | 仅 `sj` 行时钟动态，其余逐字节一致 |
| 干净输入误改率门禁 | 145 条，`mis_corrections=0`，`mis_rate=0.0000%` ≤ 0.1%，PASS（1 条 exact fix `lin'zi'han` 林子方→林子含） |
| 真机 Perfetto / FrameTimeline | **BLOCKED**：无 Android 真机/模拟器，未伪造数据 |
| 隐私体检 | 9 项全 OK；零权限、仅 arm64-v8a、无网络/音视频/震动残留 |
| APK 对齐与签名 | Release/Debug 均 `zipalign -c 4` OK；证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`；aapt2 确认 `com.milanime` versionCode 146 / versionName 0.9.105 |
| vendor crate 独立 `cargo test --offline` | 仍无法离线运行：缺少可选包 `wana_kana`，非代码回归；以主 crate 测试为准 |

## 7. 改动文件

- `rust/vendor/msime-engine/src/user_dictionary/positions.rs`：`any_fixed_cache`、`has_any_fixed_rows_cached` 500ms TTL、同进程失效；
- `rust/vendor/msime-engine/src/user_dictionary/typo_profile.rs`：`last_stamp_check`、`refresh_if_changed_throttled` 250ms、`has_suppressions`；
- `rust/vendor/msime-engine/src/ime/mod.rs`：抑制空表快速返回、节流刷新、profile 门控诊断；
- `rust/vendor/msime-engine/src/ime/queries.rs`：缓存 `main_dictionary` 路径、mixed 计时门控；
- `rust/vendor/msime-engine/src/quanpin/dictionary.rs`：精确查询日志刷新改节流版（`query_exact_projected_impl`）；
- `rust/vendor/msime-engine/src/session/candidates.rs`：`apply_candidate_positions` 空表快速返回、mixed 计时门控；
- `rust/vendor/msime-engine/src/hot.rs`：`profile_mixed()`/`profile_refresh()` `OnceLock`；
- `app/build.gradle.kts`：versionCode 146 / versionName 0.9.105；
- `README.md`：补充 v0.9.105 记录。

## 8. 下一步建议

1. 真机固定大核/性能模式复测 FrameTimeline，并把 JNI 往返纳入观测，确认主机测不到的 Kotlin/JNI 成本；
2. 在主机继续拆 `rerank` p50≈94µs（目前已超过 vendor session 成为最大确定性项），评估神经重排增量评分/结果复用而不是关闭功能；
3. 长句 `refresh` p95≈155µs 与 `dict` p95≈135µs 仍高于 p50，下一步以低频 trace 分辨 250ms 周期 stat、resolution cache miss 与宿主抢占的占比，避免凭 p95 单点改算法。

## 9. v0.9.105 产物

- Release APK：`Milanime-v0.9.105.apk`，77,764,046 B，SHA-256 `5e7cab28a46aef12187b939cf53b381375d3a881a88fb91876fe6363b4b076ca`
- Debug APK：`Milanime-v0.9.105-debug.apk`，81,269,476 B，SHA-256 `da529d333cb021a9793491734e19340bb09be6fad7befd3098e08503b2d80550`
- jniLibs `libmilanime.so`：SHA-256 `3dbcebda5132496361c6b62625bbbd7c6c16b48ceb4aa5101d730c4b5424ee84`；APK 内 strip 后 7,739,936 B，SHA-256 `a9e5ca61f21a472b10bea9a6d3045eb1fec4760a40cb9a32cf06f61c5c3a7f08`
- `libmilanime_llm.so`：SHA-256 `228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`（与历史一致）
- `libtensorflowlite_jni.so`：SHA-256 `ac03d4398fef782eb004438bdf56f3e2cc240d99f00c17e0f6d6910f01e4ab63`（与历史一致）