# v0.9.229 变更记录：取消 f/h 模糊音

范围：用户要求「取消 fh 的模糊音」。本轮将 f/h 从默认模糊音集合中移除，保留其余 10 组模糊音；无词库/模型资产变更。`versionCode 270` / `versionName 0.9.229`，`DICT_VERSION` 保持 **2.4.33**，沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、修改

1. `rust/src/engine_policy.rs`：`PRODUCTION_POLICY.fuzzy_rules` 移除 `fuzzy_rule::F_H`，默认模糊音由 11 组减为 10 组（zh/z、ch/c、sh/s、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang、un/ong）；策略单测同步断言精确等于 `fuzzy_rule::ALL & !fuzzy_rule::N_L & !fuzzy_rule::F_H`。
2. `rust/src/correction.rs`：宿主纠错变体的 `FUZZY_SINGLE` 同步移除 `('f', 'h')`，仅保留 `('r', 'l')`，避免非法拼音纠错路径继续生成 f/h 替换变体。
3. `rust/src/engine.rs`：锁定默认规则的单测更新为 10 组并排除 `F_H`；诊断开关 `MILANIME_NO_EXTENDED_FUZZY` 简化为仅剔除已保留的 `R_L`。
4. 设置页与文案：`SettingsActivity.kt`、`Prefs.kt`、`NativeBridge.kt`、`strings.xml` 移除 f/h 列表项，明确「10 组模糊音、不含 n/l、f/h」。
5. 回归测试：
   - `rust/tests/fuzzy_pinyin.rs`：`fang` 不再召回 h 声母「航/行」；`sou` 仍通过 sh/s 模糊召回「手」；`ni`/`ne` 继续保持 n/l 关闭；
   - `rust/tests/typing_quality_regression.rs`：同步改为 10 组模糊音；补充 `fang` 不得出现 h 声母候选；`ni'hao` 因取消 f/h 不再生成「你发哦」，多字词基线由 24 调整为 23，并将「你发哦」列入垃圾候选断言；
   - `rust/tests/jianpin_prefix_regression.rs`：测试规则常量同步移除 `F_H`；
   - `app/src/test/java/com/milanime/FuzzyDefaultRulesV0996Test.kt`：锁定生产规则不含 `N_L`/`F_H`、共 10 组，文案说明不含 n/l、f/h。

## 二、验证

- 行为复核：
  - `fang` 不再出现 `航/行` 等 h 声母候选；
  - `sou` 仍召回 `手/受/收/首`（sh/s 模糊生效）；
  - `zongguo` 仍首选「中国」（zh/z 模糊生效）；
  - `ni` 前 10 候选仍为 `你 / 尼 / 逆 / 拟 / 泥 / 腻 / 妮 / 匿 / 呢 / 溺`，`ne` 为 `呢 / 哪`（n/l 保持关闭）。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.228 持平。
- Rust：`cargo test --offline` **163 项**通过；Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项、Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK；`check-release-signing.sh` 通过；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。
- 词库无变更：`DICT_VERSION` 2.4.33、`msime-pinyin.qj` 与 `msime-contextlm.bin` 指纹与 v0.9.228 相同。

## 三、资产与产物

- `libmilanime.so`：本次改模糊策略与宿主纠错规则，**8,530,864 B** / SHA-256 `896e1072f821e245cd29715d945235a2b80b26bdb8183e96f8e5cceaca207ff0`。
- `msime-pinyin.qj`：**19,229,752 B** / SHA-256 `6913bb494ffdda4730564a8af724fec1cac81b30808b59365089d44ab85b7e3a`（META version 2.4.33）。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1）。
- Release APK：**41,336,656 B** / SHA-256 `64f4ebff4091b53c0ab3533a789c2fabd0c82dc44de9bb8f326fb72e07217fe2`（`versionCode 270` / `versionName 0.9.229`）。