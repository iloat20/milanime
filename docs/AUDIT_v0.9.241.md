# v0.9.241 审计：漏中间元音与整词漏元音恢复

## 目标

继续推进「没有打全韵母就识别不了」：v0.9.240 只覆盖末音节直接前缀（`zhon'gu` → 中国），
但用户中途漏掉元音（`niho` → 你好、`zhnggu` → 中国、`shanghi` → 上海）和整词零元音缩写
（`zhng` → 中、`shng` → 上、`chng` → 成）仍识别不到，且容易退回到单字。

## 改动

### 1. 漏元音匹配与整词路径恢复（Rust 全拼引擎）

- `rust/vendor/msime-engine/src/pinyin/syllables.rs`
  - 新增 `syllable_matches_vowel_elision(canonical, typed)`：typed 必须是 canonical 的有序子序列、首字母相同、缺失 1~2 个字符且**全部为元音**（a/e/i/o/u/v），拒绝漏辅音或错位（如 `zon` 不能配 `zhong`）。
  - 新增 `syllable_matches_incomplete_prefix(canonical, typed)`：直接前缀（`ho` → `hong`）或上述漏元音匹配（`ho` → `hao/huo`）。
- `rust/vendor/msime-engine/src/dictionary/pinyin.rs`
  - `query_incomplete_prefix_exact_rows` 增补 `canonical_hint` 与 `expand_complete_segments`：未完成段用前缀/漏元音子序列匹配；已还原出的未完成输入（`zhon'gu`）可继续做前缀补全；从 canonical 推出的完整段收窄到自身与 hint，避免 `ni` 展开 `nian/ning` 组合爆炸。
  - 新增 `query_vowel_elided_path_exact_rows(raw, limit)`：把无撇号小写原始串按 1~4 段回溯切分（每段最长 6，单字母段只能是末段声母），每段允许前缀补全或漏元音匹配，路径必须实际使用过至少一次漏元音；路径上限 128、访问上限 4096，仅查精确整词行。已经完整的音节 chunk 不再参与漏元音匹配（避免 `dag` 的 `da` 被猜成 `diao` 抢走 `大狗`）。
- `rust/vendor/msime-engine/src/quanpin/dictionary.rs`
  - `query_series_with_typos`：当原切分全部是不完整前缀（`ni'ho` 的 `ho` 被补成 `hao`）时回退用原切分作为漏元音输入查询整词。
  - `lead_incomplete_multi_syllable_prefix`：兼容 canonical 自身就是未完成前缀的情况，并用 `syllable_matches_incomplete_prefix` 判断补齐整词。
  - 新增 `prepend_vowel_elided_path_candidates`：在 `query`/`query_into` 末尾把漏元音整词按词频前置；首位若本来就是原文照读的真实全拼（`jinti`、`gongyu`、`qin`），或原文被读成单字母/`zh`/`ch`/`sh` 声明简拼时才放行。仅接收比当前首位更重的词，不改已有强首选。
  - 回归保护：`lead_incomplete_multi_syllable_prefix` 回退要求 canonical 至少 2 段（修复 `sh` 单声母把单字排到「生活/上海」前的回归）；`query_incomplete_prefix_exact_rows` 已还原时只展开原始键入段（修复 `zengzon` 缓存 `zeng'zong` 被 `zon→zhong` 误匹配重排，导致 `zengzong` 的「曾总」掉下首位的回归）。

### 2. 评测集与回归测试

- `eval/zh_incomplete_final_v1.tsv` 54 → **61** 例，新增：
  `niho → 你好`、`zhnggu → 中国`、`shanghi → 上海`、`zhng → 中`、`zhngg → 中国`、`shng → 上`、`chng → 成`。
- 评测结果（release `eval_baseline`，对照 v0.9.240 基线）：
  - `zh_incomplete_final_v1`：Top1 43/54 → **50/61**，Top5/Top8 **61/61（100%）**；
  - `zh_typo_physical_v1`：378/560/596 → **398/579/613**（Top1 +20、Top5 +19、Top8 +17）；
  - `zh_modern_terms_v1` 112/117/118、`zh_surname_place_v1` 10/16/23、`zh_eval` 42/47/47、`zh_eval_holdout` 21/28/28 全部与基线持平，无回归。
- `rust/tests/incomplete_final_completion.rs` 增补漏元音整词、`sh` 首屏保护、`zengzong/zengzon` 精确首位保护断言，6/6 通过。

### 3. 版本

- `versionName 0.9.241` / `versionCode 282`；`DICT_VERSION` 保持 **2.4.36**（本轮纯引擎修复 + 评测扩量，词库不变）。
- 无新增权限/依赖，完全离线，仅全拼。

## 验证

- 目标回归测试 6/6；release 评测集全量复测无回归；`scripts/verify-all.sh`、release 构建、签名/隐私检查见发布记录。
