# v0.9.220 修复记录：上下文二级 charLM 不得凭 WFQ1 词频先验改写词库顺序

范围：用户截图反馈「输入框已有『你自己』，输入 `ma` 时首选『马』而非『吗』」。`versionCode 261` / `versionName 0.9.220`，`DICT_VERSION 2.4.27` 不变，沿用最早 debug 证书。

## 一、根因

- 静态词库 `ma` 权重「吗 191507 / 嘛 43820 / 骂 11680 / 马 9043 …」，无上下文首选为「吗」。
- `context_reranker::promote_by_charlm` 的二级证据公式为 `user_bonus + lm.score(context, word) + word_alpha * lm.word_log_prob(word)`，只对“首选已有观察到字符 bigram”的情况做门控，未要求被提升候选自身有观察到搭配。
- 上下文「你自己」末字「己」在 `msime-contextlm.bin` 中到「马」「吗」的 bigram 均未观察到（`己` 的 32 个后继里没有二者），`lm.score` 对全部单字候选相同；但 WFQ1 维基词频先验中「马」单字频次 10549 远高于「吗」的 219，于是「马」仅凭语料词频先验以超过 `lm_margin=0.4` 的优势把「吗」挤到第二。
- 与代码注释“只有含真实观察到字符搭配的候选才允许被二级模型提升”不符，也绕过了词库静态权重和一级 NWX1 的统一打分。

## 二、修复

1. `rust/src/context_reranker.rs::promote_by_charlm`：所有被二级字符模型提升的候选必须 `lm.has_observed_transition(context, candidate) == true`；WFQ1 仅作为已观察到搭配候选的校准先验，不再单独触发提首或压过词库顺序。已有 `leader_observed` 分支简化并入该统一门控。
2. 新增回归测试 `rust/tests/wanxiang_context_rules_regression.rs::pronoun_context_keeps_lexicon_leader_for_single_char_homophones`：断言无上下文与「你自己」上下文下 `ma` 首选均为「吗」，且候选顺序完全一致。
3. 修复 `scripts/run-eval.sh` 依赖的 5 个 example（`eval_baseline`、`host_dump`、`host_eval`、`lattice_probe`、`session_probe`）仍调用强制英文库 `prepare_runtime_paths` 导致评测入口失败的问题，统一改用 v0.9.219 引入的 `prepare_runtime_paths_without_english`。

## 三、验证

- 复现探针：`context_gram_probe` 对 `你自己 + ma → 吗` baseline 1/1 PASS（修复前 0/1 且首选为「马」）。
- 离线评测：`eval_baseline` 62 条 Overall Top1/Top5/Top8 = 42/47/47；`eval_engine` rerank on/off 均 51/53/53，与 v0.9.219 持平，无回归。
- Rust：`cargo test --offline` 全量 **159 项**通过（新增 1 项回归）。
- Python：**70 项**通过；`verify-all.sh` 全部门禁 OK（零网络/权限、JNI 对齐、词典单一真源、依赖来源、Qwen 管线、词库回归、Rust 源码指纹、Rust/JVM/Python 测试）。
- Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项通过。
- 隐私体检 `check-privacy.sh`：9 项全部 OK；APK 仅 arm64-v8a、零权限；签名 v2+v3，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。

## 四、资产与产物

- `libmilanime.so`：**8,531,120 B** / SHA-256 `c389aa37c018915968d7272392a3c625712f19a32b6dde70a065556e213de084`（仅此原生库随引擎修复变化；词库 2.4.27 全部资产字节与 v0.9.219 相同）。
- Release APK：**42,192,372 B** / SHA-256 `bb52e76b24996cc0e3229c54e07a490b56ba562109af416e0f948a759149c97d`（`versionCode 261` / `versionName 0.9.220`）。
