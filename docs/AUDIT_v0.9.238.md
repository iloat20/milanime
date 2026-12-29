# v0.9.238 审计：未打完韵母首屏召回 + 现代语境词校准 + 评测集扩量

## 目标

延续 v0.9.237 的拼音/词库优化，针对用户长期反馈的「没有打全韵母就识别不了」补齐引擎级根因，并用固定评测集锁定召回与排序，同时补入少量 2025-2026 高频现代词。

## 改动

### 1. Rust 全拼引擎（`rust/vendor/msime-engine/src/quanpin/dictionary.rs`）

- **末音节前缀补全不再被同音词稠密度拦截**：原逻辑只在 `exact_rows < 12` 时才查询 `query_prefix_sibling_rows`，`bei'ji`/`shi'jia` 这类已有十余个精确同音词的键完全不会生成 `bei'jing`（北京）/`shi'jian`（时间）补全；现在只要多音节输入被完整消费（`raw_letters == consumed_letters && len >= 2 && 全部音节完整`）就始终查询末音节扩展。
- **精确读音分层优先，补全词仅在明显更常用时插队**：`rows[0]` 始终是读音完全一致的最重同音词。其余精确同音词、末音节补全词：仅当补全词最大对数权重 ≥ 精确首选权重 + 500（约 1.65 倍词频，如 `bei'ji→北京`、`shi'jia→时间`、`zhong'gu→中国`）时，补全词才从第 2 位起与其余精确同音词按词频竞争；否则保持精确同音词分层在前（如 `da'yu` 的 `大约` 仅高 324，不打断精确词分层）。多音节续接长词（如 贝吉塔/大语言模型）仍接在同一音节块之后，不越级抢占。
- **稠密键不挤掉长词**：当键位词项稠密（精确 + 补全 ≥ 24 且总行数 ≥ 24）时，先保留前 24 个两字词，其余两字词与多音节长词一起按权重排序，占用 `原长度 + 3 - 24` 的补充槽位（保留 `手机上/手机号/游戏里` 等长词），不把单字兜底挤出 40 格词格；稀疏键仍将长词按权重排序后接在块后。
- **整词模糊替换/替补整句不再压过直接回答**：`yield_stand_in_sentence_to_fuzzy_rows` 将「末音节继续补几个字母、未跨音节」的补全词视为对键入读法的直接回答；启用 n/l、f/h 模糊音时 `ni'ha → ni'hao 你好` 排在 `历法` 等整词模糊替换前，词网格替补整句（「你哈」）在存在真实词条回答时让位。
- 新增 `rust/tests/incomplete_final_completion.rs`（真实词典、产品默认 10 组模糊音）：锁定 `beiji` 首位北极、北京进首屏且排在背记前；`shijia` 首位史家、时间进首屏；`zhonggu` 首位中古、中国进首屏；`shangha` 首位上海；n/l+f/h 开启时 `niha` 首位你好且排在历法前。`incomplete_tail_sentence_tests.rs` 同步新增两份 vendor 单测。回归保护：`da'yu` 精确首位 `大于` 与精确词分层不被略重的补全词打乱；`shou'ji` 稠密键仍可见 `手机上/手机号/游戏里` 且单字兜底保留。

### 2. 词库（`DICT_VERSION 2.4.35`）

- 新增 `tools/lexicon/modern_common_v9.tsv`（`modern_v9` 来源，项目原创）：团播 `tuan'bo`、深度求索 `shen'du'qiu'suo`、前置仓 `qian'zhi'cang`、基因编辑 `ji'yin'bian'ji`、山姆 `shan'mu`、智谱 `zhi'pu`。
- 重建 415,071 → **415,074** 条（新增 3，权重变化 3，删除 0）；同键 Top1 变更 1（`zhi'pu` 质朴 994 → 智谱 21449），高权重 Top1 改写 1，PASS。
- 1000 例词库回归门禁：Top1 95.0%、Top5/Top8 100%、noise@8 0、热词 8/8、同音保护 8/8，PASS。
- 新增 `tools/test_modern_context_v9.py`：锁定 6 个现代词在 full.db.gz 中存在且权重 ≥ 10000。

### 3. 评测扩量

- `eval/zh_incomplete_final_v1.tsv`：51 例未打完韵母/末音节前缀补全，原始引擎 `display_snapshot` Top8 **51/51（100%）**、Top5 50/51、Top1 40/51；冷启动探针 `niha→你好`(#1)、`beiji→北京`(#2)、`shijia→时间`(#2)、`zhonggu→中国`(#2)、`shangha→上海`(#1)。
- `eval/zh_modern_terms_v1.tsv`：118 例现代语境高频词，Top8 **118/118（100%）**、Top5 117/118、Top1 110/118。
- 诊断探针 56 例（含未纳入回归的 5 个难例，旧引擎 v0.9.237 → 新引擎）：Top1 37→40、Top5 45→50、Top8 47→51。
- 既有评测对比（同机，改动前 → 后）：`zh_eval` 62 例 Top1 42/Top5 47/Top8 47 不变；`zh_eval_holdout` 40 例 Top1 21/Top5 28/Top8 28 不变；`zh_typo_physical_v1`（800 例）Top1 372→378、Top5 558→560、Top8 594→596；`zh_surname_place_v1`（23 例）Top1 10/Top5 16/Top8 23。

### 4. 版本

- `versionName 0.9.238` / `versionCode 279`；`DICT_VERSION 2.4.35`。
- 未新增权限/依赖，保持完全离线、全拼唯一方案、无个人词库。

## 验证

- `cargo test --offline --test incomplete_final_completion`：2/2 通过。
- `rebuild-lexicon.sh`、`lexicon_diff_gate`、`lexicon_regression_gate`：PASS。
- `scripts/build-rust.sh` 重新交叉编译 `libmilanime.so` 并刷新指纹。
- `scripts/verify-all.sh`、release 构建、签名检查、隐私体检：见发布记录。
