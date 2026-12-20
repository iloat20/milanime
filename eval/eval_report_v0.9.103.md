# milanime v0.9.103 准确纠错：硬分层架构报告

- 版本：v0.9.103（versionCode 144），包名 `com.milanime`
- 日期：2026-12-20
- 目标：精确匹配候选永远不可被模糊音、补全、纠错、神经重排或累计频率覆盖；纠错只做附加召回。

## 1. 硬分层规则

候选来源标签与桶号（Rust 编码 → Kotlin `CandidateSources`）：

| 来源 | 含义 | 硬分层桶 |
|---|---|---|
| 0 | 精确全拼 | 0 |
| 1 | 简拼 | 0 |
| 8 | 行内上下文建议（日期/时间等） | 0 |
| 2 | 模糊音 | 1 |
| 7 | 补全/前缀 | 1 |
| 3 | 纠错 | 2 |
| 4/5/6/9 | 混输/联想/动态/前缀候选 | 3 |

展示顺序固定为 **精确+简拼+行内 → 模糊+补全 → 纠错 → 辅助**，桶内保持词频、上下文与神经重排顺序。

### Rust `msime-engine`

- `CANDIDATE_POOL_LIMIT = 96`：先收集最多 96 个去重候选，再硬分层截到 40，避免 vendor 列表里靠前的纠错/模糊行把精确候选挤出展示池。
- `candidate_layer` / `classify_candidate`：按原始输入、词条拼音、`corrected_from`、`sentence_association` 等字段判定 EXACT / JIANPIN / COMPLETION / PREFIX / FUZZY / CORRECTION / INLINE。
- `enforce_snapshot_layers`：稳定计数排序 4 个桶，同步重排 `sources` 与候选；在 `snapshot_of_into`、`rerank_snapshot_buf`、`apply_sentence_scores`、`refresh_snapshot`、`push_key_snapshot_with` 中调用。
- 短整句过滤改为“每桶最多保留一条整句联想”，防止 vendor 靠前的纠错整句挤掉精确整句。
- `apply_usage_order` 先比较兜底桶号，再比较累计选择次数，因此累计频率只能在同桶内改变顺序，不能跨桶覆盖精确候选。
- 模糊/纠错规则位掩码、代价表加权距离在 Kotlin 产品纠错层 `PinyinEditCost.kt` 中实现（当前纠错候选由 Kotlin 的 `PinyinCorrection` 生成），与 Rust 的候选来源分桶通过 JNI 来源标签联动。

### Kotlin / JNI

- `CandidateSources.kt`：新增 `COMPLETION=7`、`INLINE=8`、`PREFIX=9`，`ENCODE_PREFIX` 修复了来源常量名与内部编码字符常量的冲突；`layerOf` 与 `enforceQuota` 改为稳定分桶 + 配额溢出，`map/local/sources` 跟随词面同步重排。
- `PinyinCorrection.kt`：`RULE_TRANSPOSITION / NEIGHBOR / DELETION / INSERTION / FUZZY` 位掩码可逐类关闭；`variants()` 只生成已开启规则对应的变体；`correctionOrder(..., allowPromote)` 在已有精确/简拼/模糊/补全候选时只追加、不置顶。
- `ImeService.kt::appendCorrections`：按 `CandidateSources.hasHigherPriorityThanCorrection` 计算 `allowPromote`，存在更高优先级候选时纠错永不前移。
- `PinyinEditCost.kt`：加权 Wagner-Fischer 距离（含多字母模糊对，`zh/ch/sh ↔ z/c/s` 0.3、鼻音 0.2、`n-l/f-h/r-l` 0.3；普通替换 1.0、邻键 0.45、换位 0.4、删除 0.6、插入 0.7），规则掩码关闭后对应操作不可用或退化为普通替换；用于同启发式代价下的纠错精排。

## 2. 离线评测结果

测试数据为仓库内合成/词典样例，不含真实用户数据与真机数据。评测快照已用 v0.9.103 Rust 引擎重新导出。

| 数据集 | 口径 | Top1 | Top5 | Top8 | 命中率 Top1/Top5/Top8 |
|---|---|---:|---:|---:|---|
| `zh_eval.tsv`（62） | raw / product | 40 / 40 | 48 / 48 | 48 / 48 | 64.5% / 77.4% / 77.4% |
| `zh_eval_reviewed.tsv`（62） | raw / product | 41 / 41 | 49 / 49 | 50 / 50 | 66.1% / 79.0% / 80.6% |
| `zh_eval_holdout.tsv`（40） | raw / product | 20 / 20 | 24 / 25 | 26 / 27 | 50.0% / 62.5% / 67.5% |

关键样例变化（相对 v0.9.102 快照）：

- `nihkao`：旧 raw 首位是纠错整句「您靠」，新首位为「你好」（简拼桶），原始集 typo Top1 从 3/7 升至 4/7，Top5 5/7。
- `zhongguoo`：首位保持精确「中国哦」，「中国」仍在候选内但不再冒充精确首位。
- `zhonggou`（留出集）：raw 首位保持精确「中冓」，Kotlin 产品层把「中国」追加到第 3 位（idx=2），体现“只加不盖”。
- `lin'zi'han`（留出集）：首位由旧模糊「林子方」纠偏为精确「林子含」；这是精确桶提升、不是误改。
- 与 v0.9.101 产品层相比 Top1 下降（原始 42→40、复核 43→41、留出 23→20）：原因是旧实现会把高词频/神经分高的纠错候选前移到精确候选之前；硬分层后这部分前移被禁止，Top5/8 在复核集与留出集回补了部分纠错覆盖（留出 product Top8 26→27）。

### 干净输入误改率门禁

新增 `eval/clean_guard_baseline_v0.9.102.tsv`（原始+复核+留出快照中非 typo 行共 145 条）与 `scripts/check_clean_guard.py`：

```
clean_inputs=145 top1_changed=1 exact_fixes=1 mis_corrections=0 mis_rate=0.0000% threshold=0.10%
EXACT_FIX  zh_eval_holdout.tsv name lin'zi'han 林子方 -> 林子含 (桶 1→0)
CLEAN_GUARD=PASS
```

门禁检查候选来源桶号单调不降、存在精确桶时首位不得为低优先级桶、低优先级覆盖计为误改，默认阈值 0.1%。

## 3. 测试与性能

| 项目 | 结果 |
|---|---|
| Rust 全量测试（`cargo test --release --offline --lib --tests`） | 23 passed，0 failed |
| Kotlin 全量单测（`./gradlew testDebugUnitTest --offline`） | 53 个测试类、311 tests，0 failed / 0 errors / 0 skipped |
| 隐私体检 `scripts/check-privacy.sh` | 9 项全 OK：零权限、仅 arm64-v8a、无网络 URL/音频/震动残留 |
| APK 对齐与签名 | `zipalign -c 4` OK；debug 证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7` |
| 主机 `host_bench`（rerank=on, 500 轮） | `nihao` p50 226µs/p99 375µs；`zhongguo` p50 210µs/p99 307µs；`zhongguoo` p50 223µs/p99 304µs；`nihkao` p50 250µs/p99 409µs；均低于历史 host 基线 p50 426µs |
| 真机 Perfetto 端到端 <16ms | **BLOCKED**：当前执行环境无 Android 真机/模拟器，未伪造真机数据；需用户真机安装后用 `scripts/perf-baseline.sh` 复测 |

## 4. 原生库与 APK

- `libmilanime.so`（jniLibs）：7,733,008 B，SHA-256 `c87788873cdfc093327ebc91287eae9db2619f727451ff0482d17c91ef0720c8`；APK 内 strip 后 7,732,992 B，SHA-256 `32df5a2c0f6a12f9a7c35057af655141bdb6c2c8c415028463af28c6b37e0038`。
- `libmilanime_llm.so`：与 v0.9.101/102 同源预编译保持一致，SHA-256 `228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`（5,085,160 B）。
- `libtensorflowlite_jni.so`：SHA-256 `ac03d4398fef782eb004438bdf56f3e2cc240d99f00c17e0f6d6910f01e4ab63`（3,401,664 B）。
- Release APK：`Milanime-v0.9.103.apk`，77,747,662 B，SHA-256 `35f287435685bd7b1b84b62eb01775ed177e8187df5d29e8ec6ddd2ef4fedd43`。
- Debug APK：`Milanime-v0.9.103-debug.apk`，81,253,092 B，SHA-256 `465e224c1b64a43b89a8a2cc9c87f4c6424268481bd8817ef0f7b54f79a7275a`。

## 5. 主要改动文件

- Rust：`rust/src/engine.rs`、`rust/tests/hard_layer_correction.rs`（新）、`rust/tests/candidate_usage_frequency_regression.rs`、`app/src/main/jniLibs/arm64-v8a/libmilanime.so`
- Kotlin：`CandidateSources.kt`、`PinyinCorrection.kt`、`ImeService.kt`、`PinyinEditCost.kt`（新）
- 测试与评测：`HardLayerCorrectionV0103Test.kt`（新）、`ZhProductEvalTest.kt`、`eval/zh_product_snapshots*.tsv`、`eval/clean_guard_baseline_v0.9.102.tsv`（新）、`scripts/check_clean_guard.py`（新）、`eval/eval_report_zh_product.txt`
- 版本：`app/build.gradle.kts` → versionCode 144 / versionName 0.9.103

## 6. 已知限制与后续建议

- 本次未引入 TFLite 神经纠错模型或新的 4M Transformer reranker；现有句模型与神经重排保持默认开启，并且只能在桶内重排，不跨越硬分层边界。
- 纠错规则目前作用于 Kotlin 产品纠错层；Rust 侧负责候选来源识别、硬分层与展示池截断。若要把带回退的编辑距离下沉到 Rust 词典查询热路径，需要进一步改造 vendor 词典模糊查询接口。
- 无真机环境，Perfetto/端到端 16ms 预算仍待真机验证；当前仅有主机基准与 311 个 JVM 单测。