# v0.9.242 审计：物理单键误触救援

## 目标

`zh_typo_physical_v1` 中大量高频整词因单个相邻键误触完全缺席首屏：`womeb→我们`、`yigw→一个`、`yinweu→因为`、`dqnshi→但是`、`supyi→所以`、`uaishi→还是`、`yinfi→因此`、`nave→那个`。本轮在不改词库、不新增权限的前提下加入有上限的物理误触救援。

## 改动

### 1. Rust 全拼引擎

- `rust/vendor/msime-engine/src/dictionary/pinyin.rs`
  - 新增 `query_complete_pinyin_variants_exact_rows(variants, limit)`：对候选串枚举 2~4 段完整音节切分（每段完整音节、路径总数上限 256），一次批量调用 `query_exact_segmentations_keyed_flat` 精确查整词；不递归进入模糊音/整句/联想。
- `rust/vendor/msime-engine/src/quanpin/dictionary.rs`
  - 新增 `prepend_physical_neighbor_typo_candidates`（在 `query`/`query_into` 末尾、漏元音恢复之后调用）：
    - 只对 4~12 位、无撇号、纯小写且**本身不是合法完整拼音**的输入触发（保护 `shijia`、`zengzong`、`gongyu` 等既有精确首位）；
    - 生成单键 QWERTY 相邻替换（`womeb` 的 `n→b`）与相邻换位（`jiusih`）两类变体，单次上限约 60 个、去重后批量查词；
    - 只接收词频权重 ≥9000 且高于当前首位的整词，最多补 4 条，按权重降序前置并去重；
    - 叠词漏一键保护：≤5 键且既有前 5 候选里存在「叠词漏一键」高频词（`xiexe→谢谢`）时跳过救援，避免 `xiede→写的` 抢走既有纠错层首位。

### 2. 评测结果（release `eval_baseline`，基线 v0.9.241）

| 评测集 | v0.9.241 | v0.9.242 |
|---|---|---|
| `zh_typo_physical_v1` | 398 / 579 / 613 | **551 / 695 / 720** |
| — neighbor | 96 / 138 / 144 | **179 / 195 / 196** |
| — transpose | 99 / 131 / 138 | **169 / 190 / 193** |
| `zh_incomplete_final_v1` | 50/61, 61/61, 61/61 | 50/61, 61/61, 61/61 |
| `zh_modern_terms_v1` | 112/117/118 | 112/117/118 |
| `zh_surname_place_v1` | 10/16/23 | 10/16/23 |
| `zh_eval` | 42/47/47 | 42/47/47 |
| `zh_eval_holdout` | 21/28/28 | 21/28/28 |
| `zh_msime_0_11_regressions` | 3/12/12 | 3/12/12 |

- 所有既有评测集完全持平，无回退。
- 延迟：p50 9.1ms / p95 47.4ms / p99 86.1ms / max 184.2ms（800 例混合评测，含词典加载后查询；后续可按需加缓存）。

### 3. 回归测试

- 新增 `rust/tests/physical_typo_rescue.rs`：`physical_neighbor_and_transpose_rescue_high_frequency_words`、`physical_rescue_keeps_valid_full_pinyin_leaders`；与 `incomplete_final_completion.rs` 6 项共 8 项通过。

### 4. 版本

- `versionName 0.9.242` / `versionCode 283`；`DICT_VERSION` 保持 **2.4.36**（本轮纯引擎修复，词库不变）。
- 无新增权限/依赖，完全离线，仅全拼。

## 验证

- 目标回归测试通过（`correction_probe_regression` 11 项、`physical_typo_rescue` 2 项）；release 评测全量复测无回归；`scripts/verify-all.sh` 全绿；release 构建、签名/零权限隐私检查通过。
