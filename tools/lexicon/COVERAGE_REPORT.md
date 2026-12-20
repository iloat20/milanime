# 拼音词典覆盖审计与补全报告（milanime / msime-pinyin.db）

数据版本：`data_revision = 2.0.47`（引擎读取的 `format_version` 仍为 `1`，未改动）
审计脚本：`scripts/audit-dict-coverage.py`
基准与来源：见 `tools/lexicon/SOURCES.md`

## 1. 产物路径

| 类别 | 路径 |
| --- | --- |
| 审计/补全脚本 | `scripts/audit-dict-coverage.py` |
| 基准生成脚本 | `tools/lexicon/build_benchmark.py`、`tools/lexicon/fetch_benchmark.py` |
| 一级字基准 | `tools/lexicon/level1_3500.tsv`（3500 字） |
| 常用词基准 | `tools/lexicon/common_words_benchmark.tsv`（30000 词） |
| 成语基准 | `tools/lexicon/idioms_benchmark.tsv`（29502 条） |
| 实际补入词条 | `tools/lexicon/supplement_common.tsv`（48 条：4 双字词 + 6 三字词 + 38 成语） |
| 补全前快照 | `tools/lexicon/backup/msime-pinyin.before.db` |

## 2. DB 前后对比

| 指标 | 补全前 | 补全后 |
| --- | --- | --- |
| 文件大小（字节） | 40,509,440 | 40,509,440（净增 0；+49 条目落入既有空闲页，VACUUM 后体积未增） |
| SHA-256 | `8af9648cb814d154e86bb3888017adeb0cc6f0ac5ad489ba27b1bd9260a7522b` | `1747f4e08b176bfa7e3156e94e6353568c223acf50de0c02f39b3c9370be0e64` |
| 词条行数 | 581,431 | 581,480（**新增 49**） |
| 表数量 | 184 | 184 |
| `PRAGMA integrity_check` | ok | ok |
| 删除既有条目 | — | 0 |
| 下调既有权重 | — | 0 |
| 提权既有条目 | — | 0 |

新增 49 条 = 1 条多音字读音（`哼` 补 `hng`）+ 10 条常见词 + 38 条成语。
镜像已同步（SHA 与主库一致）：
- `mtmp/dict_reg/msime-pinyin.db`
- `mtmp/msime/user/dictionaries/dict-v2_0_46/msime-pinyin.db`
- `mtmp/dict/msime-pinyin.db`：该路径不存在，按约定未新建。
- `msime-pinyin.idx` 未重建（由 Rust 侧处理）。

## 3. 覆盖率前后对比

### 一级常用字（基准 3500）

| 项 | 前 | 后 |
| --- | --- | --- |
| 已收录字 | 3500 / 3500（100.00%） | 3500 / 3500（100.00%） |
| 缺失多音字读音 | 1（`哼` 缺 `hng`） | 0 |

### 常用词（wordfreq 高频，纯汉字 2–5 字）

| 字数 | 前覆盖 | 后覆盖 |
| --- | --- | --- |
| 2 字 | 23236 / 23727（97.9%） | 23240 / 23727（97.9%） |
| 3 字 | 4145 / 4217（98.3%） | 4151 / 4217（98.4%） |
| 4 字 | 1901 / 1930（98.5%） | 1904 / 1930（98.7%） |
| 5 字 | 112 / 126（88.9%） | 112 / 126（88.9%） |

### 四字成语（chinese-xinhua 基准 29502）

| 项 | 前 | 后 |
| --- | --- | --- |
| 已收录 | 12906（43.7%） | 12944（43.9%） |

## 4. 关键抽查（补全后）

- 核心常用词命中：你好 ✓、今天 ✓、中国 ✓、微信 ✓、人工智能 ✓、画蛇添足 ✓。
- `ji`：按权重降序共 717 候选，「挤」排名 **35**（权重 6180），位于 top 80 内；top8 = 及/即/既/计/急/积/几/暨。
- `zhong` top8：中/种/重/众/终/钟/仲/忠；`guo`：过/国/果/锅/郭/裹/過/帼；
  `shi`：是/时/十/事/拾/使/市/式；`yi`：以/一/已/壹/乙/姨/意/宜；`bu`：不/部/布/步/补/捕/怖/哺。
- `jizizai`：**0 命中，未收录**（逐字拼接伪词，非真实词，按约定不写入）。

## 5. 验证命令与结果

```bash
pip install pypinyin wordfreq
python3 tools/lexicon/build_benchmark.py      # 重新生成基准清单
python3 scripts/audit-dict-coverage.py --check # 退出码 0
```

`--check` 退出码：**0**（无缺字、无缺多音字读音、核心词全部命中）。

## 6. 剩余缺口（有意不补）

- **繁体 / 异体 / 同义词变体**：库内已有简体标准形，如 连接/报道/部分/账号/想象/借口/随着/反复，
  基准中的 连结/报导/部份/帐号/想像/藉口/随著/反覆 等不重复写入。
- **音译人名碎片**：克斯/卡斯/伯格/勒斯/巴里 等双字音译片段，不作为词条写入。
- **数量短语碎片**：万美金/万公顷/一个多/日起 等不成词组合，不写入。
- **生僻书面成语**：成语基准中 1.6 万余条生僻/书面成语未回写，与原词典
  「四字及以上仅保留权重 ≥500」的裁剪策略一致。
- **读音存疑旧行**：838 个单字条目携带基准参考之外的读音（多为低权重 legacy/噪声行）；
  按约束「不删除既有条目」，本次未清理，仅在审计报告中标记。

## 7. 约束遵守

- 未修改 `rust/`、`app/src/main/java/`、`app/build.gradle.kts`、APK；未重建 `msime-pinyin.idx`。
- 未删除既有词条；未下调任何既有条目权重；新词权重上限 20000，不抢占既有首选。
- 写入幂等：重复 `--fix` 不产生重复条目、不改变既有权重；仅在有实际写入时 VACUUM/ANALYZE。
