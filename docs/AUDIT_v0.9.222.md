# v0.9.222 变更记录：取消 WFQ1 维基词频先验

范围：按用户指令「取消 WFQ1 维基词频」彻底移除上下文语言模型中的 `WFQ1` 维基语料词频尾段、运行时打分与构建期统计；`versionCode 263` / `versionName 0.9.222`，`DICT_VERSION 2.4.28`（词条与权重 414,745 零变化），沿用最早 debug 证书。

## 一、变更

1. **资产剥离 WFQ1**
   - `tools/lexicon/build_context_charlm.py` 改为纯 CLM1 构建：删除 `jieba` 分词、SQLite 词库读取、`FNV-1a 64` 词频哈希表与 `WFQ1` 头/记录写入，`--lexicon-db` 参数同步移除；`scripts/rebuild-lexicon.sh` 不再传递该参数。
   - 重建 `app/src/main/assets/dict/msime-contextlm.bin`：**2,069,664 B → 921,440 B**（CLM1 前缀逐字节不变，只截去 1,148,224 B 的 WFQ1 尾段）；SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`。
   - `tools/lexicon/CONTEXT_CHARLM_V13.md` 更新为 v0.9.222 纯 CLM1 审计（5,778 篇、9.6M 汉字、3,323 前字上下文、101,147 条 bigram、7,381 unigram）。

2. **运行时移除 WFQ1 依赖**
   - `rust/src/context_charlm.rs`：删除 `WFQ_*` 常量、`word_count/word_off/word_total` 字段、可选 WFQ1 解析分支、`word_log_prob()` 与 `fnv1a64()`；解析器要求 CLM1 恰好结束于 unigram 段，旧 CLM1+WFQ1 资产直接拒绝（禁用二级 charLM，不静默沿用词频先验）。
   - `rust/src/context_reranker.rs`：删除 `DEFAULT_WORD_ALPHA`、`word_alpha` 参数与 `word_alpha * lm.word_log_prob(word)` 打分项；二级打分只保留 `user_bonus + lm.score(context, word)`；保留 v0.9.220 的 `has_observed_transition` 门控，确保没有观察到 bigram 的候选不会被提升。
   - `rust/src/engine.rs`：删除 `context_word_alpha` 字段、`MILANIME_CONTEXT_WORD_ALPHA` 环境变量与 `rerank_weighted` 传参。
   - 单测：`context_charlm::charlm_keeps_observed_transitions_and_rejects_legacy_wfq_trailer` 校验观察到搭配仍生效、旧 WFQ1 尾段被拒绝；`context_reranker` 现有测试同步移除 `word_alpha` 参数后全部通过。

3. **元数据、清单与文档同步**
   - `DICT_VERSION` 2.4.27 → 2.4.28；通过 `scripts/rebuild-lexicon.sh`（携带文章级语料）重建 `.qj`（META 2.4.28）、壳库、NWX1、contextlm，并自动刷新 `dict_manifest.json` 与 `DictManifestData.kt`。
   - 更新 `tools/lexicon/SOURCES.md`、`tools/lexicon/sources.lock.json`、`app/src/main/assets/dict/licenses/zhwiki-CC-BY-SA-NOTICE.md`、`README.md`。
   - 词库 diff / 回归门禁 PASS：414,745 条，增删/权重变化/Top1 位移均为 0；报告见 `docs/LEXICON_DIFF_2.4.28.md`、`docs/LEXICON_REGRESSION_2.4.28.md`。

## 二、验证

- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.221 持平。
- Rust：`cargo test --offline` **161 项**通过。
- Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项通过；Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK（含 Rust 源码指纹、词典单一真源、词库回归门禁、Qwen 校准一致性、零网络/隐私源码门禁）。
- `check-release-signing.sh` 通过；`apksigner verify` 证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。

## 三、资产与产物

- `libmilanime.so`：**8,530,864 B** / SHA-256 `18193c06550d4f48457f5633cc3ad900721c9521050f7174dbcb5f863703845b`。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1）。
- 词典版本 `2.4.28`（414,745 条，与 2.4.27 词条/权重零变化）；`msime-nextword.bin`、`msime-rerank.bin`、`sentence-model.safetensors`、`qwen14b-zh-hans.gram`、`msime-bigram/trigram.bin` 字节不变。
- Release APK：**41,329,756 B** / SHA-256 `205e412e7320ba716017596db4e9730e88caf0a657de05a0d30ce9951fa9f475`（`versionCode 263` / `versionName 0.9.222`）。
