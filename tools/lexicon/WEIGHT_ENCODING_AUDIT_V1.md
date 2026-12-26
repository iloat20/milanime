# 静态权重定点对数概率编码审计（v0.9.207 / revision 2.4.22）

## 目标与边界

本版本完成用户三条优先级中的 **③ 静态权重定点对数化与阈值版本化**：把原始词频
`raw_weight` 在离线构建期映射为定点自然对数概率存入 `.qj`，运行时直接使用，热路径
不再重复执行 `ln(1+weight)` 或任何二次压缩；所有以词频为单位的阈值同步换算到同一
编码域，并与编码版本绑定。词条数、词形、原始 `full.db` 构建源与 NWX1 / contextlm /
`.gram` 等下游资产保持不变。

## 编码契约：`log1p_milli_v1`

- 映射：`q = floor(1000 * ln(1 + max(0, raw_weight)) + 0.5)`，即 `1 nat = 1000`，
  与词格整句 `log_prob * 1000` 同尺度；负权重按 0 处理。
- 运行时读取：`log_score(q) = q / 1000`（自然对数分）；需要线性先验质量做归一化时
  `weight_mass(q) = exp(q / 1000) = 1 + raw_weight`。
- 版本常量集中定义在 `rust/vendor/msime-engine/src/weight_codec.rs`：
  `STATIC_WEIGHT_ENCODING_VERSION = 1`、`LOG_WEIGHT_SCALE = 1000`；
  `CandidatePolicy.weight_encoding_version` 引用同一常量，`engine.rs::init` 以
  `debug_assert` 校验策略与编码版本一致。
- `.qj` header 的 `reserved[0]` bit0（`QJ_FLAG_LOG_WEIGHT = 0x01`）标记新编码；读取端
  要求该位已置位，缺失时拒绝加载旧 raw 词库，避免把原始词频误当对数概率。META 同步
  写入 `weight_encoding = "log1p_milli_v1"` 与 `weight_scale = "1000"`。
- 构建源保持 `msime-pinyin.full.db` / IDXM 内的 raw 词频不变；只有供运行时 mmap 的
  `.qj` slot 存编码后的定点对数权重，构建脚本 `tools/build_qj_index.py` 在分组写入时
  编码并置标志位。

## 运行时改造点

| 位置 | 改造 |
|---|---|
| `lattice/decode.rs` | `edge_log_prob` 直接返回 `q / 1000`，删除 `ln(1+weight)`；词长奖励门控改为 `3434..6909`；词格碎片阈值 `9210` |
| `quanpin/dictionary.rs` | 简拼整句 DP 直接使用 `log_score`；`refine_sentence_segments` 改为对数差 `>= 1099` 且备选 `>= 7601` |
| `ime/personal_rerank.rs` | 候选静态分改 softmax，先减最大值防止指数溢出 |
| `nine_key.rs` | 完整读法 6 倍补偿改为 `+1792`（`round(1000*ln6)`） |
| `candidate_ranker.rs` | 新增 `static_log_score`（转发 `log_score`）与 `static_prior_mass`（转发 `weight_mass`） |
| `context_reranker.rs` / `engine/usage_store.rs` | 先验总质量、候选先验质量统一改用 `static_prior_mass`，与静态对数分同层相加 |
| `abbrev_phrase.rs` | 最低词频门槛 6909；三处 `ln(max(1,weight))` 改 `static_log_score` |
| `engine_policy.rs` | 策略阈值改为 6909 / 6399 / 3932 / 6909，并记录 `weight_encoding_version` |
| `engine.rs` 纠错变体 | 词典对词典比较用对数差：3 倍 `+1099`、不弱于一半 `-693`；涉及整句生成行（权重含词长奖励、非纯对数）保留原线性比较，避免误杀重复字母纠错 |
| `cuoyin.rs` | 常见词门槛 5707（raw 300），目标与首位差下限 `-1897`（15%） |

## 阈值迁移表（原始词频 → 定点对数域）

| 原始含义 | 原始阈值 | 编码阈值 `q` | 使用点 |
|---|---:|---:|---|
| 词长奖励门控下限 | 30 | 3434 | `lattice/decode.rs` |
| 词长奖励门控上限 / 常见词门槛 | 1000 | 6909 | `lattice/decode.rs`、`engine_policy.rs`、`abbrev_phrase.rs` |
| 词格碎片过滤 | 10000 | 9210 | `lattice/decode.rs` |
| 整句重切最低词频 | 2000 | 7601 | `quanpin/dictionary.rs` |
| 3 倍词频优势 | ×3 | +1099 | `dictionary.rs`、`engine.rs` |
| 2 倍 / 一半词频 | ×2 / ÷2 | ±693 | `engine.rs` |
| 混合补全门槛 | 600 | 6399 | `engine_policy.rs` |
| 混合两字兜底门槛 | 50 | 3932 | `engine_policy.rs` |
| 错音常见词门槛 | 300 | 5707 | `cuoyin.rs` |
| 错音相对首位下限 | 15% | -1897 | `cuoyin.rs` |
| 九键完整读法补偿 | ×6 | +1792 | `nine_key.rs` |

## 引用与一致性守卫

- Python `tools/build_qj_index.py` 的 `encode_log_weight` 与 Rust `weight_codec.rs` 使用
  同一舍入公式；新增 `tools/test_qj_weight_encoding.py` 校验编码、标志位与 META。
- 新增 Rust 集成测试 `rust/tests/fixed_log_weight_regression.rs`：断言编码契约
  （`q(1000)=6909`、`q(600)=6399`、`q(50)=3932` 等）以及排序器不再对已编码权重做二次
  `ln`。`qj_dictionary_lookup` fixture 同步写入 header flag 与 META 编码字段。
- `CandidatePolicy` 单测断言 `weight_encoding_version == STATIC_WEIGHT_ENCODING_VERSION`
  且各门槛等于 `threshold(raw)`。

## 资产与版本（revision 2.4.22 / versionCode 248 / v0.9.207）

- `.qj`：**19,208,188 B**（较 v0.9.206 +56 B，来自 META 新增字段），
  **346,195 keys / 414,507 slots**，SHA-256
  `e4ec3176a1e96e287eb9671db73083c07b6bfde5e38a18e2f00144317b527b78`。
- 运行时壳库 `msime-pinyin.db`：2,338,816 B，SHA-256
  `5f524123800e5cf81d90faa7ba919f038329b4cb8229cdf5bcb17034aadc50e9`（revision 元数据更新）。
- 构建源 `msime-pinyin.full.db.gz`：13,469,861 B，SHA-256
  `3607d5dd0606c4eccd36a164321e120415e8c09e209382142e0eabf78f43f2c5`（raw 词频未改，revision 元数据更新）。
- `msime-nextword.bin`：11,413,826 B / `1f94b30ad5603b99bceb32131062c6a1113c3314dbd34184e704ee0d0dd6f029`；
  contextlm、bigram、trigram、`.gram` 均不变。
- 数据版本：`DATA_VERSION = 2.4.22` / `DICT_CONTENT_ID = dict-v2_4_22`；
  `app/build.gradle.kts` versionCode 248 / versionName 0.9.207。

## 验证与评测

- Python：`python3 -m unittest discover -s tools -p 'test_*.py'` **49 项通过**（含新增
  `test_qj_weight_encoding.py`）。
- Rust：`cargo test` **156 项通过**（154 项既有 + 2 项新增定点对数回归）。
- Android：`:app:testDebugUnitTest` **294 项通过**；`scripts/verify-all.sh` 14 项全通过；
  `check_dict_manifest.py` 11 项资产一致；`check-privacy.sh` 7 项通过；Release 签名
  v2/v3 校验通过。
- 七套产品评测（正式重建词库，rerank on/off，与 v0.9.206 逐项一致）：

| 数据集 | cases | rerank=ON Top1/Top5/Top8 | rerank=OFF Top1/Top5/Top8 |
|---|---:|---:|---:|
| `zh_eval` | 62 | 51 / 53 / 53 | 51 / 53 / 53 |
| `zh_eval_reviewed` | 62 | 53 / 55 / 55 | 53 / 55 / 55 |
| `zh_eval_holdout` | 40 | 23 / 27 / 28 | 23 / 28 / 28 |
| `zh_long_eval_v1` | 100 | 73 / 87 / 88 | 73 / 87 / 88 |
| `zh_long_eval_v2` | 16 | 8 / 11 / 11 | 8 / 11 / 11 |
| `zh_long_eval_v3` | 64 | 42 / 51 / 54 | 42 / 51 / 54 |
| `typing_quality_failures` | 63 | 61 / 61 / 61 | 61 / 61 / 61 |

结论：离线一次性计算 `ln` 并用定点数存储、运行时直接读取，保持排序与评测结果完全
持平，同时去掉热路径上的重复对数压缩。由于 `.qj` 携带编码标志并拒绝旧词库，降级
必须同时回退代码与词库 revision；当前通过 `DATA_VERSION` 升级在首次启动时触发资产
重装。

## 构建产物

- `libmilanime.so`：**8,066,056 B**，SHA-256
  `fb7717dd63aaceb559fcebe84bfb900f8976ea88714c4bf7fa96dec87ed8936f`。
- Release APK：**41,986,554 B**，SHA-256
  `b95b1957b446314e09d26bffb707ea35b1c7cc6d25a2fefa3af04c0880c677a3`。