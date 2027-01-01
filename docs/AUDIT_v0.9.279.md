# v0.9.279 审计：词库与拼音质量批次（零新依赖 / 完全离线 / 仅全拼 26 键）

## 动机
用户追问「词库有没有更好的升级，拼音方面有没有更好的升级」并要求把 P0/P1/P2 清单全部落地。
本轮以 v0.9.278（versionCode 319，DICT_VERSION 2.4.38）为基线，不改动依赖白名单、不引入新库、
不新增业务权限，只使用官方平台/自研方案。

## 改动

### 1. P0 拼音：双键物理误触有界救援
- `rust/vendor/msime-engine/src/quanpin/dictionary.rs`：`query` / `query_into` 在单键救援后新增
  `prepend_double_physical_neighbor_typo_candidates`：仅 5–10 键、非合法完整拼音、无撇号、全小写；
  每位置取 `qwerty_neighbors` 最近 2 个邻键两两组合，最多 96 个变体，一次
  `query_complete_pinyin_variants_exact_rows(&variants, 48)`；当已有 1 次编辑内且 weight≥50000 的
  真实整词时收手（避免被合成短语阻断），双键救援只接受 weight≥12000 的真实整词、最多补 2 条；
  回归样例 `qpmen` → 我们。

### 2. P0 拼音：QWERTY 几何距离替换代价
- `rust/src/correction.rs`：相邻键代价从固定值改为 `neighbor_letters_with_cost`（330 + round(120×d)，
  竖向约 390、同行 450、斜向约 464），替换分支按距离入堆；门控改为 `node.cost + min(COST_NEIGHBOR, COST_FUZZY) <= max_cost`。

### 3. P0 拼音：Seq2Seq 模型提示真正融合
- `rust/src/correction.rs` 新增 `CorrectionIndex::exact_lookup(corrected, max_words)`（归一化索引二分 + 同口径权重组词）。
- `rust/src/engine.rs::probe_auto_correction(model_hint)` 不再忽略提示：`probe_corrections_impl` 中模型精确查词分
  加 `MODEL_FUSION_BONUS = 250` 后与编辑距离解码器 top_score 比较，胜出则前置模型词表并合并原生词，
  否则把模型词追加到原生词后（最多 8 条、去重）；JNI 参数已透传，Kotlin 侧无需改动。

### 4. P1 拼音：长句跨句上下文（候选池/重排候选维持原值）
- `rust/src/engine.rs`：新增 `prev_sentence`，`set_rescoring_context` 取上一个句末标点之前最多 12 字与当前
  context 拼接后送入整句重排器缓存 key 与后台推理 job。
- 实测回退两项扩张：句模型重排候选 8→16 使长句 `zh_long_eval_v3` Top1 41→40；默认候选池 16→32 使
  `lexicon_lookup_regression`（`sidalingelei`→斯大林格勒 应进 Top40 近音兜底）失败（合成搭配挤出）。
  两项均已恢复原默认值（池 16 / 重排候选 8），保留环境变量覆盖能力。

### 5. P2 拼音：符号名混输
- 新增 `rust/src/symbol_names.rs`：171 条英文/拼音名称（按名称升序静态表，二分查找，仅接受 1–16 位纯小写字母）。
- `finalize_snapshot_buf` 末尾对 preedit 去撇号查表；命中则插在词库精确候选之后
  （首位属 layer 0 插到第 2 位，否则第 1 位）；`zhengfu` 首位仍为「政府」且 ± 位于第 2 位。

### 6. P1 词库：词条领域/语体属性位
- 新增 `tools/lexicon/build_word_attrs.py`：位定义 1 口语 / 2 网络 / 4 书面 / 8 人名 / 16 地名 / 32 机构 /
  64 科技 / 128 金融 / 256 医疗；从 `sources.lock.json` 的 tsv/calibrated 类别列 + 词面提示生成
  `app/src/main/assets/dict/msime-word-attrs.tsv`（2,366 词，纳入词典清单）。
- 新增 `rust/src/word_attrs.rs`：TSV 加载排序去重二分；`context_domains` 识别科技/金融/医疗；
  `rerank_domain_pref` 仅在同硬分层、权重差 ≤8% 时局部换位，带单元测试；`engine.rs` 初始化加载并在
  context rerank 之后调用，文件缺失自动退化。

### 7. P0 词库：同音组语料重估
- 新增 `tools/lexicon/reestimate_homophones.py`：从 `context_bigram_v13/v14`、`context_homophones_long_v12`
  累计证据；MIN_WEIGHT=2000、MAX_GROUP_SIZE=8、λ=0.05、权重钳制 [0.92x, 1.08x]、MAX_TOP1_CHANGES=25；
  整组跳过保护键与姓氏地名 overrides 前二词；组内以最高语料强度为基准做相对重排（只下调低证据词，
  避免整组 +8% 抬高外部合成搭配）；最终保守口径：仅下调「有语料证据但弱于组内最强」的词（零证据与显式校准词不降权），会改写同键 Top1 的组整组跳过；现库实测 updates=2,317、跳过 5 键；
  接入 `scripts/rebuild-lexicon.sh`，报告 `docs/LEXICON_HOMOPHONE_REESTIMATE_2.4.39.md`。

### 8. P1 词库：下一词蒸馏扩充
- 新增 `tools/lexicon/distill_nextword_pairs.py`：三张 bigram 表按 (prev,next) 取质量最高，每前词 Top-16，
  生成 `tools/lexicon/nextword_distilled_v15.tsv`（62,998 heads / 168,608 pairs）；`build_nextword_index.py`
  `TOP_PER_PREV` 192→256 并接入 rebuild；NWX1 entries 405,979→416,173、bytes 11,420,121→11,648,758；
  `sources.lock.json` 追加 `nextword-distilled-v15` 与 `word_style_attrs` 描述。

### 9. P2 词库：2 字键哈希直查段 H2IX
- `tools/build_qj_index.py` 新增 FNV-1a 64 开放寻址哈希段（`buckets` u32 + `buckets×u32`，entry_idx+1，0 空槽，
  桶数为 ≥ n×3/2 的 2 的幂），作为第 9 段输出；`tools/add_qj_derived_sections.py` 同步重建。
- `rust/vendor/msime-engine/src/dictionary/qj_index.rs`：解析 H2IX（长度/桶数校验）、`exact()` 对恰含 1 个空格的
  2 音节键走 O(1) 直查（未命中直接空，旧库/其他键回退二分）；`msime-pinyin.qj` 22,545,268 B（含 524,292 B H2IX）。

### 10. P2 词库：多音字/专名候选审计
- 新增 `tools/lexicon/audit_polyphone_candidates.py`：扫描 full.db 全部 tbl_*，用 pypinyin heteronym 找出
  非默认读音且不在 weight_overrides 的词，输出 `docs/POLYPHONE_AUDIT_2.4.39.md` 与候选 TSV（最多 4,000 行），
  不自动改库；已接入 rebuild 末尾。

### 11. 个性化/会话内上下文选词偏好
- 沿用既有 typed_history + usage_cache 的累计频率/时间衰减选词偏好机制，无新增模块；由既有回归与纠错干净输入误改评测覆盖。

## 词库重建
- `tools/lexicon/DICT_VERSION` 2.4.38→2.4.39；`scripts/rebuild-lexicon.sh` 生成：
  `msime-pinyin.qj` 22,545,268 B（keys 346,637）、`msime-nextword.bin` 11,648,758 B、
  `msime-word-attrs.tsv`、`dict_manifest.json` / `DictManifestData.kt`（data_version 2.4.39，10 资产 + manifest）、
  `docs/LEXICON_DIFF_2.4.39.md`、`docs/LEXICON_REGRESSION_2.4.39.md`、`docs/LEXICON_HOMOPHONE_REESTIMATE_2.4.39.md`、
  `docs/POLYPHONE_AUDIT_2.4.39.md`、`docs/POLYPHONE_CANDIDATES_2.4.39.tsv`。
- 词库门禁：diff、回归（top1=950/1000、top5/top8=1000、rare_char_rate=0.0304、survival 8/8、protect 8/8）均 PASS。

## 评测（同机同词库口径，v0.9.278 源码重测 = 基线）
说明：README 中 `zh_typo_physical_v1` 551/695/720 为旧 Kotlin 引擎时期的历史值；当前 Rust 引擎在 v0.9.278
源码 + 新词库下实测为 470/592/613，下表以该同机实测为基线，避免拿过期数字虚报涨幅。

| 评测集 | v0.9.278 源码（同词库） | v0.9.279 | 变化 |
|---|---|---|---|
| `zh_typo_physical_v1`（800） | 470 / 592 / 613 | 470 / 592 / 613 | 0 |
| `zh_long_eval_v3`（64，idle=1） | 41 / 52 / 53（64.1% / 81.2% / 82.8%） | 41 / 52 / 53（持平） | 0 |
| `zh_eval`（62） | 51 / 53 / 53（82.3% / 85.5% / 85.5%） | 51 / 53 / 53 | 0 |
| `zh_modern_terms_v1`（118） | 113 / 117 / 118 | 113 / 117 / 118 | 0 |
| 纠错召回（18） | Top1 16 / Top5 18 / Top8 18 | Top1 16 / Top5 18 / Top8 18 | 0 |
| 干净输入误改（79） | — | 改坏 0 / 79（0.00%） | 门槛 ≤0.1% |
| `zh_eval` 原始路径 Top1/Top8（62，非 rerank） | 42 / 47（67.7% / 75.8%） | 42 / 47 | 0 |

延迟（`zh_eval` rerank=on，62 例）：p50 6.33ms / p95 47.37ms / p99 57.89ms。

## 测试
- 新增 `rust/tests/v09279_upgrades.rs`：双键救援 `qpmen`→我们、合法全拼保护；符号表全小写且 ≥150、
  `zhengfu` 政府首位 + ± 第 2 位且 source=EXACT、`gamma` 含 γ、`nihao`→你好、`zhongguo`→中国。
- 新增 `tools/test_v09279_tools.py`：attrs 位与排序、reestimate 边界与保护键、nextword 蒸馏、多音字候选、
  H2IX 哈希匹配全部 2 音节键。
- 新增 `rust/src/word_attrs.rs` 单元测试（加载、领域识别、局部换位边界）。
- 全量 Rust 测试：94 lib + 各集成测试全部通过（`correction_probe_regression` 11/11）；
  Python 单测 `tools.test_v09279_tools`、`tools.test_build_nextword_index` 10/10 通过。

## 约束确认
- 零新依赖：`Cargo.toml` / `Cargo.lock` / Gradle 白名单未新增库。
- 零新权限：未改 manifest；离线运行，无网络/遥测。
- 仅官方/自研方案：只使用现有 Rust 引擎、`.qj`/NWX1 自研格式与离线 SQLite；未复制 GPL 代码。

## 试跑与回退记录（基线数据驱动）
- 双键救援、距离代价、Seq2Seq 融合、跨句上下文、符号名、词条属性、下一词蒸馏、H2IX、多音字审计全部保留；
  `qpmen`→我们、`zhengfu`→政府/±、`gamma`→γ 等由 `v09279_upgrades.rs` 覆盖。
- 默认长句候选池 16→32：导致 `lexicon_lookup_regression` 的 `sidalingelei`→斯大林格勒 近音兜底被合成搭配挤出 Top40，已恢复 16。
- 句模型重排候选 8→16：导致 `zh_long_eval_v3` Top1 41→40，已恢复 8。
- 同音组重估首版按组内均值中心化并允许 +8% 整体抬权：使 斯大林+各类 等合成搭配抬权挤出 斯大林格勒，且 各类 12568→13573；
  改为以组内最高语料强度为基准、零证据不降权、会改写 Top1 的组整组跳过，修复 `incomplete_final_completion` 的 `gongyu`→公域 Top8 与 `lexicon_lookup_regression`。
- 最终口径下全部既有评测与 v0.9.278 源码同机持平（无退化），本轮价值体现在新增能力与回归防护、词库/索引体积与结构升级，而非命中率提升。
