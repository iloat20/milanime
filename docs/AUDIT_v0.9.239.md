# v0.9.239 审计：单音节未打完韵母前缀优先 + 现代词/领域同音校准

## 目标

继续沿「拼音 + 词库」主线收尾第二批遗留，并补齐第三批可量化项：
1. 单音节未打完韵母输入里，模糊展开的高频字抢在直接前缀补全之前（如 `chon` 首屏是 从/纯/冲/寸/重…，「充」掉到第 8）；
2. 现代语境词/领域词缺失与同音词权重偏低（通义千问、胖东来、新型工业化未入库；干饭、风电被低频同音字压住）。

## 改动

### 1. Rust 全拼引擎（`rust/vendor/msime-engine/src/quanpin/dictionary.rs`）

- 新增 `lead_incomplete_single_syllable_prefix(result, raw)`：当输入是无分隔符、长度 ≥2、是有效音节前缀但不是完整音节（如 `chon`、`zhon`）时，把 `canonical_pinyin` 以键入串开头的直接前缀补全词条稳定前置；其余模糊展开/纠错备选保持原有词频顺序跟随。
- 原因：`chon` 的模糊规则会展开到 `cong/chun/cun`（从 412,357、纯 15,335、寸 5,686、存 3,919、村 2,950），原单音节按权重合并会把直接补全 `chong` 的 冲(6,622)/重(4,267)/充(2,060) 打散；修复后首屏顺序为 冲、重、充、从、纯…
- 不改变完整单音节（如 `si`、`ni`）的既有按权重与模糊合并策略；不改变多音节输入路径。
- 回归：`rust/tests/incomplete_final_completion.rs` 新增 1 项（3/3 通过）；`typing_quality_regression` 13/13 通过。

### 2. 词库（`DICT_VERSION 2.4.36`）

- 新增 `tools/lexicon/modern_common_v10.tsv`（`modern_v10` 来源，项目原创）：通义千问、胖东来、新型工业化、数智化（数智化旧库已有低权 53，重建后 15,980；其余 3 条新增）。
- 新增 `tools/lexicon/modern_domain_calibration_v10.tsv`（`modern-domain-calibration-v10`，权重下限）：干饭 346→18,000（高于同音 干翻 625）；风电 469→12,000（高于同音 疯癫 483）。
- 重建 415,074 → **415,077** 条（新增 3，删除 0，权重变化 3）；同键 Top1 变更 2 / 346,588 keys（`gan'fan` 干翻→干饭、`feng'dian` 疯癫→风电），高权重 Top1 改写 2，无降权 >50% 词条；diff gate **PASS**。
- 1000 例词库回归门禁：Top1 95.0%、Top5/Top8 100%、noise@8 0、热词 8/8、同音保护 8/8，**PASS**。
- 新增 `tools/test_modern_context_v10.py`（2/2 通过）与 `rust/tests/modern_context_v10.rs`（1/1 通过，真实词典/产品默认 10 组模糊音）。

### 3. 评测结果（最终引擎 + 2.4.36 词库，同口径对比 v0.9.238）

- `eval/zh_incomplete_final_v1.tsv`（51 例）：Top1 40/51、Top5 **51/51（100%）**、Top8 **51/51（100%）**；Top5 由 50→51（`chon` 的「充」进入前五）。
- `eval/zh_modern_terms_v1.tsv`（118 例）：Top1 **112/118（94.9%）**、Top5 **117/118**、Top8 **118/118（100%）**；Top1 由 110→112（干饭、风电）。
- `eval/zh_surname_place_v1.tsv`（23 例）：Top1 10/23、Top5 16/23、Top8 23/23（不变）。
- `eval/zh_typo_physical_v1.tsv`（800 例）：Top1 378、Top5 560、Top8 596（不变）。
- `eval/zh_eval.tsv`（62 例）：Top1 42、Top5 47、Top8 47（不变）；`zh_eval_holdout.tsv`（40 例）：Top1 21、Top5 28、Top8 28（不变）。
- 说明：原始 Session 口径下 `zh_modern_terms_v1` 仍有 `tishici/zimeiti/meilade` 3 例被纠错候选排在前面（产品宿主 `eval_snapshots` 路径已把它们过滤为 Top1）；`siyu/gongyu/duandao` 3 例为通用词与领域词并存时的分词/精确词优先（均在前 5），未在本轮为提高单集 Top1 而破坏通用词首选。

### 4. 版本

- `versionName 0.9.239` / `versionCode 280`；`DICT_VERSION 2.4.36`。
- 未新增权限/依赖，保持完全离线、全拼唯一方案、无个人词库。

## 验证

- `cargo test --offline --test incomplete_final_completion`：3/3 通过；`modern_context_v10`：1/1；`typing_quality_regression`：13/13。
- `rebuild-lexicon.sh`、lexicon diff/regression gate：PASS。
- `scripts/build-rust.sh`、`scripts/verify-all.sh`、release 构建、签名检查、隐私体检：见发布记录。
