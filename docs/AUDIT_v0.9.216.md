# v0.9.216 审计：白霜热词/Qwen 校准纳入构建 + 词库回归门禁 + 宿主策略归拢

## 1. 解决的问题

1. 白霜 `others.dict.yaml` 新增热词长期依赖手工日期 TSV（`rime_frost_hot_20261227.tsv`）与 `rime_frost_hotwords.tsv`，上游每天继续新增 weight=0 热词就会漏掉；旧权重映射把 `短会` 顶到 17,008、`小活` 顶到 19,972，抢占同音常用词 Top1。
2. Qwen v8~v12 补充/校准表是历史人工重跑冻结的结果：v12 曾出现 `伊斯` 10,090→2,492、`江户` 3,922→1,126 的过期问题，v10/v11 也仍停留在旧权重尺度；构建期没有任何一致性门禁。
3. `zh_eval` 只有 62 条，更新词库时 Overall 始终 51/53/53，无法反映词库变化；缺少固定的热词生存集/同音保护集与发布门禁。
4. `rust/src/engine.rs` 仍散落长整句精确优先、重复尾字母降级、混输整词权重门控、纠错探针稳定排序等宿主补偿，与上游能力边界不清晰。

## 2. 实现

### P0-1 白霜热词构建期自动识别
- `tools/build_rime_frost_base.py` 解析 `others.dict.yaml` 注释批次中的「新增：知乎热榜缺词」weight=0 行，写入基线库 `hotword_batches(batch_date,key,jp,value,pinyin,weight)`（31 个批次 2026-11-25~12-27，共 275 条）；新基线 `base-rime-frost-bd804bd.db.gz` 705,303 条 / 23,062,742 B / SHA-256 `1652ec0866e091e87b6ddab2174a71d5e1e2d42e7c7d934a4702ac87d9c46370`，lock 已同步。
- `build_clean_lexicon.py` 直接从基线 `hotword_batches` 读取热词；删除 `tools/extract_rime_frost_hotwords.py`、`tools/lexicon/rime_frost_hotwords.tsv` 及 lock 中旧 `rime-frost-hotwords`/`rime-frost-hot-v1`。
- 保守权重策略：`HOTWORD_MIN_ZIPF=2.0`（wordfreq 中文 zipf <2.0 丢弃）、`HOTWORD_MAX_WEIGHT=2000`（最终合并/override 后再压一次）、`HOTWORD_TOP1_PROTECT_MIN=200`（同键既有非热词 Top1 权重 ≥200 时 cap 到其 90%）。本次构建输出 `hotword_capped=20 hotword_ceiling=0`，275 条中运行时保留 240 条，最高权重 1,994（大所），不再有 17k/19k 级热词。

### P0-2 Qwen v12 确定性重算与一致性校验
- 新增 `tools/lexicon/check_qwen_calibration.py`：默认校验 `qwen_pipeline_fingerprint.json` 与当前白霜基线、level1、lock 中 Qwen 上游资产 SHA/tag、6 个管线脚本及 10 个已提交产物；传 `--qwen-dir`/`QWEN_DIR` 时额外完整重算比对。`rebuild-lexicon.sh` 开头与 `verify-all.sh` 3.4 均已接入；任何输入变化未重跑管线都会 fail-fast。
- 统一管线输出 `qwen_pipeline_fingerprint.json` 与 `qwen_pipeline_report.md`；`sources.lock.json` 补齐 `cs_ai.dict.yaml.gz` SHA 并纳入 `update_upstream_lexicon.py` 的 Qwen 资产列表。

### P0-3 Qwen v8~v12 统一可重跑管线
- 新增 `tools/lexicon/build_qwen_pipeline.py`：按 v8→v9→v10→v11→v12 顺序逐层构建仅含前面层的临时基线库，调用原 5 个脚本并生成各层 TSV/校准/审计与 `qwen_pipeline_report.md`；`--write` 写回 10 个产物并刷新指纹，默认 check 模式有差异退出 2。
- 本次统一重算结果：v8 294→292（删除已在基线的世界模型/思维链）、v9 758→757（模型幻觉）、v10 165→163（模型蒸馏/首字延迟），v10 校准表按新尺度重算（280 行更新 / 455 行删除，修正旧版 56k/40k/36k 虚高权重）、v11 763→755（8 条已在基线或过滤）且校准表 4→3 条（删除过期的 `量化 56508` domain-lift）、v12 校准 67 条与旧表**逐字节一致**。变更报告见 `tools/lexicon/qwen_pipeline_report.md`。
- `tools/update_upstream_lexicon.py` 改为调用统一管线：先写候选 lock、执行 `build_qwen_pipeline.py --write --base-db <新基线> --qwen-dir ...`，按 10 个 Qwen 产物哈希与基线/gram/tag 变化决定是否 bump `DICT_VERSION`；不再维护 pre-qwen 库与仅重跑 v12 的旧逻辑。

### P1-1 词库更新回归门禁
- `tools/lexicon_diff_gate.py`：新增高权重 Top1 方向判定——仅统计“旧 Top1 权重≥200 且新 Top1 更重”的抢占（旧热词保守降权后让位给原常用词不算回归）；新增 `--hotword-base` 排除白霜热词重标定对 dropped50 的干扰；报告 `docs/LEXICON_DIFF_2.4.25.md`。
- 固定回归集 `tools/lexicon/regression/hotword_survival.tsv`（短会/剪卡/落袋/马血/送样/玩赖/增粉/追觅）与 `homophone_protect.tsv`（驾驶↔家师、加码↔家马、国泰↔国台、包好↔报号、小伙↔小活、稳步↔吻部、触屏↔初平、表意↔表义）。
- 新增 `tools/lexicon/lexicon_regression_gate.py`：基于 `eval/lexicon_quality_v1.tsv` 计算 Top1/Top5/Top8、noise@8、繁体@8、生僻字率、热词生存集、同音保护集，并可对比旧库统计 Top1 位移与高权重 Top1 位移；默认门禁 top1≥0.93、top5≥0.98、noise@8≤0.05、生僻字率≤0.05、Top1 位移≤120、高权重位移≤10，已接入 `rebuild-lexicon.sh` 与 `verify-all.sh` 3.45。
- 本次 `docs/LEXICON_REGRESSION_2.4.25.md`：1000 例 Top1 950（0.95）、Top5 1000、Top8 1000、noise@8 0、生僻字率 0.0304、生存集 8/8、同音保护 8/8、Top1 位移 23/346,285 keys、高权重位移 0，PASS；`docs/LEXICON_DIFF_2.4.25.md` 414,778→414,745（删 33/权重变化 336；高权重被更重候选改写 0；排除热词重标定后 dropped50=190），PASS。

### P1-2 宿主/引擎补偿收敛
- 新增 `rust/src/host_policy.rs`，把 `engine.rs` 中仍保留的宿主策略集中为纯决策函数并逐项标注上游对应行为与保留理由：
  - 长整句（≥5 字）精确优先 `should_defer_fuzzy_when_exact` ← 上游 `quanpin::fuzzy_completion_order` 的 `yield_stand_in_sentence_to_fuzzy_rows` / `lead_whole_fuzzy_before_completion`（整句级仍待上游覆盖）；
  - 重复尾字母笔误 `has_doubled_tail_letter` / `is_repeated_extra_letter` ← 上游 `pinyin::typos`（宿主仍需把字面句降出主精确层）；
  - 混输/模糊整词权重门控 `fuzzy_whole_word_can_lead` / `should_defer_fuzzy_weighted` ← 上游原始行顺序 + `CandidatePolicy` 权重阈值（跨层比较保留差分）；
  - 纠错探针稳定排序 `sort_probe_nonfuzzy_first` ← 上游 `Session::display_snapshot` 顺序（只做非模糊前置且保持组内顺序）。
- `engine.rs` 删除重复定义并改为调用 `host_policy`；补 4 项 Rust 单测锁定差分边界。上游已覆盖的模糊整词前置判定继续删除/不再新增。

### 测试与文档
- 新增 `tools/test_lexicon_pipeline_tools.py`（4 项）与扩充 `tools/test_lexicon_diff_gate.py`（+3 项）；更新 `tools/test_build_clean_lexicon.py` / `test_build_rime_frost_base.py` 覆盖 `hotword_batches` 与保守权重。
- 同步更新 `README.md`、`tools/lexicon/SOURCES.md`、`app/src/main/assets/dict/licenses/rime-frost-NOTICE.md`。

## 3. 词库刷新结果（revision 2.4.25）

- 完整词库 **414,745 条**（单字 3,726 / 多字 411,019），较 v0.9.215 净减 33 条（移除 33 条低 zipf/低质量热词，保留 240 条热词）。
- `.qj` **19,214,684 B** / 346,285 keys / 414,745 slots / SHA-256 `5ac7a470b23304940d868ffa727977ef8c6a48e31eb2075deeeb46f408cfb5dd`；壳库 2,338,816 B / `ef3030afd79089c05152aa0e0a759b99ed7ba5ab2109af038002c0e0b5b0e605`；full.db.gz 13,475,017 B / `948683131c36386f1cc495066bb6735d454f5155ca7ac5145d93895cdfd4c9bf`；NWX1 11,413,958 B / `0002a2d2434177a5c432c2f00bbf8e2b21fc94c7056b6ae64ec2cbbdda18b701`；`dict_manifest.json` 1,812 B / `8aa8925d7746e14a320ac71cd3748192607526120f8156ba63fd73b64c049556`。

## 4. 验证与发布

- Android 单测 286 项、Rust 29 目标 160 项（含 `host_policy` 新增 4 项）、Python 64 项、JVM 自测 41 项、`verify-all.sh` 全部通过；`zh_eval` OVERALL 51/53/53 持平；隐私体检与 v2+v3 debug 证书签名通过。
- `libmilanime.so` 8,542,256 B / SHA-256 `96bbaeea47730911fead4a319e915ac64c5dd39a23eb74fb57db198812b067bb`。
- Release APK `milanime-v0.9.216.apk` **42,202,481 B** / SHA-256 `421577d9a67ce42bcfde1a9641e79c6cad9c2febeb3fd7e82fc753440725625b`（沿用最早 debug 证书 `e99ca024...3ba7`）。
