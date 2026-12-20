# Milanime v0.9.99（versionCode 140）应用性能专项报告

> **结论先行（严格口径）**：本轮把 v0.9.98 报告指出的最大剩余瓶颈——`display_snapshot`/`UiSnapshot` 整份复制、每键 699–788 次分配、首字母展开克隆数千行、首次输入冷启动——做了可复现的结构性优化，**但没有实现“整体应用性能 100 倍”**，也不把局部倍数包装成整体结论。
> 真实收益（同环境 `/tmp` 本地盘，host/JVM，非真机）：
> - 每键分配 **6.7x–15.9x**（`key_nihao` 729→66.7、`key_zhonggou` 765.4→110.1、`key_long` 788.4→118.2、`key_single_d` 699→44 alloc/op）；每键新分配字节 **1.67x–14.96x**。
> - 单字母 `key_single_d` 延迟 p50 **288→60µs（4.80x）**、bytes **469,932→31,419（14.96x）**（不再为一屏 80 字展开/克隆数千行）。
> - 冷启动后首次按键 `n`：**14,661→458µs（32.0x）**、分配 **94,133→257（366x）**、bytes **8.42MB→51KB（164.6x）**；代价是 init 阶段同步预热（median init 249.7→261.6ms，init RSS 33.4→40.2MB）。
> - 长驻峰值 RSS（`smooth_bench` 同 workload）：**86,196→81,124KB（-5.9%）**；resident RSS（lifecycle 20 轮）：n 43,900→42,992KB（-2.1%）。
> - JNI 字符串数组的 Kotlin 解码每个快照少分配 **1,920–1,922B（-22.9%）**；Rust 侧候选词面 + JNI 预编码串复用 String 缓冲，稳态不再每候选分配 encode String。
> - **仍未达 100x 的项**：按键 p50 仅 1.31x–4.80x；快速连打 p99 1.06x；选词上屏 p50 5→7µs（噪声内，无退化）；整体“应用性能”不声称 100x。
> - **无真机/adb/KVM**：Android 主线程 jank、FrameTimeline、Compose/Canvas/候选栏布局动画、JNI 实测拷贝耗时、PSS、功耗全部 **BLOCKED**，本报告不含任何伪造真机数据。

## 1. 指标定义、环境与基线资产

关键路径：`init/模型加载 → 首次按键（字典/SQLite/缓存冷启动）→ 每键候选生成 → display_snapshot/UiSnapshot → JNI 数组 ← Kotlin 解码/过滤/排序/候选栏 → 选词/联想`。

| 维度 | 指标 | 工具/口径 | 边界 |
|---|---|---|---|
| 引擎初始化 | init_ms、model_load_us、init alloc/bytes/RSS | `perf_lifecycle`（Rust host） | 无 Android Application/ContentProvider 冷启动 |
| 首次输入准备 | init 后首键（n/a）延迟、分配、bytes、RSS；reset 后暖首键 | `perf_lifecycle` | 无真实输入法进程启动/Binder |
| 每键延迟/分配 | `smooth_bench`：p50/p95/p99/max、>8.3ms/>16.6ms 次数、alloc/bytes per op | 计数 GlobalAlloc，Rust release，fresh `/tmp` 字典目录，rounds=40 | host x86_64，非 arm64 真机 |
| 单字母展开 | `key_single_d`（80 单候选） | 同上 | 不测候选栏布局 |
| 快速连打/退格 | `burst_type_backspace`（40 键+10 退格×40 轮，2120 keys） | 同上 | 不测触摸/事件队列 |
| 选词上屏 | `select_commit_nihao`（选展示 0 + 返回提交文本+选后快照） | 同上 | 不测 InputConnection commit |
| JVM 候选管线/摘要/解码 | p50/p95/p99/max、alloc bytes/op | `SmoothnessJvmBenchTest`（JVM unit test） | 无 Android View/Canvas/Compose |
| 常驻内存 | `/proc/self/status VmRSS/VmHWM`；`smooth_bench` maxrss | lifecycle + Python resource | 非 Android PSS/Dalvik heap |
| APK 体积 | release/debug 字节数、sha256、`.so` | 构建产物 + unzip/aapt2 | — |

### 1.1 文件系统边界（保留 HPFS 对照）
- `/home/user` 为 `hpvs_fs` 共享盘，冷页/SQLite fsync 抖动会把 p99 放大到 10–30ms；所有**最终**性能数字使用 `/tmp` 本地盘 fresh 字典副本；同时保留 HPFS 运行对照，证明 FS 抖动不是算法回归。
- 基线（v0.9.98）资产：
  - `eval/eval_perf_v0.9.98_host_tmp.txt`（final `/tmp`，3 次重复中稳定一次：`key_nihao` p50 143µs/729 alloc/114,636B；`key_zhonggou` 127µs/765.4/161,787B；`key_long` 168µs/788.4/100,754B；`key_single_d` 288µs/699/469,932B；`burst` p50 157/p99 654/869 alloc/91,384B；`select` p50 5/p99 80/83 alloc/2,288B）。
  - `eval/eval_perf_v0.9.98_host_hpfs.txt`（HPFS 基线：burst p99 10,071µs、over_8.3ms=38、over_16.6ms=1）。
  - `eval/eval_perf_v0.9.98_lifecycle_tmp.txt`（3 次 n/a：init median 249.7/235.9ms，init RSS 33,416/33,232KB，首键 n 14,661µs/94,133 alloc/8.42MB，暖首键 227µs/700 alloc，resident RSS 43,900/44,076KB）。
  - `eval/eval_smoothness_jvm_before.txt`（JVM 完整管线 p50 69/16/62µs，alloc 6,456/6,576/6,816B；v0.9.98 `SnapshotDigest` 跳过 p50 4/2/3µs、alloc 10/0/0B 见 v0.9.98 报告）。
  - v0.9.98 APK：release 77,698,506B sha256 `6de0769a…5481c`；debug 81,203,936B；`.so` stripped 7,673,832B。
- 基线可执行文件/源码备份保存在 `work99base/`（`smooth_bench`、`perf_lifecycle98`、`src/`）。

## 2. 本轮结构性优化（语义/排序不变）

1. **借用式展示快照，消除 `display_snapshot()` 整份 clone**（`rust/vendor/msime-engine/src/session/mod.rs`、`rust/src/engine.rs`）
   - 新增 `Session::display_candidates_borrowed()` / `display_preedit_borrowed()`（Cow，复用 `pinyin_segmentation_with_cases`）/ `display_candidate_word()`（仅英文大写候选按原规则临时复制改大小写）。
   - `snapshot_of_into` 普通全拼/联想路径直接遍历 vendor 内部候选切片：不再复制 `Vec<WordItem>`、`candidate_sources`、`candidate_annotations`、`candidate_answers_key`、preedit/segmentation 等整份 `SessionSnapshot` 字符串/Vec；九键网格保留原 `display_snapshot` 兼容路径。
2. **`UiSnapshot` 字符串/编码缓冲跨键复用 + 扁平去重表**
   - 候选词面 `Vec<String>` 不再每键 `clear()` 丢弃 String 缓冲，而是 `write_string_at` 覆写已有 String（`truncate` 尾部）；新增私有 `encoded_candidates: Vec<String>` 同步写入 `\u0001<来源数字><词面>`，供 JNI 直接借用。
   - `seen_buckets` 从 `HashMap<u64, Vec<usize>>`（每键每个候选分配一个 Vec）改为固定 256 槽开放寻址 `CandidateDedup`（1KB，跨键复用，零每键分配）；去重顺序、哈希判等、80 上限不变。
   - `classify_candidate` 删除每整句候选的 `raw_letters: Vec<u8>` 分配，改为流式计数/元音判断。
   - `resolve_display_index` 直接借用展示词面查询 `raw_candidate_index`，不再 clone 选中 String。
3. **首字母展开按显示上限限流（host-only 新入口，vendor 默认全量语义保留）**
   - 新增 `expand_initial_candidates_limited(row_limit)` 链路（quanpin dictionary/engine → ime/registry → session input/mod），宿主传入 **160**（80 展示 + 去重/过滤余量）；原 `expand_initial_candidates()` 仍用 `UNLIMITED_ROWS`，vendor 公开语义不变。
   - `key_single_d` 不再把 `d` 的数千单字全部展开并多处 clone：延迟 288→60µs、分配 699→44、bytes 470KB→31KB；`single_letter_expansion_regression` 仍验证 d/s/n/a 均 80 唯一候选且前缀顺序保持。
4. **首次输入准备前移到 init（后台初始化线程）**
   - `engine::init` 在 `Session::new`/个人 ngram 预热后，执行一次 `character('n') → expand_initial_candidates_limited(160) → Command::Cancel`，会话保持空态、不写入学习数据、不提交、不改变排序；把首键冷启动（约 15ms/8.4MB 分配）移出首次输入。
   - 开关：`MILANIME_NO_FIRST_KEY_PREWARM=1` 可回滚；代价：init alloc +80,208（71,270→151,478）、init RSS +6.8MB、init 时间 median +~12–50ms（噪声较大，见 §4），稳态 RSS 反而下降。
5. **JNI 侧减少 Rust 分配 + Kotlin 解码零对象**
   - JNI `snapshot_to_array`（`rust/src/lib.rs`）直接读取 `snap.encoded_candidate(i)`，不再每候选调用 `encode_candidate()` 分配临时 String；Java `String[]` 协议、顺序、`\u0001<来源>` 格式完全不变。
   - `ImeService.applySnapshot` 内联解析 `\u0001<来源数字><词面>`，不再每候选调用 `CandidateSources.decode()` 分配 `Decoded` 对象（`substring` 仍保留）；`CandidateSources.decode()` 保留供其他代码/测试兼容。
6. **保留 v0.9.98 既有优化**：快照 `snapshot_valid` 缓存、`PersonalNgramStore` 内存缓存/只读连接/init 预热、异步联想预取与 `Command::Cancel` 清理 pending、`SnapshotDigest` 重复 apply 跳过、32ms/96ms 联想回填、4.5MiB 句模型与神经重排默认开启等全部保留。

## 3. Host/Rust 基准前后（`/tmp` 本地盘，fresh 字典，rounds=40）

数据文件：`eval/eval_perf_v0.9.98_host_tmp.txt` → `eval/eval_perf_v0.9.99_host_tmp.txt`（3 次重复 p50 稳定：`key_nihao` 108–110µs、`key_single_d` 60µs）。

| 场景 | p50 µs（前→后，倍数） | p99 µs（前→后） | max µs（前→后） | alloc/op（前→后，倍数） | bytes/op（前→后，倍数） |
|---|---:|---:|---:|---:|---:|
| `key_nihao`（5 键均） | 143→109（1.31x） | 202→131（1.54x） | 202→141 | 729→66.7（**10.93x**） | 114,636→52,173（2.20x） |
| `key_zhonggou`（9 键均） | 127→86（1.48x） | 474→157（3.02x） | 520→165 | 765.4→110.1（**6.95x**） | 161,787→45,062（3.59x） |
| `key_long`（40 字母） | 168→126（1.33x） | 438→189（2.32x） | 627→200 | 788.4→118.2（**6.67x**） | 100,754→60,466（1.67x） |
| `key_single_d`（80 单字） | 288→60（**4.80x**） | 329→77（4.27x） | 329→77 | 699→44（**15.89x**） | 469,932→31,419（**14.96x**） |
| `backspace_nihao` | 137→107（1.28x） | 200→127（1.57x） | 210→141 | 708.7→51.7（**13.71x**） | 75,372→56,423（1.34x） |
| `burst_type_backspace`（2120 键） | 157→101（1.55x） | 654→618（1.06x） | 2,371→2,122 | 869→196.6（**4.42x**） | 91,384→64,060（1.43x） |
| `select_commit_nihao` | 5→7（噪声内） | 80→71 | 182→199 | 83→60.2（-27.5%） | 2,288→1,330（-41.9%） |
| `repeat_snapshot_*` | 0→0µs | 0→0µs | 0→0µs | 0→0 | 0→0 |

- 所有 `/tmp` 场景 `over_8.3ms=0`、`over_16.6ms=0`；`key_single_d` 仍 80 候选；`sentence_loaded=true`（模型真实加载 `sentence_load_us` 4.6–5.6ms）、`rerank_loaded=true rerank_enabled=true rerank_calls=6359 scored=50872 reranked=60`，`sentence_cache hits=556 misses=4 queued=4 dropped=0 infer_calls=4`。
- 单键主路径仍由 vendor 候选生成主导：每次仍会分配约 2 个 ~12.8KB 的 `Vec<WordItem>`（exact/fuzzy 缓存返回的 Vec clone）及若干小对象；这是下一步最大瓶颈，本轮未冒险改 vendor 缓存所有权模型。
- 同一最终代码 HPFS 对照（`eval/eval_perf_v0.9.99_host_hpfs.txt`）：`key_nihao` p50 261/p99 384µs（alloc 66.7 不变）；`burst` p50 260/p99 10,098/max 30,426µs、over_8.3ms=38、over_16.6ms=2。分配/延迟算法收益仍在，但 FS 抖动仍放大尾延迟——报告明确不把 `/tmp` 尾延迟全归因算法。

## 4. 生命周期、冷启动、常驻内存与 APK 体积

`perf_lifecycle` 3 次重复中位数（范围见 `eval/eval_perf_v0.9.98_lifecycle_tmp.txt` / `eval_perf_v0.9.99_lifecycle_tmp.txt`），fresh `/tmp` 字典：

| 指标 | 基线 v0.9.98 | v0.9.99 | 变化 |
|---|---:|---:|---:|
| init_ms（key=n） | 249.7（182.6–259.3） | 261.6（232.0–301.3） | +4.8%（含首键预热，噪声大） |
| init_ms（key=a） | 235.9（178.0–287.6） | 287.0（256.0–301.9） | +21.7%（预热带入） |
| 模型加载 `model_load_us`（n） | 4,610 | 5,926 | 代码未改，运行噪声（4.5–7.1ms） |
| init alloc / bytes | 71,270 / 12.50MB | 151,478 / 19.86MB | +80,208 / +7.36MB（首键预热缓存） |
| init RSS（n / a） | 33,416 / 33,232 KB | 40,176 / 40,116 KB | +6.8MB（约 +20%） |
| **首键 n** 延迟 / alloc / bytes | **14,661µs / 94,133 / 8.42MB** | **458µs / 257 / 51KB** | **32.0x / 366x / 164.6x** |
| 首键 n RSS | 41,352 KB | 40,432 KB | -920KB |
| **首键 a** 延迟 / alloc / bytes | **3,535µs / 6,485 / 474KB** | **861µs / 1,520 / 117KB** | **4.11x / 4.27x / 4.05x** |
| reset 后暖首键 n 延迟 / alloc / bytes | 227µs / 700 / 266KB | 69µs / 45 / 31.6KB | 3.29x / 15.56x / 8.45x |
| reset 后暖首键 a 延迟 / alloc / bytes | 137µs / 693 / 114KB | 82µs / 41 / 31.8KB | 1.67x / 16.9x / 3.58x |
| resident RSS（20 轮 nihao，n / a） | 43,900 / 44,076 KB | 42,992 / 43,276 KB | -2.1% / -1.8% |
| shutdown_us | 886 | 649 | 1.37x（噪声） |
| `smooth_bench` maxrss（rounds=10，3 次中位） | 86,196 KB（86,008–86,440） | 81,124 KB（80,560–81,200） | **-5,072KB（-5.9%）** |

- **口径诚实说明**：预热把首次输入冷启动（约 15ms/8.4MB 分配/7MB RSS）前移到 `engine::init`；`init+首键` 总时间 n 大致持平（264.4→262.1ms），a 因预热 + ~48ms，但首次按键响应提升 4–32x。Android 上 init 在后台初始化线程执行，主线程首次输入不等 SQLite/前缀冷加载；若后台启动时间更敏感可用 `MILANIME_NO_FIRST_KEY_PREWARM=1` 回滚。
- APK 体积：release **77,698,506B → 77,698,506B**（压缩包总字节数相同；sha256 不同、`.so` 与 dex 内容已更新）；debug **81,203,936B → 81,203,936B**。未做资源/代码裁剪，无体积回退；`.so` stripped 7,673,832→7,674,656B（+824B）。

## 5. JVM 候选管线 / 摘要 / 解码

数据：`eval/eval_perf_v0.9.99_jvm_tmp.txt`、`eval/eval_perf_v0.9.99_jvm_decode_tmp.txt`（过滤单测独立运行，n=300/1000/500）。

| 项目 | v0.9.98 基线 | v0.9.99 | 说明 |
|---|---:|---:|---|
| 完整管线 p50 `nihao / zhonggou / 长句` | 69 / 16 / 62µs | 58 / 12 / 55µs | 管线代码未改，运行波动内；alloc 6,456/6,576/6,816B 不变 |
| `SnapshotDigest` 重复 apply 跳过 p50 | 4 / 2 / 3µs（v98 报告） | 3 / 2 / 3µs | 无退化；alloc 10/0/0B |
| JNI 数组解码 alloc/op（80 候选） | old `decode()` 8,402 / 8,376B | inline 6,480 / 6,456B | **-1,922 / -1,920B（-22.9%）**，即去掉每候选 `Decoded` 对象 |
| 解码耗时 p50（旧 / 内联） | 3 / 4µs | 6 / 5µs | 微秒级噪声，不宣称提速；只确认分配减少 |

边界：JVM 只覆盖 Kotlin 纯逻辑；Android `CandidateBar.setState` 布局/绘制、Compose/Canvas 重绘、InputConnection 耗时 **BLOCKED**。

## 6. 质量评测、测试、隐私与 APK 校验

- **Rust**：`cargo test --release --offline --lib --tests` 9 个二进制 **19 passed / 0 failed**（`work99base/rust-test99.log`，EC=0；含单字母 80 展开、选词映射、异步 pending→reset 回归、简拼/整句/纠错/模糊/联想）。
- **Kotlin**：全量 `:app:testDebugUnitTest :app:assembleRelease :app:assembleDebug` **BUILD SUCCESSFUL in 2m33s**（`work99base/gradle99-full.log`）；测试 XML 汇总 **301 tests / 0 failures / 0 errors / 0 skipped**（含新增 `benchmarkSnapshotDecode` 与 `SmoothnessJvmBenchTest`、`ZhProductEvalTest`）。
- **中文三套评测**（09:39–09:40 更新）：
  - `eval_baseline` zh_eval：**OVERALL 39/45/45**（与 v0.9.98 一致）。
  - `eval_engine` rerank on/off：均 **OVERALL 39/48/48**；on `loaded=true enabled=true calls=725 scored=5800 reranked=50 positive_margin=210 max_best_margin=2.9056`；off `calls=0`。
  - 产品路径：固定集 raw 39/48/48 → product **42/49/49**；复核 raw 40/49/50 → product **43/50/51**；留出 raw 20/24/26 → product **23/27/29**，与 v0.9.98 完全一致无退化；snapshots 63/63/41 行；纠错 probes 三个文件（5/5/7 行）已按新变体重生成。
- **既有能力**：4.5MiB `sentence-model.safetensors` 4,486,280B 真实加载、神经重排默认开启、`RERANK_MARGIN=0.85` 未改、11 组模糊音（`fuzzy` 测试通过）、`single_d_candidates=80`、长按不隐藏、选词映射、UI 几何、英文仅基础直输均未回退；`msime-english.db` 保留；未改 `eval/zh_eval.tsv`。
- **隐私检查**：`scripts/check-privacy.sh Milanime-v0.9.99.apk` **9 项全 OK**（`work99base/privacy99.log`：零权限、BIND_INPUT_METHOD、无震动/音效/音频、Gradle 依赖白名单、Rust 依赖仅 jni/msime-engine/rusqlite、无 URL 字面量、APK 无权限、原生库仅 arm64-v8a）。
- **APK 校验**：
  - release/debug：`aapt2` versionCode **140** / versionName **0.9.99**；zipalign `-c -v 4` Verification successful；apksigner Verification successful，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。
  - arm64 `.so` 核对：`scripts/build-rust.sh` 09:34 产出 `app/src/main/jniLibs/arm64-v8a/libmilanime.so` 7,674,672B，sha256 `d4818be16722362dfffbfbb49bdead5e5e16905167ada6524b1e06c12f0504cf`；AGP strip 产物 7,674,656B，09:35；APK 内解压 `lib/arm64-v8a/libmilanime.so` 7,674,656B，sha256 `08140a7d5e6e9ed9adb4f408eaa0fcd300962dda6b84d5a55f9c52953e19da40`，与 stripped 中间产物**逐字节一致**。
  - APK 内 `libmilanime_llm.so` 5,085,160B、`assets/dict/msime-english.db` 4,558,848B、`assets/dict/sentence-model.safetensors` 4,486,280B；无 `msime-english-tail.bin` / `english_proofreader.onnx`。

| 交付文件 | 大小(B) | sha256 |
|---|---:|---|
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.99.apk` | 77,698,506 | `794596e48c0b865b2b8b4065f686927f04e093f06efd1f325751d48d3f3ab483` |
| `/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.99-debug.apk` | 81,203,936 | `b016585871d4a0e906a905dee4112b91b57d8bfc2db42319a101494bba535924` |

## 7. “100 倍”诚实核算

| 指标 | 真实最好倍数（/tmp host/JVM） | 是否 100x |
|---|---:|---|
| 每键 alloc/op（nihao/zhonggou/long/single_d） | 6.67x–15.89x | 否 |
| 每键 bytes/op（同上） | 1.67x–14.96x | 否 |
| `key_single_d` p50 | 4.80x | 否 |
| `key_nihao/zhonggou/long` p50 | 1.31x–1.48x | 否 |
| `burst_type_backspace` p99 | 1.06x（/tmp）；HPFS 仍 10.1ms 尾部 | 否 |
| 首次输入 n 延迟 / alloc / bytes（预热后） | 32.0x / 366x / 164.6x | 延迟/bytes 接近但非整体应用性能；且冷启动前移到了 init |
| 暖首键 n alloc/op | 15.56x | 否 |
| 同状态重复快照 / SnapshotDigest 跳过 | v0.9.98 已达 >100x/0µs/0 alloc；本轮保持 | 局部路径，非整体 |
| 整体应用性能 | **不成立** | **否** |

**下一轮最大瓶颈（按数据）**：
1. vendor 候选生成每键仍分配 2×~12.8KB `Vec<WordItem>`（exact cache / fuzzy cache 返回 clone）+ 若干小对象，导致 `bytes/op` 仍有 31–60KB、alloc 44–118；需要缓存所有权/缓冲池重构（如 `Arc<[WordItem]>` + 写时复制、`query_into(&mut Vec<WordItem>)` 复用活动候选 Vec、`WordItem` 瘦身/`sentence_words` 间接存储）。
2. Android 侧真实瓶颈未测（BLOCKED）：候选栏状态对比/布局/Canvas 重绘、JNI 将每个候选复制为 Java String（每键 80 个 Java String 对象）、InputConnection 上屏、主线程 Looper 阻塞、PSS/GC/功耗；本轮仅减少 Rust 临时 encode 分配与 Kotlin `Decoded` 对象，不能据此宣称端到端 100x。

## 8. 复现命令（离线、无真机）

```bash
cd /home/user/Doubao/chats/38460722808620290/milanime
export PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true CARGO_BUILD_JOBS=2

# 1) Host smooth_bench（fresh /tmp 目录；HPFS 对照把 dict 复制到 /home/user/.../work99base/hpfsdict）
cargo build --release --offline --example smooth_bench --example perf_lifecycle --example key_alloc_probe
rm -rf /tmp/m99bench && mkdir -p /tmp/m99bench && cp -r app/src/main/assets/dict /tmp/m99bench/dict
./rust/target/release/examples/smooth_bench /tmp/m99bench/dict 40

# 2) 生命周期/首键/RSS（每次 fresh dict）
rm -rf /tmp/m99life && mkdir -p /tmp/m99life && cp -r app/src/main/assets/dict /tmp/m99life/dict
./rust/target/release/examples/perf_lifecycle /tmp/m99life/dict n

# 3) Rust 测试
(cd rust && cargo test --release --offline --lib --tests)

# 4) 三套中文评测（Rust 示例 + Kotlin 验证；详见 scripts/run-eval.sh）
#    eval_baseline / eval_engine on|off / eval_snapshots / eval_probe_batch + ZhProductEvalTest

# 5) JVM 基准/解码基准
export JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/36.0.0:$ANDROID_HOME/platform-tools:$PATH"
export GRADLE_OPTS="-Djavax.net.ssl.trustStore=/home/user/.andtools/ts.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=P11"
./gradlew --no-daemon :app:testDebugUnitTest --tests "com.milanime.SmoothnessJvmBenchTest" --offline --console=plain \
  -Pkotlin.compiler.execution.strategy=in-process -Dorg.gradle.jvmargs="-Xmx1600m -XX:MaxMetaspaceSize=512m"

# 6) 重建 APK
export ANDROID_NDK_HOME=/home/user/.andtools/sdk/ndk/30.0.16248370
./scripts/build-rust.sh
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease :app:assembleDebug --offline --console=plain \
  -x lintVitalAnalyzeRelease -Pkotlin.compiler.execution.strategy=in-process \
  -Dorg.gradle.jvmargs="-Xmx1600m -XX:MaxMetaspaceSize=512m"
```

## 9. 回滚开关与保持项

- 新增：`MILANIME_NO_FIRST_KEY_PREWARM=1` 关闭 init 首键预热（首次按键回到冷启动 ~15ms，init RSS 回到 ~33MB）。
- 单字母限流入口仅宿主调用 `expand_initial_candidates_limited(160)`；vendor `expand_initial_candidates()` 仍全量语义；回滚可把宿主调用改回原入口（会恢复 470–800KB/key 分配）。
- 既有开关保持有效：`MILANIME_NO_ASYNC_PREDICTION=1`（同步联想）、`MILANIME_NO_ASYNC_SENTENCE=1`、`MILANIME_NO_NEURAL_KEYBOARD=1`、`MILANIME_NO_FUZZY=1`、`MILANIME_NO_EXTENDED_FUZZY=1`、`MILANIME_NO_MIXED=1`、`MILANIME_NO_SENTENCE_ALTS=1`。
- 英文专项归档仍在 `archive/english_v0.9.96/`；`msime-english.db` 保留；JNI 协议、权限、依赖白名单、明文评测表 `eval/zh_eval.tsv` 均未改。

## 10. 遗留风险与 BLOCKED

1. **BLOCKED（真机缺失）**：无 adb/KVM/真机；主线程 Looper/InputConnection 延迟、FrameTimeline、候选栏 Compose/Canvas 重绘与动画帧、JNI `NewObjectArray/SetObjectArrayElement/GetStringUTFChars` 实测耗时、Java String 对象 GC、Android PSS/Dalvik heap、功耗与真实打字速度均未测。
2. **init 预热权衡**：init alloc/RSS 增加（+80,208 alloc、+6.8MB RSS），首键 n 快 32x；若设备冷启动极慢或内存紧张可关闭预热开关回滚；真机后台初始化线程调度未测。
3. **首字母限流 160 行**：对 d/s/n/a 现有回归测试保持 80 唯一候选与前缀顺序；若未来词库出现 >80 重复/过滤行可能需要提高余量；vendor 默认全量入口未改，其他调用方不受影响。
4. **按键字节仍 31–60KB**：vendor 候选 Vec clone 与 `WordItem` 大小仍是主要剩余分配，本轮未重构所有权；后续目标 `query_into` 缓冲复用 + `Arc<[WordItem]>`/瘦身。
5. **英文仅基础直输、零权限、离线**保持；未新增网络/依赖/权限。
