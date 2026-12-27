# v0.9.221 修复记录：单音节高置信精确字不被不同音节模糊高频字接管

范围：用户截图反馈「输入框已有『你自己』，输入 `ne` 时首选『了』而非『呢』」。`versionCode 262` / `versionName 0.9.221`，`DICT_VERSION 2.4.27` 不变，沿用最早 debug 证书。

## 一、根因

- 输入 `ne` 精确音节词库仅有「呢 262461（及低频哪 1）」；候选「了 / 乐 / 勒」来自默认开启的 n/l 模糊音（`le` 表：了 1758342、乐 2975、勒 687）。
- 单音节主层内精确与模糊候选按引擎词频顺序竞争（v0.9.125 约定，保留 `si → 是` 的行为）；`了` 权重约为 `呢` 的 6.7 倍，vendor 同层排序把 `了` 放在首位，`candidate_ranker` 与上下文重排均不改变该顺序（上下文末字「己」对「呢/了」无观察到字符 bigram）。
- 结果是无上下文的 `ne` 与 `你自己 + ne` 都输出 `了 / 呢 / 乐 / 勒 / 哪`。

## 二、修复

1. `rust/src/host_policy.rs` 新增 `prefer_exact_single_over_fuzzy(exact_weight, fuzzy_weight)` 与 `FUZZY_SINGLE_TAKEOVER_FACTOR = 10.0`：仅在模糊候选频率高出精确首选至少一个数量级（对数权重差 `ln(10)`）时才允许模糊接管；`si → 是`（四 22625 vs 是 1799848，约 80 倍）保持原有行为。
2. `rust/src/engine.rs` 新增 `promote_confident_exact_single_syllable`：完整单音节输入且当前首选为模糊单字、候选池存在精确单字时，若策略判定保留精确，则把首个精确单字稳定移到首位。只重排既有候选，不改切分/召回。
3. 回归测试：
   - `host_policy` 单测覆盖 ne（6.7 倍保留精确）与 si（80 倍允许模糊接管）边界；
   - `rust/tests/wanxiang_context_rules_regression.rs::confident_exact_single_syllable_stays_first_over_fuzzy_neighbor` 断言无上下文与「你自己」上下文 `ne` 首选均为「呢」、仍召回「了」且顺序一致。

## 三、验证

- 行为复核：`ne` 输出 `呢 / 了 / 乐 / 勒 / 哪`（`呢` 精确、其余模糊仍可见）；`si` 仍首选 `是`（现有硬分层回归通过）。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 51/53/53，与 v0.9.220 持平。
- Rust：`cargo test --offline` 全量 **161 项**通过。
- Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项通过；Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK（含 Rust 源码指纹、词库回归门禁、Qwen 校准一致性）。
- 隐私体检 `check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零权限；签名 v2+v3，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。

## 四、资产与产物

- `libmilanime.so`：**8,532,400 B** / SHA-256 `dae9ea5aca1f67c27d6879132c6e86d8fe3e255e298121886fb5dfc3fe6e688f`。
- 词库 2.4.27 全部资产字节与 v0.9.220 相同。
- Release APK：**42,192,244 B** / SHA-256 `7c8ac3257cb26a249a0143d6d011a22c954e72ad0ff36092cac041d3febed4be`（`versionCode 262` / `versionName 0.9.221`，含 v0.9.220 的 charLM 上下文修复）。
