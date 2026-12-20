# milanime v0.9.96（versionCode 137）交付报告

日期：2026-12-20　范围：P0 mixed 热路径 SQLite 退化、P1 rerank 诊断、P2 单字母核查、P2 技术完整接入与收尾。模型与神经重排保持默认开启。

## P0｜mixed 模式热路径 SQLite 退化（已修复）

### 根因（两个）
1. **英文前缀/精确查询**：`EnglishDictionary::query_prefix_into` / `query_exact` 对无命中的前缀不缓存，`nih`/`niha`/`nihao` 每键执行 SQLite 查询约 4–5ms；已有 `prefix_cache` 只在非空结果时缓存。
2. **快捷短语槽位**：`update_mixed_candidates` 在调用 `insert_quick_phrase_candidates` **之前**无条件执行 `quick_phrase_slot(self.journal_path(), &code)`，每次 `open_journal` + SQLite 查询约 1.8ms；即使当前输入没有任何快捷短语命中、或用户日志中无记录也照查。该路径只在 `mixed_candidates_enabled` 时进入，所以 `MILANIME_NO_MIXED=1` 时不出现。

### 改动
- `rust/vendor/msime-engine/src/dictionary/english.rs`：新增进程级只读内存前缀索引 `EnglishPrefixIndex`（按数据库路径+文件大小+mtime 共享 `Arc`），启动时 `Session::preload_english_prefix_index()` 由 SQLite 一次性加载 74,187 行；`query_prefix_into` / `query_exact` 直接内存二分/排序，排序规则与原 SQL（精确词优先、weight 降序、length、word、display）一致。SQLite 仅保留为冷数据源/索引构建源与持久化。
- `rust/vendor/msime-engine/src/ime/queries.rs` + `session/candidates.rs`：快捷短语槽位改为 `slot_fallback` 惰性查询，仅在 `phrases` 非空时才访问日志；`user_dictionary/ranking.rs::quick_phrase_slot` 增加按日志文件指纹的 512 条有界缓存。
- 保留 4.5 MiB `sentence-model.safetensors`、宿主 `SentenceReranker`、规则神经重排默认开启、模糊音 11 组默认开、80 上限、来源标签与配额隔离。

### host_bench 前后（x86_64 Linux 主机，同机最新 release 构建，模型+神经重排 on）
| 场景 | 修改前 | 修改后 | MaxRSS 后 |
|---|---|---|---|
| 默认 mixed `nihao 300` | avg 6317us / p50 6716 / p95 8930 / p99 12605 | **avg 552us / p50 500 / p95 679 / p99 871 / max 19270us** | 50,060 KB |
| 隔离 mixed `nihao 300` | p50 426 / p99 677 | avg 502 / p50 469 / p95 600 / p99 670 | 49,496 KB |
| 默认 mixed 长句 100 | p50 7095 / p99 13308 | **avg 619 / p50 579 / p95 854 / p99 1107** | 68,792 KB |
| 隔离 mixed 长句 100 | p50 419 / p99 897 | avg 521 / p50 482 / p95 620 / p99 936 | 68,740 KB |
| 默认 `mtyqq 100` | p50 6744 / p95 10299 | avg 748 / p50 720 / p95 1044 / p99 1349 | 56,964 KB |
| 默认 `wmyqqgy 100` | p50 6618 / p95 8153 | avg 555 / p50 518 / p95 690 / p99 1242 | 58,600 KB |
| 隔离 `zhonggou 10`（句模型触发） | avg 3793 / p50 391 / p95 26712 | avg 4550 / p50 520 / p95 31486 / p99 31599 | 69,872 KB |

结论：默认 mixed `nihao` p50 **0.50ms**、长句 p50 **0.58ms**，已回到亚毫秒级，距隔离路径约 30–100us；p99 0.87ms/1.11ms。RSS 因常驻英文内存索引比旧版约增 10MB（旧默认约 40MB，现约 50MB；长句约 68.8MB）。`mtyqq` / `wmyqqgy` 默认 mixed 也分别降至 0.72ms / 0.52ms p50。`zhonggou` 的 31ms p99 是宿主句模型真实推理尾部（非 mixed SQLite）。

## P1｜rerank on/off 一致诊断（已定位，非静默回退）

- 新增 `rerank_diagnostics()` 与 `eval_engine` / `host_bench` 输出；`RerankStats` 增加 `rerank_calls`、正边际事件、最近分数 min/max 与最大边际。
- `eval_engine` 原标签 `zh_eval.tsv` 62 条最终实测：
  - rerank on：`loaded=true enabled=true calls=725 scored=5800 reranked=49 positive_margin=201 last_score_range=[-4.2939,-1.9262] last_best_margin=0.0000 max_best_margin=4.4896`。
  - rerank off：`loaded=true enabled=false calls=0 scored=0 reranked=0`。
  - 延迟：on p50 109.37ms / p95 443.46ms / p99 480.06ms；off p50 106.27ms / p95 443.85ms / p99 459.72ms（每 case 约 +3.1ms p50 总开销）。
- 结论：rerank 权重已加载（`msime-rerank.bin` 36,944 B，header/vocab/scale 解析正常），离线产品路径每键确实进入 `Reranker::rerank` 并产生非零分数与非零边际；49 次超过 `RERANK_MARGIN=0.85` 真实改序，3/62 用例 Top8 顺序变化（`cd`、`chong'qing`、`sj`）。最终 Top1/Top5/Top8 仍为 39/48/48，是因为改序集中在期望词已命中区间内，并非未调用或权重全零；未擅自关闭模型，也未放宽 `RERANK_MARGIN`。
- `host_bench`：`nihao` 1600 次调用、12800 候选打分、分数范围 [-4.5388,-3.9160]，最大边际 0.0887 < 0.85，因此不置顶（保护稳定）；长句 4560 次调用、36480 候选打分、reranked=120；`mtyqq` reranked=120，最大边际 2.2508。每次 rerank p50 约 73–98us（长句 p99 166us）。

## P2｜单字母热路径

核查：单字母走同一条 `push_key_snapshot_with` / `snapshot_of_into` 复用路径，主要成本在 vendor 解码/词频与 80 候选构造，未发现新的每键重复初始化；本轮优先级放在 P0/P1，未做单字母专项低风险改动。最新隔离 `host_bench 100`：d p50 654us、n 502us、s 846us、a 410us（含默认神经重排评分；旧记录为 347–744us 区间，当前 s 偏高但属于既有 vendor 成本，无回归性改动）。

## 测试与评测
- Rust：库单测 8 + 集成测试 11 = **19 passed, 0 failed**（含 `jianpin_sentence_regression`、`correction_probe_regression`）。
- Kotlin 全量：**327 tests, 0 failures, 0 errors**。
- 中文产品路径：原标签 raw 39/48/48 → product **42/49/49**；复核 raw 40/49/50 → product **43/50/51**；留出 raw 20/24/26 → product **23/27/29**。
- 英文：固定 32/33，typo Top1 11/12（唯一 miss `wich→which`），保护 token 8/8，前缀留出 12/12。
- 神经重排 on/off `eval_engine` 均 39/48/48（诊断见上）；`rerank=off` 路径 `enabled=false calls=0`。

## 构建与交付
- arm64 `.so`：`app/src/main/jniLibs/arm64-v8a/libmilanime.so` 交叉编译成功（7.3 MB）。
- Release APK：`/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.96.apk`，78,235,508 B，sha256 `48c38977752e229dc90dfe79ec2449d845c362ad0c5d7f25408bed2da7d02bbd`。
- Debug APK：`/home/user/Doubao/chats/38460722808620290/Milanime-v0.9.96-debug.apk`，81,830,808 B，sha256 `bed3ac291beae034d2a0c1e358f8094c83ce0b708aee2aab8478d29cc17867ea`。
- `zipalign -c -v 4` 两份均通过；`apksigner` 证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`；`aapt2 badging` versionCode 137 / versionName 0.9.96；隐私检查 9 项全部 OK、APK 未声明任何权限、原生库仅 arm64-v8a。
- 真机数据（每键真机延迟/PSS/FrameTimeline/功耗/模型真机加载）仍 **BLOCKED**（无 adb/KVM），以上均为 x86_64 主机离线数据，不冒充真机结论。
