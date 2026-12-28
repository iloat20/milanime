# v0.9.227 修复记录：`deng'ji'l` / `deng'ji'le` 首选「等急了」

范围：用户截图反馈输入 `deng'ji'l` 时只出现「登记了」等候选、看不到「等急了」；补全到 `deng'ji'le` 后「等急了」排第三，前面是「登记了 / 登机了」。本轮修复混合末声母输入的整词过滤与口语权重。`versionCode 268` / `versionName 0.9.227`，`DICT_VERSION` 2.4.32 → **2.4.33**，沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、根因

1. `deng'ji'l` 属于「完整音节 + 末声母」混合输入：`rust/src/engine.rs` 的 `mixed_trailing_initial` 分支把「汉字数 == 输入段数」的纯汉字词（含三字词）统一套用了二字节词的 `MIN_MIXED_INITIAL_TWO_CHAR_WEIGHT`（raw 50 / q 3932）门槛。
   - 词库中 `deng'ji'le` 同键权重：`登记了` 100、`登机了` 26、`等急了` 15；后两者低于 raw 50，被整批筛掉，只剩 `登记了`。
2. 全拼 `deng'ji'le` 下，`等急了` 在基础词库仅 15，低于 `登记了`（100）与 `登机了`（26），因此只排第三。

## 二、修复

1. `rust/src/engine.rs`：混合末声母分支中的 raw 50 门槛改为仅对 `word_chars == 2` 生效；三字及以上同键整词不再受 raw 50 限制，改由既有 `MIXED_INITIAL_TWO_CHAR_QUOTA`（24 条）配额与 raw 600 尾部兜底控制数量。
2. `tools/lexicon/daily_common_v3.tsv` 补入 `等急了	deng ji le	日常口语`；重建后 `等急了` 权重 15 → **14,954**，`deng'ji'le` 同键 Top1 由「登记了」变为「等急了」；词条总数不变（415,040）。
3. 回归测试 `rust/tests/lexicon_lookup_regression.rs::common_spoken_phrases_are_direct_top1_candidates` 增加：
   - `deng'ji'le` 全拼首选「等急了」；
   - `deng'ji'l` 前 3 候选严格为 `等急了 / 登记了 / 登机了`。

## 三、验证

- 行为复核：
  - `deng'ji'l` → 前 6 候选：`等急了 / 登记了 / 登机了 / 等几年 / 登记日 / 登记人`；
  - `deng'ji'le` → `等急了 / 登记了 / 登机了 / 等几个 / 宕机了 / 登记册`。
- 词库 diff：新增 0、删除 0、权重变化 1（`等急了` +14,939）、Top1 变更 1（`deng'ji'le` 登记了 → 等急了）、降权 0；diff / regression 门禁 PASS（`docs/LEXICON_DIFF_2.4.33.md`、`docs/LEXICON_REGRESSION_2.4.33.md`）。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.226 持平。
- Rust：`cargo test --offline` **163 项**通过；Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项、Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK；`check-release-signing.sh` 通过；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。

## 四、资产与产物

- `libmilanime.so`：本次改 `engine.rs` 混合末声母过滤，**8,530,864 B** / SHA-256 `c67f0fb97e16dabb1aae27bb176f17ce70571d78870e8e42b261774a66c2bb64`。
- `msime-pinyin.qj`：**19,229,752 B** / SHA-256 `6913bb494ffdda4730564a8af724fec1cac81b30808b59365089d44ab85b7e3a`（META version 2.4.33）。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1，与 v0.9.226 相同）。
- Release APK：**41,336,580 B** / SHA-256 `edd6b0c8fc6d3019f44bf385957335ddcf2082394e36bfde824c409e9e9c562b`（`versionCode 268` / `versionName 0.9.227`）。
