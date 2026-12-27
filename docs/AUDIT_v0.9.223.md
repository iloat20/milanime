# v0.9.223 修复记录：混合缩写 `ni'r'n` 打不出「你人呢」

范围：用户截图反馈输入 `ni'r'n` 时候选只有「利润率 / 你来了 / 你老了」等模糊音节结果，缺少「你人呢」。`versionCode 264` / `versionName 0.9.223`，`DICT_VERSION` 2.4.28 → 2.4.29，沿用最早 debug 证书。

## 一、根因

- `ni'r'n` 是「完整音节 `ni` + 声母 `r` + 声母 `n`」的混合缩写；引擎常规模糊路径按音节猜测，把 `ni'r'n` 展开成「利润率（li'run'lv）/ 你来了（ni'lai'le）」等模糊候选。
- 规范混合缩写路径需要词典能给出「你人呢（ni'ren'ne）」完整词条；但词库只收了「你呢 / 你们呢 / 他人呢 / 人呢」，缺少「你人呢」，组合层因此没有可提升的整词，候选栏只剩模糊候选。

## 二、修复

1. `tools/lexicon/daily_common_v3.tsv` 日常口语段补入 4 条 3 字常用短语：`你人呢`、`我人呢`、`他们呢`、`她们呢`（全拼分别为 `ni ren ne`、`wo ren ne`、`ta men ne`、`ta men ne`）。
2. 重建词库 `DICT_VERSION` 2.4.28 → **2.4.29**（414,745 → **414,749** 条，新增 4、删除 0、既有词条权重/Top1 零变化）；`.qj` / 壳库 / `dict_manifest.json` / `DictManifestData.kt` 自动刷新；diff / regression 门禁 PASS（报告见 `docs/LEXICON_DIFF_2.4.29.md`、`docs/LEXICON_REGRESSION_2.4.29.md`）。
3. 回归测试 `rust/tests/abbrev_phrase_regression.rs::colloquial_three_char_pronoun_phrase_is_composable`：
   - `ni'r'n` 首选「你人呢」（来源 `CAND_SOURCE_JIANPIN`，位于模糊候选之前），点选直接上屏并清空组字；
   - `ni'ren'ne` 全拼首选「你人呢」；`wo'r'n` 首选「我人呢」；`ta'men'r'n` 首选「他们呢」。

## 三、验证

- 行为复核：`ni'r'n` → `你人呢`；`ni'ren'ne` → `你人呢`；`wo'r'n` → `我人呢`；`ta'men'r'n` → `他们呢`。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.222 持平。
- Rust：`cargo test --offline` **162 项**通过；Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项、Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK；`check-release-signing.sh` 通过；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限；签名证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。

## 四、资产与产物

- `libmilanime.so`：本次不改 Rust 引擎，与 v0.9.222 相同：**8,530,864 B** / SHA-256 `18193c06550d4f48457f5633cc3ad900721c9521050f7174dbcb5f863703845b`。
- `msime-pinyin.qj`：**19,214,852 B** / SHA-256 `c263feaa437d9f184e2439c4cfafc32f23d8970089a3a3bd98b550ba4a59c6ef`（META version 2.4.29）。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1，与 v0.9.222 相同）。
- Release APK：**41,330,048 B** / SHA-256 `6cfecf7f320151284a763d2aa5ae4e48ebbb46cfe8a0807dc61d5eb587760795`（`versionCode 264` / `versionName 0.9.223`）。
