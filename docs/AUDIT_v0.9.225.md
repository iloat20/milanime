# v0.9.225 修复记录：保留「嗯嗯 / 嗯呢 / 嗯呐」3 条语气口语

范围：用户确认 v0.9.224 中因拼音校验移除的 `嗯嗯 / 嗯呢 / 嗯呐` 应保留。本轮通过词级审定读音覆盖让这 3 条合法入词，不修改引擎与 413 音节表。`versionCode 266` / `versionName 0.9.225`，`DICT_VERSION` 2.4.30 → **2.4.31**，沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、根因

- `嗯` 的 `pypinyin` 读音只有 `n / ng`，而输入法音节表 `syllables_413.txt` 只有 `en`、没有 `n / ng`；`_project_pinyin_matches` 逐字校验按 pypinyin 读音集合判断，导致 `en'en / en'ne / en'na` 被拒。
- 词库中已有 `polyphone_overrides.tsv`（词级审定读音覆盖）但此前为空，且逐字读音校验未消费它。

## 二、修复

1. `tools/lexicon/polyphone_overrides.tsv` 新增 3 条词级审定读音：`嗯嗯 en'en`、`嗯呢 en'ne`、`嗯呐 en'na`（约定「嗯」在 413 音节体系内按 `en` 输入）。
2. `tools/build_clean_lexicon.py::_project_pinyin_matches` 增加可选 `overrides` 参数：若词在 `polyphone_overrides.tsv` 中存在审定读音且与当前拼音键一致，则放行，不再受 pypinyin 默认读音集合限制；5 处调用点同步传入 `overrides`。
3. `tools/lexicon/daily_common_v3.tsv` 恢复 `嗯嗯 / 嗯呢 / 嗯呐` 3 条日常口语（`en en` / `en ne` / `en na`）。
4. 重建词库 `DICT_VERSION` 2.4.30 → **2.4.31**（414,870 → **414,873** 条）：新增 **3**、删除 **0**、既有词条权重变化 **0**、Top1 变化 **0**；`.qj` / 壳库 / `dict_manifest.json` / `DictManifestData.kt` 自动刷新；diff / regression 门禁 PASS（报告见 `docs/LEXICON_DIFF_2.4.31.md`、`docs/LEXICON_REGRESSION_2.4.31.md`）。
5. 回归测试并入 `rust/tests/lexicon_lookup_regression.rs::common_spoken_phrases_are_direct_top1_candidates`：`en'en`→嗯嗯、`en'ne`→嗯呢、`en'na`→嗯呐；`tools/test_build_clean_lexicon.py::test_common_lexicon_pinyin_matches_char_readings` 同步传入 `polyphone_overrides` 进行全 TSV 读音校验。

## 三、验证

- 行为复核：`en'en` 首选「嗯嗯」、`en'ne` 首选「嗯呢」、`en'na` 首选「嗯呐」。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.224 持平。
- Rust：`cargo test --offline` **163 项**通过；Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项、Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK；`check-release-signing.sh` 通过；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。

## 四、资产与产物

- `libmilanime.so`：不改 Rust 引擎（仅测试更新触发源码指纹重建），二进制与 v0.9.224 相同：**8,530,864 B** / SHA-256 `18193c06550d4f48457f5633cc3ad900721c9521050f7174dbcb5f863703845b`。
- `msime-pinyin.qj`：**19,221,204 B** / SHA-256 `ab8b960fc39db7b5821065484265691964df099f5f62828631b18935a998fac6`（META version 2.4.31）。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1，与 v0.9.224 相同）。
- Release APK：**41,332,524 B** / SHA-256 `7e882d54f1781dffc48681e7b8816f81680b639c9a695ec5d3654141a6c587fa`（`versionCode 266` / `versionName 0.9.225`）。
