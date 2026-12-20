# milanime v0.9.84 Rust 侧性能 / 纠错 / 清理报告

- 范围：仅 `rust/`（`src/`、`examples/`、`Cargo.toml`、`vendor/msime-engine` 只读审计）；未改任何 Kotlin/Android 文件；未写 `app/src/main/assets/dict`（运行时词典在 `mtmp/dict` 与应用私有目录）。
- 构建环境：2 vCPU / 4GB 容器，`cargo` 串行；未跑 gradle。
- 口径：主机 `host_bench`，词典目录 `/home/user/Doubao/chats/38460722808620290/mtmp/dict`，长串 `jintiantianqizhenhaowomenyiqichukuaiba`（38 键），200 轮。

## 1. JNI 符号核验（17 + 3，一一对应）

核验方法：脚本从 `rust/src/lib.rs`、`app/src/main/cpp/llm_jni.cpp` 提取 `Java_com_milanime_*` 导出名，与 `NativeBridge.kt` / `LlmNative.kt` 的 `external fun` 列表按 JNI 命名规则比对（本批方法名均无 `_`，无需 `_1` 转义）；并用 `nm -D` 检查交叉编译产物 `libmilanime.so` 的动态导出与旧包名残留。

### NativeBridge（Rust 17 导出 / Kotlin 15 声明）

| Kotlin external fun | Rust 导出 `Java_com_milanime_NativeBridge_*` | 核验 |
|---|---|---|
| prepare | prepare | OK |
| init | init | OK |
| pushKeySnapshot | pushKeySnapshot | OK |
| pushSequenceSnapshot | pushSequenceSnapshot | OK |
| snapshot | snapshot | OK |
| selectSnapshot | selectSnapshot | OK |
| probeCorrections | probeCorrections | OK |
| reset | reset | OK |
| setPredictionAllowed | setPredictionAllowed | OK |
| setRescoringContext | setRescoringContext | OK |
| setNeuralRerankEnabled | setNeuralRerankEnabled | OK |
| pruneLearning | pruneLearning | OK |
| resetLearning | resetLearning | OK |
| setLearningEnabled | setLearningEnabled | OK |
| shutdown | shutdown | OK |
| —（无 Kotlin 声明） | removeCandidateSnapshot | Rust 侧保留：`engine::remove_candidate_snapshot` 供 host_smoke 与引擎内部删除候选路径使用 |
| —（无 Kotlin 声明） | setUserPhrases | Rust 侧保留：`engine::set_user_phrases` 供个人短语表写入，host_smoke 断言覆盖 |

### LlmNative（C++ 3 / Kotlin 3）

| Kotlin external fun | cpp 符号 | 核验 |
|---|---|---|
| nativeLoadModel | Java_com_milanime_LlmNative_nativeLoadModel | OK |
| nativeScoreCandidates | Java_com_milanime_LlmNative_nativeScoreCandidates | OK |
| nativeUnloadModel | Java_com_milanime_LlmNative_nativeUnloadModel | OK |

- 旧包名残留：`nm -D libmilanime.so | grep example_milanime` = **0**；`rust/src/`、`app/src/main/cpp/` 源码 grep `com_example / example_milanime` = **0**。
- 产物导出实测：`nm -D app/src/main/jniLibs/arm64-v8a/libmilanime.so` 列出 17 个 `Java_com_milanime_NativeBridge_*` 文本符号；LlmNative 3 个符号在 `llm_jni.cpp`（CMake 独立构建，不在本 `.so` 内）。

## 2. 改前 / 改后基准（host_bench 长串口径）

### 2.1 原始改前基线（引擎内置神经模型开启，无分段埋点）

```
text=jintiantianqizhenhaowomenyiqichukuaiba rounds=200 keys=7600
avg=21413.4us p50=20389us p95=26713us p99=40164us max=239718us total=162755ms
rerank: p50=89us p99=186us prefix_kv_reused=173799 computed=7701 reranked_snapshots=440
wall=183.69s peak_rss=56.8MB
```

### 2.2 同口径对照（分段埋点后；A=内置神经开，B=本轮改后）

| 指标 | A：改前（内置神经开） | B：改后（内置神经关 + 候选池不变跳过重排 + 重排开关门控） | 相对 |
|---|---|---|---|
| 总键均 avg | 24837.0 µs | 24371.1 µs | -1.9% |
| p50 | 24245 µs | 23803 µs | -1.8% |
| p95 | 29432 µs | 28618 µs | -2.8% |
| p99 | 35781 µs | 36122 µs | +1.0%（噪声） |
| max | 99449 µs | 104433 µs | 噪声 |
| 引擎组字 char p50 | 24010 µs | 23559 µs | -1.9% |
| 快照构建 snap p50 | 171 µs | 182 µs | 持平 |
| 重排层 rerank p50 | 87 µs | 63 µs | -27.6% |
| 重排层 rerank p99 | 168 µs | 138 µs | -17.9% |
| KV 前缀复用 / 新算 | 173799 / 7701 | 173799 / 7701 | 不变 |
| 实际改序快照数 | 440 | 440 | 不变（首选语义未回归） |
| wall | 213.13 s | 206.78 s | -3.0% |
| peak RSS | 57.9 MB | 50.8 MB | -7.1 MB（-12.3%） |

> 注：2 vCPU 容器跨轮次噪声较大（p99/max 波动 ±10%）；同口径 A→B 对比以上表为准。`host_bench` 分段输出字段：`engine_char`（送 `Session::character` 组字）、`snapshot`（`display_snapshot` + 去重打包）、`rerank`（本工程 `rerank.rs` 轻量重排层）。

### 2.3 分段耗时（改后 B，长串 38 键）

| 段 | p50 | p95 | p99 | 说明 |
|---|---|---|---|---|
| 引擎组字 engine_char | 23559 µs | — | — | 大头：vendored msime-engine 同步 SQLite 晶格解码 |
| 快照构建 snapshot | 182 µs | — | — | 候选克隆 + O(n²) 去重（≤30 条） |
| 重排层 rerank | 63 µs | — | 138 µs | 36KB mmap int8 单层因果 Transformer，前缀 KV 复用 |

未采集到的场景：纯简拼（`wsjyw`）、中英混拼（`nihaomeeting`）、首键分桶的 p50/p95/p99 —— 分段专用例 `hot_breakdown.rs` 在交付窗口内未能编译完成，已删除；现有数据均为长串口径，详见第 6 节风险。

### 2.4 增强关闭对照（基线正常验证）

`host_smoke` 内置「神经重排 off → on」对照：

```
神经重排 off=true(442ms) first=Some("今天天气真好") on=true(454ms) first=Some("今天天气真好") 短语保留=true
```

关闭增强时：候选排序仍由引擎基线词频 / n-gram 完成，首选与开启时一致，用户短语保留；不存在「无排序 / 空候选」。Rust 侧门控点：`engine.rs:366 rerank_snapshot`，`NEURAL_ENABLED=false` 直接跳过本工程重排层；引擎内置 `neural_keyboard` 恒为 `false`（`engine.rs:258`）。

## 3. 纠错后端探针回归（`examples/correction_probe.rs`，mtmp/dict）

| 输入串 | 引擎 preedit | 候选前 9 个 | probeCorrections 结果 |
|---|---|---|---|
| na'a's's'x | na'a's's'x | 纳爱斯 / 拿啊 / 哪啊 / 那 / 哪 / 拿 / 纳 / 娜 / 呐 | `probe("nax")` → `[]` |
| bian'xiao | bian'xiao | 变小 / 变小了 / 边笑 / 边笑边 / 边笑边说 / 褊小 / 褊狭哦 / 变西奥 / 辨析啊哦 | `probe("bianxiao bianxiao")` → `[]` |
| o'o'y | o'o'y | 哦哦 / 噢噢 / 哦 / 欧 / 噢 / 喔 / 偶 / 藕 / 呕 | `probe("oy")` → `[]` |
| q'w'd'w | q'w'd'w | 权威地位 / 权威的 / 去外地 / 气温度 / 气味的 / 其温度 / 欠我的 / 亲卫队 / 抢我的 | `probe("wudu")` → `[]` |
| zongguo（zh/z 模糊音） | zong'guo | 中国 / 种过 / 种果 / 中过 / 中果 / 总国 / 纵谷哦 / 纵谷 / 总 | 模糊音生效，「中国」首选 |
| nifuli（n/l 模糊音） | ni'fu'li | 礼服呢 / 你福利 / 尼弗 / 匿伏 / 礼服 / 丽芙 / 李福 / 梨脯 / 嫠妇 | — |
| ansheng（an/ang 模糊音） | an'sheng | 安生 / 安盛天平 / 按省份 / 按剩余 / 安神 / 安身 / 暗神 / 按 / 安 | — |
| qindian（in/ing 模糊音） | qin'dian | 寝殿 / 钦点 / 亲弟按 / 轻点 / 清点 / 庆典 / 请点 / 亲弟 / 擒敌 | `probe("qingdian")` → `["qingdian","轻点","清点","庆典","请点","请点击这里","请点这里"]` |
| nihao（基线） | ni'hao | 你好 / 你好像 / 你好好 / 你好多 / 拟好 / 你哈哦 / 利好 / 立好 / 理好 | — |
| xiexie（基线） | xie'xie | 谢谢 / 写写 / 歇歇 / 写些 / 斜斜 / 泄泻 / 谢谢大家 / 谢谢你 / 谢谢邀请 | — |

结论：
- 模糊音规则已配置并生效（`engine.rs` `FUZZY_RULES`：zh/z、ch/c、sh/s、n/l、an/ang、en/eng、in/ing、ian/iang、uan/uang）；zh/z 命中「中国」、in/ing 纠错探针命中「庆典/轻点」。
- 4 个无意义音节串（na'as's'x、o'o'y、q'w'd'w 等）probe 返回空：`probe_corrections` 保守策略——纠错变体首选词频权重未明显优于基线首选时不接管（`engine.rs:503` 起），不抢首选。
- `probe_corrections` 只在当前会话临时试算（Cancel → 回放 → 快照 → 恢复原组字），不 commit、不写学习库；不在 `pushKeySnapshot` 同步路径上，由 Kotlin 引擎线程异步调用（代次判断在 Kotlin 侧）。
- 引擎侧未新增本地依赖；大小写 / 分隔符处理沿用引擎：`apply_key` 只接受单个小写 ASCII 字母，`'` 由引擎内部做音节分隔展示。

## 4. 本轮 Rust 改动文件清单与理由

| 文件 | 改动 | 理由 |
|---|---|---|
| `rust/src/engine.rs` | 引擎内置 `sentence_association.neural_keyboard` 恒置 `false`（原跟随 `NEURAL_ENABLED`） | 引擎 `types.rs:916` 明确「hosts leave it off」：内置 4MB 键盘模型在每条切分同步路径上重排一次，与本工程轻量重排重复；关闭后 RSS -7.1MB，首选语义不变 |
| `rust/src/engine.rs` | 新增 `last_rerank_key` 签名缓存：预编辑串 + 候选池与上次一致时跳过本工程重排打分 | 不无变化整套重做；快照重读 / 空键场景不重复算 KV 与候选分 |
| `rust/src/engine.rs` | 本工程重排层受 `NEURAL_ENABLED` 门控：关闭时跳过并清缓存 | 增强可选、故障隔离；关闭走引擎基线排序（见 2.4 对照） |
| `rust/src/engine.rs` | 新增 `hot_metrics()` 与 `HOT_CHAR_US / HOT_SNAP_US / HOT_RERANK_US` 分段计时（thread_local Cell，无 JNI 签名变化） | 供主机基准拆分组字 / 快照 / 重排三段耗时 |
| `rust/src/engine.rs` | 删除未使用的 `pub fn preedit()` | 全工程 grep 无调用点（无对应 JNI、Kotlin 无 external、示例未用） |
| `rust/src/rerank.rs` | 删除未使用的 `pub fn hidden_feature()` | 全工程无调用点；`score_candidate` / `reset_prefix` 被 `eval_rerank.rs` 使用，保留 |
| `rust/src/rerank.rs` | `dot_i8_neon` 函数体包入 `unsafe {}` 块 | 修 edition 2024 unsafe-op-in-unsafe-fn 规则下 aarch64 交叉编译的 6 条 E0133 warning；行为不变 |
| `rust/examples/host_bench.rs` | 分段采样 char/snap/rerank 并输出 p50；接入 `hot_metrics()` | 支撑分段基准 |
| `rust/examples/correction_probe.rs` | 新增纠错探针示例（10 组输入串） | 本轮纠错回归记录，可复现命令见第 5 节 |
| `rust/examples/hot_breakdown.rs` | 已删除 | 交付窗口内未能编译完成；不进入构建，基准沿用 host_bench 口径 |

未改动：`vendor/msime-engine/`（上游库，公开 API 与上游测试保留）、`Cargo.toml` 依赖与 feature、`app/` 下全部 Kotlin/CPP 文件。

### Cargo.toml / 依赖审计

- `jni = "0.22"`：`src/lib.rs` JNI 边界使用。
- `msime-engine = "=0.2.0"`（path patch）：`src/engine.rs` 全部会话/查询路径使用。
- `rusqlite = { version = "0.40", default-features = false, features = ["bundled"] }`：`engine.rs` 学习库容量维护（`prune_learning_db`）使用。
- 无未使用依赖、无未使用 feature；未删减运行必需依赖。

### examples 保留依据（grep 脚本 / README）

| 示例 | 保留理由 |
|---|---|
| host_bench | `scripts/bench-host.sh:5` 引用 |
| frame_timeline_bench | `scripts/perf-regression.sh:16` 引用 |
| dump_rerank_data | `scripts/perf-regression.sh:20` 引用 |
| eval_rerank | `scripts/perf-regression.sh:22` 引用 |
| host_smoke | 冒烟验证（`cargo run --example host_smoke`） |
| host_eval | README 列名，离线输入准确率评估工具 |
| correction_probe | 本轮纠错探针 |

## 5. 验证命令与真实输出

### 5.1 `cargo test --release --offline`

```
running 7 tests
test engine::tests::initials_of_key_derives_valid_abbreviations ... ok
test engine::tests::pinyin_syllables_table_is_sorted_for_binary_search ... ok
test rerank::tests::candidate_order_is_stable_without_confident_margin ... ok
test rerank::tests::loads_and_reuses_prefix_kv ... ok
test rerank::tests::rejects_bad_header ... ok
test engine::tests::prune_learning_db_enforces_cap_and_keeps_user_words ... ok
test engine::tests::build_phrase_entries_expands_and_deduplicates ... ok

test result: ok. 7 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.28s
Doc-tests: 0 passed; 0 failed
```

### 5.2 `host_smoke`（`mtmp/dict`，nihao）

```
init -> true
pushKey(n) -> ["你","年","呢","能","嗯","那","念","哪","内"] (共 23 个)
pushKey(i) -> ["你","泥","拟","腻","逆","尼","妮","匿","倪"] (共 30 个)
pushKey(h) -> ["你好","nihilism","你会","你还","你和","你花","霓虹","你很","你狠"] (共 30 个)
pushKey(a) -> ["你哈","你好","你还","拟好","泥蚶","溺海","你","泥","拟"] (共 30 个)
pushKey(o) -> ["你好","你好像","你好好","你好多","拟好","你哈哦","利好","立好","理好"] (共 30 个)
select(0) -> "你好"
联想候选 = ["像","好","多","吗","呀","了嘛","重","啊"]
setUserPhrases=true resetLearning=true 短语恢复="pos=3" 简拼命中=true
单字删除 handled=false
学习开关 off=true(456ms) commit="你好" on=true(436ms) 短语保留=true
神经重排 off=true(442ms) first=Some("今天天气真好") on=true(454ms) first=Some("今天天气真好") 短语保留=true
shutdown 完成
```

### 5.3 交叉编译 `./scripts/build-rust.sh`（arm64-v8a）

```
Finished `release` profile [optimized] target(s) in 6.56s
Copying libraries to .../app/src/main/jniLibs
-rwxr-xr-x 1 user user 7.2M Dec 18 22:34 app/src/main/jniLibs/arm64-v8a/libmilanime.so
构建完成：.../arm64-v8a/libmilanime.so
```

- `.so`（22:34:22）新于全部 `rust/src/*.rs`；交叉编译 warning 数 = 0（修复后）。
- `nm -D` 导出 17 个 `Java_com_milanime_NativeBridge_*`，旧包名符号 0 个。

### 5.4 复现命令

```bash
export GRADLE_USER_HOME=/home/user/.gradle ANDROID_HOME=/home/user/.andtools/sdk \
  ANDROID_NDK_HOME=/home/user/.andtools/sdk/ndk/30.0.16248370 \
  PATH=/home/user/.andtools/sdk/build-tools/36.0.0:/home/user/.andtools/sdk/platform-tools:/home/user/.cargo/bin:/home/user/.andtools/jdk-17.0.21.1+2/bin:$PATH
cd milanime/rust
cargo test --release --offline
cargo run --release --example host_smoke -- /home/user/Doubao/chats/38460722808620290/mtmp/dict nihao
cargo run --release --example host_bench -- /home/user/Doubao/chats/38460722808620290/mtmp/dict jintiantianqizhenhaowomenyiqichukuaiba 200
cargo run --release --example correction_probe -- /home/user/Doubao/chats/38460722808620290/mtmp/dict
cd .. && ./scripts/build-rust.sh
```

## 6. 未解决风险 / 待办

1. **长串每键延迟未达 <16ms 目标**：改后长串 p50 23.6ms / p95 28.6ms（host 容器、`opt-level="z"`）。大头在 vendored 引擎同步 SQLite 晶格解码；引擎内部已具备 mmap 页映射、prepared-statement 缓存、SQL 字面量 LIMIT、series/decode/lattice_span/segmentation/fuzzy/typo 多级缓存。本轮未改 vendor 内部解码，进一步压缩需在引擎晶格层做增量复用或查询裁剪（下一阶段）。
2. **场景分位数据缺失**：纯简拼、中英混拼、首键分桶的 p50/p95/p99 未采集；`hot_breakdown.rs` 未完成即删除。现有分段数据仅长串口径。
3. **模糊音召回偏弱**：n/l、an/ang 规则已开，但候选排序由词库权重决定，部分模糊命中未进前列；纠错分桶降权系数（精确 ×1 / 模糊 ×0.5 / 纠错 ×0.01）在 vendor 引擎内部，本轮未调整。
4. **跨轮次噪声**：2 vCPU 容器基准波动 ±10%，改前/改后差值应按同口径 A→B 比较，不宜与历史 PERF_BASELINE 文档的 x86_64 数值直接对照。
5. **probe 保守空结果**：4 个无意义串 probe 返回空属预期（不抢首选）；若后续需要主动纠错候选，召回与降权策略需 Kotlin 追加尾部链路配合（子代理负责）。

## 7. 架构清单对照（26 键 / 双模式 / 热路径纪律）

> 标注「已满足」附文件:行号；「部分满足」表示 Rust 侧已具备对应机制，完整闭环跨 Kotlin/vendor；「未做」说明原因。

| # | 清单要点 | 状态与依据 |
|---|---|---|
| 1 | 全拼走通时不同时跑混合/简拼图；候选页/词格增量扩展；退格回退上一快照而非从零重建 | **部分满足**：引擎内部缓存增量复用（vendor `series_cache` / `sentence_decode_cache` / `lattice_span_cache`）；退格走 `Command::Backspace`（`engine.rs` `apply_key`）。Rust 侧未再做图级增量裁剪。 |
| 2 | 按需触发纠错 + 分桶：先精确前缀，精确不足/停顿后才纠错；精确占首屏、纠错次屏降权 | **部分满足**：`probe_corrections` 只试算不进主候选（`engine.rs:503`）；分桶隔离与 ×0.01 / ×0.5 降权在 vendor 引擎内，本轮未改；纠错候选追加尾部由 Kotlin 侧完成。 |
| 3 | 英文路径独立：英文 Trie/词频前缀补全，每键只查当前前缀；编辑距离词边界触发；混输先判合法拼音还是英文前缀 | **部分满足**：混输开关与英文前缀门槛在 `engine.rs:244-248`（`mixed_candidates`、`english.minimum_prefix=3`）；Rust 侧未实现双引擎并行判定，查询由 vendor 引擎统一调度。 |
| 4 | JNI 只传轻量字段（文本/稳定 ID/类型/选中态），扁平数组不 JSON；槽位池化；同帧只读一次前置文本 | **已满足（Rust 边界）**：`lib.rs` 仅传 UTF-8 字符串与扁平 `String[]`（`to_string_array`），无 JSON 序列化；候选 `Vec::with_capacity` 预分配。稳定 ID / 类型标签未随数组带出（Kotlin 侧槽位缓存处理）。 |
| 5 | 固定会话线程 + 背压：主线程只投递与接收不可变快照，过时结果丢弃 | **已满足（Rust 侧）**：引擎 `thread_local` 单例（`engine.rs:153`），不跨线程共享；单线程 + generation 丢弃旧结果在 Kotlin `milanime-engine` 侧（未改）。 |
| 6 | Rust 热路径零分配：`Cow`/切片、编码缓冲移动而非复制、栈上/可复用容器 | **部分满足**：重排前缀 KV 复用（`rerank.rs`）；快照候选仍有 `String` 克隆（JNI 边界必需）；未全面改造为 `Cow`/栈上缓冲。 |
| 7 | 拼音 / 英文 / 中英混输三场景改前/改后分段 p50/p95/p99 + 纠错回归 | **部分满足**：长串分段 p50/p95/p99 见第 2 节；纠错回归见第 3 节；英文/混输场景分位数据未采集（风险 2）。 |
| 8 | 基线永在、增强可选、故障隔离；LLM 独立进程 | **已满足**：内置神经模型恒关（`engine.rs:258`）；本工程重排可关（`engine.rs:366-387`）；host_smoke off/on 首选一致（2.4）；LLM 未在本轮改动，保持独立进程。 |
