# 词典来源、许可说明与覆盖审计基准

现行运行时词典由 `scripts/rebuild-lexicon.sh` 从不可变白霜基线（`sources.lock.json` 登记，当前 `sources/base-rime-frost-bd804bd.db.gz`，上游 `bd804bd`）经 `tools/build_clean_lexicon.py` 统一清洗/校准生成，输入包括基线与 `sources.lock.json` 登记的原创 TSV、Qwen v7/v8~v12 统一管线产物。旧审计/补全脚本（`audit-dict-coverage.py`、`merge-common-lexicon.py`、`merge-rime-ice.py`、`build-english-tail-index.py`、`gen_english_common.py`、`build_english_shell_db.py`）已在 v0.9.219 删除，需溯源请查 git 历史。不引入有版权争议的商业词库（搜狗仅用于缺失词发现，不导入原始权重）。

## 现行产物（DATA_VERSION 2.4.36 / 2026-12-29）

- `surname_place_calibration_v1.tsv`：项目原创多音姓氏/易错地名精确落位表（`exact-surname-place-v1` 来源，不参与 wordfreq 求值）。
- `modern_common_v9.tsv`：项目原创现代语境补词表（`modern_v9` 来源；团播/深度求索/前置仓/基因编辑/山姆/智谱）。
- `modern_common_v10.tsv`：项目原创现代语境补词表（`modern_v10` 来源；通义千问/胖东来/新型工业化/数智化）。
- `modern_domain_calibration_v10.tsv`：现代高频同音词权重下限校准（`modern-domain-calibration-v10` 来源；干饭、风电）。

| 文件 | 规模 | SHA-256 | 说明 |
| --- | --- | --- | --- |
| `tools/lexicon/msime-pinyin.full.db.gz` | 13,487,828 B / 415,077 条（单字 3,737 / 多字 411,340） | `eb4bd741e62f2b63389a3a9b4c7a7fcfea13f6f57e3a4a14d7298bf1b808259d` | 完整 SQLite 构建源（不进 APK） |
| `app/src/main/assets/dict/msime-pinyin.qj` | 19,231,004 B / 346,588 keys | `ee0269064a0656d615b8b5671f709ff4bca3a153e1e9402fee12fefd43a25616` | 青简只读 mmap 词典（META version 2.4.36） |
| `app/src/main/assets/dict/msime-pinyin.db` | 2,338,816 B | `91ab235d8db2b0e641d130dfe5ffa493b78eb5b9e0b1b50656234b7d37d2b2f2` | 最小 schema 壳库（含快捷短语表结构） |
| `app/src/main/assets/dict/dict_manifest.json` | 1,499 B | `571caaeb545075dc6cf78ca70b12a153b777bbdbc25a2731e61a8abf8a09c5f4` | 9 个运行时资产 + manifest 自身指纹（+ `DictManifestData.kt` 自动生成） |
| `msime-nextword.bin` | 11,416,408 B | `cdb5554f6ad39c94606cc472ca1d2560e6a8d86a6acda9bea6e18115ad53048e` | NWX1 下一词索引 |
| `msime-contextlm.bin` | 921,440 B | `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c` | 纯 CLM1 字符 bigram 模型（v0.9.222 移除 WFQ1 词频尾段） |
| `msime-rerank.bin` | 36,944 B | `4c326243b1c04d37e037199ddbeb5506caba110ed574cb5de93bbb86212e7bee` | int8 重排权重（本轮不变） |
| `sentence-model.safetensors` | 4,486,280 B | `86ac529510cb3b4968a5e6ade83ec8080f5b34a0a681e75c362accbbd387d1c1` | 整句重排模型（本轮不变） |
| `qwen14b-zh-hans.gram` | 11,935,788 B | `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d` | rime-qwen-freq v0.4.1 octagram（MIT） |
| `msime-bigram.bin` / `msime-trigram.bin` | 各 6,000,016 B | 见 manifest | 中文维基词序列统计（CC BY-SA 4.0） |

`msime-english.db` 与 `msime-scowl_Copyright.txt` 已于 v0.9.219 移除，引擎改为可选英文库；`DICT_VERSION` 2.4.29 补入 4 条日常口语 3 字短语（你人呢 / 我人呢 / 他们呢 / 她们呢），词条 414,745→414,749，既有词条权重与 Top1 零变化（diff/regression gate 均 PASS）。

## 文件清单

| 文件 | 用途 | 规模 | 来源 / 许可 |
| --- | --- | --- | --- |
| `level1_3500.tsv` | 一级常用字基准（含参考拼音） | 3500 字 | 国务院《通用规范汉字表》国发〔2013〕23号 |
| `finance_stock_lexicon.tsv` | 金融/股票/基金/财报/宏观/热门公司词表 | 761 条 | 本项目原创整理 |
| `common_words_benchmark.tsv` | 常用双/三/五字词基准（按词频排序） | 30000 词 | `wordfreq` 中文高频词表（MIT / Apache-2.0） |
| `idioms_benchmark.tsv` | 四字成语基准（按词频排序） | 29502 条 | `pwxcoo/chinese-xinhua`（MIT） |
| `modern_common_v8.tsv` | 现代热词（AI/科技/办公/金融/出行等） | 1066 条 | 本项目原创整理 |
| `idioms_common_v1.tsv` | 常用成语 | 486 条 | 由 `idioms_benchmark.tsv` 清洗派生 |
| `supplement_common.tsv` | 历史人工补入词条 | 48 条 | 本项目整理（仅历史参考） |
| `common_lexicon.tsv` / `finance_stock_lexicon.tsv` / `supplement_common_v2.tsv` | 现行项目原创词表（`sources.lock.json` 登记） | — | 本项目原创，随 GPL-3.0 分发 |
| `sources/base-rime-frost-bd804bd.db.gz` | 不可变白霜基线（含 `hotword_batches` 275 条与 `hotword_qwen_signals`） | 23,052,650 B | `gaboolic/rime-frost`（GPL-3.0），署见 `licenses/rime-frost-NOTICE.md` |
| `raw/` | 原始下载件（HTML / tgz / json），供复现核对 | — | 见各子文件 |

## 复现方式

```bash
pip install pypinyin wordfreq
bash scripts/rebuild-lexicon.sh              # 校验 Qwen 指纹 → 重建 full.db.gz / .qj / 壳库 / NWX1 → 生成清单 → diff/regression gate
python3 tools/lexicon/check_qwen_calibration.py   # 指纹门禁（设 QWEN_DIR 时可完整重算比对）
python3 tools/update_upstream_lexicon.py --check-only   # 0=已最新；2=有上游更新
```

## 读音与权重策略

- 单字读音优先沿用词典既有条目；缺失读音以基准参考拼音 / pypinyin 补缺。
- 白霜 `others.dict.yaml` 的 weight=0 热词由 `build_rime_frost_base.py` 按注释批次写入基线库；`build_clean_lexicon.py` 构建期自动识别：默认按 wordfreq zipf≥2.0、单条上限 2000、同键既有非热词 Top1≥200 时 cap 到 90%；Qwen 多源共识（≥2 源且 raw_max≥100 取 max(wordfreq, Qwen)，≥2 源且 raw_max≥1000 豁免 zipf 阈值）才抬权。
- Qwen v8~v12 补充/校准由 `tools/lexicon/build_qwen_pipeline.py` 统一重算并写 `qwen_pipeline_fingerprint.json`；`check_qwen_calibration.py` 校验脚本、基线、上游资产与产物一致。
- 幂等：重复运行不新增重复条目，**绝不下调任何既有条目权重**；仅在有实际写入时执行 VACUUM / ANALYZE，保持产物页与哈希稳定。

## 已知剩余缺口（有意不补）

- 繁体 / 异体 / 同义词变体（如「连结/报导/部份/帐号/想像/藉口/随著/反覆」对应库内已有简体标准形）。
- 音译人名片段（克斯/卡斯/伯格/勒斯/巴里…）与数量短语碎片（万美金/万公顷/一个多/日起…）。
- `idioms_benchmark.tsv` 中大量生僻/书面成语未回写：与「四字及以上仅保留权重 ≥500」的裁剪策略一致，仅在基准中统计覆盖率。

## 版本历史（已压缩）

| 版本 / DATA_VERSION | 关键变化 |
| --- | --- |
| v0.9.223 / 2.4.29 | 日常口语补词：新增「你人呢 / 我人呢 / 他们呢 / 她们呢」，修复 `ni'r'n` 打不出「你人呢」；词条 414,745→414,749，既有词条权重/Top1 零变化 |
| v0.9.222 / 2.4.28 | 取消 WFQ1 维基词频先验：`msime-contextlm.bin` 只保留纯 CLM1 字符 bigram（2,069,664→921,440 B），运行时移除 `word_alpha`/`MILANIME_CONTEXT_WORD_ALPHA`/`word_log_prob`；词条零变化 |
| v0.9.219 / 2.4.27 | 移除 `msime-english.db` 与 SCOWL 许可资产，引擎可选英文库；版本 bump 触发重装清理；词条 414,745 零变化 |
| v0.9.217 / 2.4.26 | 基线内嵌 Qwen 多源信号，热词共识权重；414,745 条；`.qj` 19,214,684 B（现版本号字符串已更新） |
| v0.9.216 / 2.4.25 | 白霜 275 条热词自动纳入构建、Qwen v8~v12 统一可重跑管线、diff/regression 门禁、`host_policy.rs` 归拢 |
| v0.9.215 / 2.4.24 | `DICT_VERSION` → manifest/Kotlin 单一真源，Rust 从 `.qj` META 读取代次，`update_upstream_lexicon.py` 自动同步 |
| v0.9.214 / 2.4.23 | 刷新白霜基线 `e69c8d9`→`bd804bd`，Qwen v0.4.1 校准重跑 |
| v0.9.147–v0.9.213 / 2.2.0–2.4.22 | 切换白霜词库、Qwen v8~v12 扩充与校准、octagram `.gram` 接入、NWX1/contextlm 扩容、自动权重与定点 log 权重编码；详细记录见 git tag 与 `docs/AUDIT_ARCHIVE_v0.9.209-217.md` |
| v0.9.139–v0.9.146 / 2.0.55–2.1.22 | 词库质量重建与锁文件、白霜前基线；详见 `COVERAGE_REPORT.md` 与 git 历史 |

旧版逐条审计数据（v0.9.139–v0.9.217 的 388 行历史段落）已压缩为上表；需要原始数字请查 git 历史与对应 tag。现行覆盖率摘要见 `COVERAGE_REPORT.md`。
