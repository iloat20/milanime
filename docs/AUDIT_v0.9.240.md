# v0.9.240 审计：多音节未打完韵母补齐整词

## 目标

继续修复「没有打全韵母就识别不了」的多音节场景：输入 `zhon'gu` / `zhongu` / `zhonguo` 时，
音节切分把第一个未完成音节补成 `zhong`，与后面的完整音节 `gu` 组成 `zhong'gu`，
命中的是中古/终古等短词；真正的高频整词「中国」（`zhong'guo`，第二音节也漏了韵母）不在结果里。

## 改动

### 1. Rust 全拼引擎

- `rust/vendor/msime-engine/src/dictionary/pinyin.rs`
  - 新增 `query_incomplete_prefix_exact_rows(segments, limit)`：对 2~4 段、每段长度 ≥2、全部是合法音节前缀、至少一段未完成的输入，按 `intact_pinyin_list()` 逐段展开完整音节并枚举组合（组合数上限 64），再用 `query_exact_segmentations_keyed_flat` 精确查整词行；避免单字母简拼段造成组合爆炸。
- `rust/vendor/msime-engine/src/quanpin/dictionary.rs`
  - 新增 `typed_incomplete_segments(raw, canonical)`：从原始键入串（带分隔符按 `'` 切；无分隔符时按各标准音节前缀回溯拆分）还原每段未完成前缀，要求各段 ≥2 字母、至少一段漏韵母、逐段拼接等于原键入字母。
  - `query_series_with_typos` 命中条件时查询补齐整词并入当前行池，按词频排序（中国 139788 vs 中古 946）。
  - 新增 `lead_incomplete_multi_syllable_prefix`：在 `query`/`query_into` 末尾把 canonical 各音节都以对应键入前缀开头的补齐整词按词频稳定前置；完整拼音（所有音节完整）不触发，保留 `bei'ji → 北极` 等精确首位规则。
- 影响面：仅多音节、各段 ≥2 字母且经还原后存在漏韵母前缀的输入；完整全拼、`da'yu` 等精确优先路径不变；`shangha` 等原有未完成末音节路径经回归一致。

### 2. 评测集

- `eval/zh_incomplete_final_v1.tsv` 51 → **54** 例，新增：
  - `zhon'gu` → 中国
  - `zhongu` → 中国
  - `zhonguo` → 中国
- 最终（debug 验证，release 构建后复测）：Top1 40/54 → **43/54**、Top5 **54/54（100%）**、Top8 **54/54（100%）**。
- 既有评测无回退：`zh_modern_terms_v1` Top1 112/118、Top5 117/118、Top8 118/118；`zh_surname_place_v1` 10/16/23；`zh_typo_physical_v1` 378/560/596；`zh_eval` 42/47/47；`zh_eval_holdout` 21/28/28；`zh_msime_0_11_regressions` Top5/Top8 12/12。

### 3. 回归测试

- `rust/tests/incomplete_final_completion.rs` 新增 `multi_syllable_incomplete_finals_complete_to_whole_word`，覆盖 `zhon'gu` / `zhongu` / `zhonguo` 首选「中国」；测试总数 4/4 通过。
- 单音节前缀回归（`chon` 充进前五且先于模糊展开「从」）、既有未打完韵母回归（北极/史家/中古精确首位保持）继续通过。

### 4. 版本

- `versionName 0.9.240` / `versionCode 281`；`DICT_VERSION` 保持 **2.4.36**（本轮纯引擎修复 + 评测扩量，词库不变）。
- 无新增权限/依赖，完全离线，仅全拼。

## 验证

- debug 目标测试与全部中文评测集已通过；release 构建、`verify-all.sh`、签名/隐私检查见发布记录。
