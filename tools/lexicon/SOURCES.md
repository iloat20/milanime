# 词典覆盖审计基准数据 — 来源与许可说明

本目录下的基准清单仅用于**覆盖核对（审计）**；写入运行时词典 `msime-pinyin.db`
的词条以 `supplement_common.tsv`（人工核对）为准，脚本为
`scripts/audit-dict-coverage.py`。不引入有版权争议的商业词库。

## 文件清单

| 文件 | 用途 | 规模 | 来源 / 许可 |
| --- | --- | --- | --- |
| `level1_3500.tsv` | 一级常用字基准（含参考拼音） | 3500 字 | 规范：国务院《通用规范汉字表》国发〔2013〕23号 <https://www.gov.cn/xxgk/pub/govpublic/mrlm/201308/W020130822615096093968.pdf>（扫描件无文本层）；机器可读转录：npm `togscc` v1.3.1（MIT）<https://registry.npmjs.org/togscc/>，前 3500 字即一级字表，已与汉语国学站点按序号列出的 400 个一级卡片逐一比对一致 |
| `finance_stock_lexicon.tsv` | 金融/股票证券/基金/财报/宏观/商品衍生品/热门公司词表（可审计源） | 761 条 | 本项目原创整理，不含商业词库、个股推荐或投资建议；拼音经逐字词库读音校验，由 `scripts/rebuild-lexicon.sh` 幂等合并 |
| `common_words_benchmark.tsv` | 常用双/三/五字词基准（按词频排序） | 30000 词 | `wordfreq` Python 包中文高频词表（MIT / Apache-2.0）<https://pypi.org/project/wordfreq/>；取纯汉字、2–5 字、词频前 3 万 |
| `idioms_benchmark.tsv` | 四字成语基准（按 wordfreq 词频排序） | 29502 条 | `pwxcoo/chinese-xinhua` <https://github.com/pwxcoo/chinese-xinhua>（开源词典整理，仅作覆盖核对清单，不批量回写其词条） |
| `supplement_common.tsv` | 实际补入词典的人工核对词条 | 48 条 | 本项目整理：从上述基准缺失项中排除繁体/异体/同义词变体、音译人名碎片、数量短语碎片后保留的真实常见词与成语 |
| `msime-pinyin.full.db.gz` | 完整 SQLite 词库构建源（不进 APK；运行时由 `msime-pinyin.idx` + 最小 schema 壳承载） | 15.7 MB（解压 43.7 MB，533,377 条，v0.9.146 由 base-2.1.21 基线 + 3 个项目 TSV 经 build_clean_lexicon.py 清洗重建） | 与 `msime-pinyin.db` 相同的 rime-ice / rime-wanxiang 等来源与许可，见 `app/src/main/assets/dict/licenses/`；用 `gunzip -c tools/lexicon/msime-pinyin.full.db.gz > /tmp/msime-pinyin.full.db` 解出后可运行 `tools/build_pinyin_index.py` 重建 `.idx`，或运行 `tools/build_runtime_shell_db.py` 重建壳库 |
| `raw/` | 原始下载件（HTML / tgz / json），供复现核对 | — | 见各子文件；`raw/togscc/package/` 为 togscc 解压件 |

## 复现方式

```bash
pip install pypinyin wordfreq
python3 tools/lexicon/build_benchmark.py     # 由 raw/ 重新生成三份基准 TSV
python3 scripts/audit-dict-coverage.py       # 只读审计
python3 scripts/audit-dict-coverage.py --fix  # 幂等补全（ supplement + 缺字/缺读音 ）
bash scripts/rebuild-lexicon.sh              # 合并原创词表并重建 full.db.gz / .idx / 壳库 / 英文缩写库
```

## 读音与权重策略

- 单字读音优先沿用词典既有条目；缺失读音以基准参考拼音 / pypinyin 补缺。
- 新补一级常用字权重 6000、新补多音字读音 5000、常见双/三字词 10000、
  四字成语 6000；新词权重上限 20000，低于库内顶级常用词（单字百万级、双字十万级），
  不抢占「你好」等既有首选。
- 幂等：重复运行不新增重复条目，**绝不下调任何既有条目权重**；仅在有实际写入时
  执行 VACUUM / ANALYZE，保持产物页与哈希稳定。

## 已知剩余缺口（有意不补）

- 繁体 / 异体 / 同义词变体（如「连结/报导/部份/帐号/想像/藉口/随著/反覆」对应
  库内已有简体标准形「连接/报道/部分/账号/想象/借口/随着/反复」）。
- 音译人名片段（克斯/卡斯/伯格/勒斯/巴里…）与数量短语碎片（万美金/万公顷/
  一个多/日起…）。
- `idioms_benchmark.tsv` 中大量生僻/书面成语未回写：与原词典「四字及以上仅保留
  权重 ≥500」的裁剪策略一致，仅在基准中统计覆盖率。

## v0.9.139 词源与锁文件

- 新增不可变基线 `tools/lexicon/sources/base-2.0.55.db.gz`（由 v0.9.138 的 `msime-pinyin.full.db.gz` 固定，sha256 `c128491d7b40894e49f960ede87a62cc2f64d4b7df21260b49593e51e8d4e83c`）。
- 新增 `tools/lexicon/sources.lock.json` 登记基线 sha256、3 个活跃项目 TSV（common / finance / supplement_v2）及 wordfreq 语言；重建前强制校验 sha256。
- 新增 `tools/lexicon/stoplist.tsv`（数量碎片、3+ 同字重复）、`tools/lexicon/syllables_413.txt`、`tools/lexicon/polyphone_overrides.tsv`；`eval/lexicon_quality_v1.tsv` 为质量评测集。
- 复现：`bash scripts/rebuild-lexicon.sh`（只读基线源，不原地吞并）。
- v0.9.139 最终产物：`msime-pinyin.idx` 35,169,537 B；壳库 2,310,144 B；NWX1 4,027,886 B / 84,410 条；full.db.gz 16,394,118 B；质量报告 `QUALITY_REPORT.md` 与覆盖率报告 `COVERAGE_REPORT.md`。

## v0.9.146 词库升级（DATA_VERSION 2.1.22）

- 上游基线升级至 `metasequoiaime/msime-dictionary` 标签 `dict-v2.1.21`（源数据提交 `3e20ff03c88643a71a8e8fb70c79a82bd44236f3`，发布资产 `msime-pinyin.db` sha256 `917c0c31ca7027cfbbd5fdf4638b00f8ec74fe1f95db00926f7f4be6ec72e637`）。
- 升级基线 `tools/lexicon/sources/base-2.1.21.db.gz`（sha256 `ac5668f70ac83ecb22f1252b716e14435c6df051982c9877cf62fe9504e100b1`）由 v2.0.56 清洗库冻结词条/权重 + 上游 `dict-v2.1.21` 中新增且 weight≥500 的高置信词条合并而成；上游新增的 30 余万条 weight 100–499 的 pinyin-next 专名/长句与 weight≤9 碎片不并入，避免污染通用输入候选，`隔离地点`/`冠履颠倒`/`谢谢欸` 等低权词已剔除。
- 重建产物：full.db.gz 16,423,498 B（533,377 条，`data_revision=2.1.22`）、IDXM 35,236,893 B、壳库 2,310,144 B、NWX1 4,046,850 B（84,823 条）；质量门禁 Top1 95% / Top5 100% / Top8 100% / noise@8 0%，繁体 0 / 一字表外单字 0 / 扩展区 0。
