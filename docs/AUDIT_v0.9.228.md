# v0.9.228 变更记录：取消 n/l 模糊音

范围：用户要求「取消 ln 的模糊音」。本轮将 n/l 从默认模糊音集合中移除，保留其余 11 组模糊音；无词库/模型资产变更。`versionCode 269` / `versionName 0.9.228`，`DICT_VERSION` 保持 **2.4.33**，沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、修改

1. `rust/src/engine_policy.rs`：`PRODUCTION_POLICY.fuzzy_rules` 移除 `fuzzy_rule::N_L`，默认模糊音由 12 组减为 11 组（zh/z、ch/c、sh/s、f/h、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang、un/ong）；策略单测同步断言精确等于 `fuzzy_rule::ALL & !fuzzy_rule::N_L`。
2. `rust/src/correction.rs`：宿主纠错变体的 `FUZZY_SINGLE` 同步移除 `('n', 'l')`（保留 `('f', 'h')`、`('r', 'l')`），避免非法拼音纠错路径继续生成 n/l 替换变体。
3. `rust/src/engine.rs`：锁定默认规则的单测更新为 11 组并排除 `N_L`；相关注释补充 v0.9.228 起取消 n/l。
4. 设置页与文案：`SettingsActivity.kt`、`Prefs.kt`、`NativeBridge.kt`、`strings.xml` 移除 n/l 列表项，明确「11 组模糊音、不含 n/l」。
5. 回归测试：
   - `rust/tests/fuzzy_pinyin.rs`：`sou` 仍通过 sh/s 模糊召回「手」；`ni` 不再召回 li 声母「里/理」，`ne` 不再召回 le「了」；
   - `rust/tests/typing_quality_regression.rs`：11 组模糊音覆盖简拼/混合简拼，补充 `ne`/`ni` 不得出现 n/l 模糊候选；同步调整 `ni'hao` 对 li 声母模糊词「利好/李昊」的旧断言；
   - `rust/tests/wanxiang_context_rules_regression.rs`：原 n/l 模糊保护测试改为验证取消后 `ne` 仅保留「呢」且不再出现「了」；
   - `rust/tests/candidate_usage_frequency_regression.rs`：`ni` 候选数由 n/l 扩充时的 40 调整为精确同音 10 个（候选上限仍不超过 40）；
   - `rust/tests/jianpin_prefix_regression.rs`：测试规则常量同步移除 `N_L`；
   - `app/src/test/java/com/milanime/FuzzyDefaultRulesV0996Test.kt`：锁定生产规则不含 `N_L`、共 11 组，文案说明不含 n/l。

## 二、验证

- 行为复核：
  - `ni` 前 10 候选：`你 / 尼 / 逆 / 拟 / 泥 / 腻 / 妮 / 匿 / 呢 / 溺`（无「里/理/李」等 li 声母候选）；
  - `ne` 前 2 候选：`呢 / 哪`（无「了」）；
  - `sou` 前 12 候选含 `手 / 受 / 收 / 首`（sh/s 模糊仍生效）；
  - `zongguo` 仍首选「中国」（zh/z 模糊仍生效）。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.227 持平。
- Rust：`cargo test --offline` **163 项**通过；Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项、Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK；`check-release-signing.sh` 通过；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。
- 词库无变更：`DICT_VERSION` 2.4.33、`msime-pinyin.qj` 与 `msime-contextlm.bin` 指纹与 v0.9.227 相同。

## 三、资产与产物

- `libmilanime.so`：本次改模糊策略与宿主纠错规则，**8,530,864 B** / SHA-256 `be3a4fd0cfa4a873c2e7045bcfbf85efc0fd59f38d909d6752d39fd8f35bc249`。
- `msime-pinyin.qj`：**19,229,752 B** / SHA-256 `6913bb494ffdda4730564a8af724fec1cac81b30808b59365089d44ab85b7e3a`（META version 2.4.33）。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1）。
- Release APK：**41,336,612 B** / SHA-256 `648a3aa69f338fe8efc34e296fa71172cee0855099aa4a215f7f3138425de57a`（`versionCode 269` / `versionName 0.9.228`）。