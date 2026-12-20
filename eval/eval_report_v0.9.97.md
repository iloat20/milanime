# Milaniem v0.9.97（versionCode 138）交付与打字速度专项报告

> 口径说明：本轮所有延迟/RSS 均为 **Linux 云主机（host，x86_64 release）** Rust 引擎基准，不是 Android 真机数据；当前环境无 adb / KVM / 真机，真机按键延迟、FrameTimeline、PSS、功耗均 **BLOCKED（无真机数据）**，未伪造。中文评测为合成/词典样例，无真实用户数据。v0.9.97 尚未交付，故“提速 100 倍”专项并入 v0.9.97 / 138。

## 1. 本轮改动

### 1.1 精简回拼音核心：移除英文专项优化与运行路径
- 删除 Kotlin 源（已备份到 `archive/english_v0.9.96/main/`）：`EnglishSession.kt`、`EnglishInputPolicy.kt`、`EnglishProofreaderModel.kt`、`NeuralProofreader.kt`、`EnglishTailIndex.kt`、`EnglishLexiconStore.kt`、`EnglishWordPolicy.kt`、`EnglishCommonWords.kt`。
- 删除英文测试：`EnglishContextV0996Test.kt`、`EnglishEvalTest.kt`、`EnglishHoldoutEvalTest.kt`、`EnglishSessionTest.kt`、`EnglishTailIndexTest.kt`、`EnglishWordPolicyTest.kt`（备份在 `archive/english_v0.9.96/test/`），无假通过/跳过测试。
- 删除资源：`app/src/main/assets/dict/msime-english-tail.bin`（归档）、`app/src/main/assets/models/english_proofreader.onnx`（归档）；英文训练/权重导出脚本移至 `archive/english_v0.9.96/scripts/`。`msime-english.db` 因 `msime-engine` 初始化和 Generation 强依赖保留在包内，但纯拼音运行路径不再查询（`query_exact` 恒 None、`query_prefix_into` 清空返回）。
- `ImeService.kt`：移除英文候选栏/前缀补全/纠错/上下文排序/持久化/`injectEnglishWord`/英文 token 替换/空格自动替换/`DictInstaller.ensureEnglishTailIndex` 等代码与调用；英文开关仍保留最基础能力——**字母与标点直接上屏，候选栏为空、不纠错、不自动替换、不建英文索引**。
- `CandidateFilter.kt`：组字态纯英文候选全剔除（无中文候选时仅保留与原始输入完全一致的词）；汉字+英文伪混输候选一律剔除。`CandidateRanker.kt`：删除 `englishTail` 与混输合成候选逻辑（`Plan.tail`/`addSynthetic` 移除）。`TypedHistory.kt`：移除英文尾词豁免，纯 ASCII 记忆词只允许与当前预编辑完全一致。
- `rust/vendor/msime-engine/src/dictionary/english.rs`：删除 v0.9.96 的 74k 英文前缀内存索引（`EnglishPrefixIndex`/缓存/字段/构建）、`database_path`、`read_prefix_rows` 与预加载；`Session::preload_english_prefix_index` 移除。`rust/src/engine.rs` 的 English options 保持纯拼音不触发英文候选。
- 文档/脚本同步：README、`scripts/run-eval.sh`、`scripts/selftest/RankerSelfTest.java` 清理英文专项说明/评测入口，明确“英文专项优化已按用户要求暂时移除，仅保留基础直输/拼音核心”；`eval/en_*` 仅作历史留档，不进入 APK/运行路径。

### 1.2 打字速度专项（不关闭 4.5MiB 句模型 / 不关闭神经重排 / 不放宽 margin）
1. **句模型后台异步评分 + 结果记忆化缓存**（`rust/src/engine.rs`）
   - 原同步 `reranker.log_probabilities()` 从按键线程移出；新增进程级有界分数缓存（256 条，key=模型路径+context+preedit+候选词面 64-bit 哈希）、去重 pending 集合、有界队列（8）单后台线程；后台线程按模型路径持有 `SentenceReranker` 以保留前缀 KV。
   - 命中：主线程只做哈希+锁查找并立即应用分数/提升；未命中：仅投递后台并返回当前候选，不等待推理；同状态后续快照命中后稳定补充排序。
   - 保留 `MILANIEM_NO_ASYNC_SENTENCE=1` 同步回滚 / 同机 A/B 开关（默认关闭即走异步）。
   - 新增观测：`sentence_cache_metrics()`（hits/misses/queued/dropped/infer_calls/scored/promotions/last_infer_us），host_bench 输出 `sentence_cache ...`。
2. **新装冷启动修复：初始化确保 `msime_user.db` 存在**（`msime-engine::ensure_user_journal`，只建空 schema，不写输入内容）
   - 定位：新工作目录缺少 `msime_user.db` 时，每键走失败探测回退，host p50 约 4.93ms；与 74k 英文索引无关，是此前“新目录异常 4.6ms”的真正原因。建库后回到约 0.27ms（约 18x）。
3. 保持默认开启：36.9KB 神经重排（`RERANK_MARGIN=0.85`）、4.5MiB `sentence-model.safetensors`、11 组模糊音、80 单字、UI 几何、长按候选不隐藏、选词映射、联想滑动全部未关闭/未降级。

## 2. 能力边界（英文）
- 英文模式入口仍保留：字母/标点直接 `commitText` 上屏；不显示英文候选、不做前缀补全、不做 Damerau-Levenshtein 纠错、不做英文上下文排序/持久化/校对、不加载英文长尾索引。
- 混合输入（如 `wo'yao'meeting`）：不再合成 `我要meeting` 英文尾词候选，候选栏只显示中文拼音候选；`mix` 类评测维持 0/6（英文目标已从需求移除，属预期）。
- `msime-english.db` 仍在 APK（4,558,848 B，仅引擎初始化/Generation 依赖），热路径 `vendor[english]`/`vendor[sql]` 实测均为 0.0µs。
- 回滚：英文源码/测试/assets/脚本完整留档于 `archive/english_v0.9.96/`。

## 3. Host 基准（最终版；fresh assets 目录 + 自动建 journal）
命令：`host_bench <dict_dir> <text> <rounds> on`（`rerank=on`，模型+神经重排默认开）。目录：`work97final2/dict`（当前 assets 副本）。

### 3.1 默认路径延迟（µs）
| 用例 | rounds | avg | p50 | p95 | p99 | max | engine_char p50 | snapshot p50 | rerank p50/p99 | alloc/key |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `nihao` | 300 | 293.5 | 278 | 340 | 364 | 10944 | 171 | 37 | 59 / 87 | 730.0 |
| 长句 `jintiantianqizhenhaowomenyiqichukuaiba` | 100 | 350.0 | 323 | 396 | 622 | 12377 | 218 | 53 | 65 / 115 | 789.4 |
| `mtyqq` | 100 | 335.7 | 337 | 426 | 435 | 456 | 205 | 35 | 83 / 100 | 944.2 |
| `wmyqqgy` | 100 | 355.7 | 352 | 386 | 401 | 10733 | 213 | 42 | 85 / 108 | 1000.3 |
| `d` | 100 | 457.6 | 457 | 474 | 487 | 499 | 394 | 32 | 27 / 32 | 700.0 |
| `n` | 100 | 365.5 | 361 | 380 | 463 | 524 | 299 | 33 | 27 / 32 | 700.0 |
| `s` | 100 | 466.9 | 464 | 480 | 495 | 499 | 403 | 32 | 27 / 36 | 701.0 |
| `a` | 100 | 269.1 | 267 | 282 | 288 | 301 | 209 | 31 | 26 / 35 | 693.0 |
| `zhonggou` | 100 | 327.4 | 269 | 603 | 684 | 10549 | 172 | 40 | 47 / 98 | 766.4 |

- 纯拼音 mixed 路径：`vendor[sql]=0.0µs`、`vendor[english]=0.0µs`；`zhonggou` 句模型缓存 hits=357、misses=3、queued=3、dropped=0、infer_calls=3、scored=15、promotions=238、后台单次推理 last_infer_us=6209µs（~6.2ms，但不阻塞按键）。默认 `nihao` cache hits=319/misses=1/promotions=0。
- 长句/简拼神经重排：`rerank_diag loaded=true enabled=true`；长句 calls=4560/scored=36480/reranked=120；mtyqq calls=600/scored=4800/reranked=120；均真实执行，未关闭。

### 3.2 异步句模型同机 A/B（同一最终二进制；`MILANIEM_NO_ASYNC_SENTENCE=1` 为同步基线）
| 用例/模式 | p50 µs | p95 µs | p99 µs | max µs | rerank p50/p99 µs | 说明 |
|---|---:|---:|---:|---:|---:|---|
| `zhonggou` 同步（v0.9.97 前语义） | 260 | 6312 | 7781 | 16457 | 47 / 6332 | 360 次同步推理，promotions=240 |
| `zhonggou` 异步（最终默认） | 311 | 675 | 757 | 10466 | 47 / 100 | 357 命中缓存，3 次后台推理，promotions=238 |
| `nihao` 同步 | 234 | 296 | 433 | 10452 | 61 / 91 | p50 差异为 host 噪声量级 |
| `nihao` 异步 | 282 | 380 | 432 | 10599 | 59 / 88 | |

- `zhonggou` 总延迟 p99：7781→757µs = **10.3x**；p95：6312→675µs = **9.35x**；rerank 分段 p99：6332→100µs = **63.3x**。
- 首键句模型同步阻塞约 6.0–6.4ms，异步后按键线程不再等待；后台推理仍真实约 6.2ms（不丢模型能力）。

### 3.3 新装冷启动（缺少 `msime_user.db` → 初始化建空库）
| 用例 | 修复前 p50 / p99 µs | 修复后 p50 / p99 µs | 提升 |
|---|---:|---:|---:|
| `nihao`（新目录首次） | 4934 / 12654 | 273 / 371 | p50 18.1x / p99 34.1x |

### 3.4 RSS（host，KB，取各进程 `ru_maxrss`）
| 用例 | 最终 RSS KB | 约 MB |
|---|---:|---:|
| `nihao` | 43232 | 42.2 |
| 长句 | 62048 | 60.6 |
| `mtyqq` | 49832 | 48.7 |
| `wmyqqgy` | 51252 | 50.1 |
| `d` | 41184 | 40.2 |
| `n` | 40164 | 39.2 |
| `s` | 41760 | 40.8 |
| `a` | 34408 | 33.6 |
| `zhonggou` | 63348 | 61.9 |

相对 v0.9.96 报告口径（`nihao` 约 50MB、长句约 68.8MB）回落约 7MB，符合移除 74k 英文常驻索引的预期；RSS 数字受 allocator/页缓存影响 ±2–3MB。

### 3.5 “100 倍”目标口径核对（诚实结论）
- **未达到关键路径 p50 100x**：host p50 已约 0.27–0.46ms，降到 100x 需 2.7–4.6µs；在仍执行 SQLite/词格/候选构建的纯拼音核心中物理上不现实，本轮未声称达标。
- 实际可复现实测最大提升：
  - `zhonggou` 尾部 **总延迟 p99 10.3x**（7.78ms→0.76ms），rerank 分段 **p99 63.3x**（6.33ms→0.10ms）。
  - 新装冷启动 **p50 18.1x / p99 34.1x**（4.93ms→0.27ms）。
  - 相对 v0.9.96 移除英文索引后 RSS 降约 7MB、APK 降约 0.56MB。
- 理论吞吐（host 单线程 avg 0.27–0.46ms/key）：约 2.2k–3.6k keys/s（仅基准吞吐，不代表真机/实际打字速度）。
- 剩余瓶颈：`engine_char` vendor 词格/SQLite 100–400µs（仍主导 p50）、每次按键 700–1000 次分配（~100–160KB/key）、单字展开/快照 30–50µs、JNI/Kotlin 候选栏刷新未在本环境实测（无真机）。

## 4. 中文评测（三套，质量指标不退化）
- Rust `eval_engine`（`zh_eval.tsv`）：on/off 均 **OVERALL 39/48/48**；on `rerank_diag loaded=true enabled=true calls=725 scored=5800 reranked=50 positive_margin=210 max_best_margin=2.9056`；off calls=0。报告：`eval/eval_report_engine_on.txt` / `_off.txt`。
- Kotlin 产品路径 `ZhProductEvalTest`（最终 snapshots 63/63/41 行重生成并强制重跑）：
  - 固定集 62：raw 39/48/48 → product **42/49/49**；
  - 人工复核 62：raw 40/49/50 → product **43/50/51**；
  - 留出集 40：raw 20/24/26 → product **23/27/29**；
  - 与 v0.9.96 完全一致，无退化。报告：`eval/eval_report_zh_product.txt`（mtime 02:29 为本轮重跑）。

## 5. 测试、构建与校验
- Rust：`cargo test --release --offline --lib --tests` 全部通过（9 个测试二进制共 18 passed，0 failed，日志 `work96/rust-test97c.log`）。
- Kotlin：`:app:testDebugUnitTest` 全量 **299 tests, 0 failures, 0 errors, 0 skipped**（日志 `work96/gradle97c.log`；随后 `ZhProductEvalTest` 强制重跑成功，日志 `work96/gradle97zhprod.log`）。
- 隐私：`scripts/check-privacy.sh Milaniem-v0.9.97.apk` **9 项全部 OK**（零权限、无网络/广告/震动音效、依赖白名单、仅 arm64-v8a）。
- APK 校验：versionCode **138** / versionName **0.9.97**；zipalign OK；apksigner 证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。

## 6. 体积与交付物
| 文件 | 大小(B) | sha256 |
|---|---:|---|
| `/home/user/Doubao/chats/38460722808620290/Milaniem-v0.9.97.apk` | 77,649,354 | `0080da1c64ecd1cb5ea7675c4c0b923cf856eac558de5fd66b14cd6e0607293c` |
| `/home/user/Doubao/chats/38460722808620290/Milaniem-v0.9.97-debug.apk` | 81,138,400 | `2f4864009f6d693038123356a19dc8d459153b0e664da391e0518e3340a847c8` |

- 相对 v0.9.96：release 78,235,508 → 77,649,354（**-586,154 B / -0.56MiB / -0.75%**）；debug 81,830,808 → 81,138,400（**-692,408 B**）。
- APK 内已确认无 `msime-english-tail.bin`、无 `english_proofreader.onnx`；保留 `assets/dict/msime-english.db`（引擎初始化强依赖）与 `sentence-model.safetensors`（4,486,280 B）、`lib/arm64-v8a/libmilaniem.so`（新 `.so` 7,627,720 B）、`libmilaniem_llm.so`。

## 7. 遗留风险
1. **无真机数据**：JNI 拷贝、Kotlin 候选栏刷新、主线程任务队列、FrameTimeline/PSS/功耗需真机验证（BLOCKED）。
2. **异步句模型的行为变化**：某状态首次出现时先返回词典/神经重排结果，后台完成后同一状态再次刷新快照才会补齐句模型提升；这是为了让按键不等待长推理的有意设计。若需完全同步旧语义可用 `MILANIEM_NO_ASYNC_SENTENCE=1`。
3. **后台线程 CPU/电量**：单线程队列最多缓存 8 个作业，超出丢弃不阻塞按键；实际功耗/温升未测。
4. **英文能力边界**：英文仅基础直输；若未来恢复英文优化可从 `archive/english_v0.9.96/` 回滚（但需同步恢复 `msime-english-tail.bin` 与旧测试）。
5. `msime-english.db` 仍占 APK 4.56MB 且初始化需读取 schema；若引擎未来解除强依赖可再移除。
