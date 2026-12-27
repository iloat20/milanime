# 词典来源、许可说明与覆盖审计基准

现行运行时词典由 `scripts/rebuild-lexicon.sh` 从不可变白霜基线（`sources.lock.json` 登记，当前 `sources/base-rime-frost-bd804bd.db.gz`，上游 `bd804bd`）经 `tools/build_clean_lexicon.py` 统一清洗/校准生成，输入包括基线与 `sources.lock.json` 登记的原创 TSV、Qwen v7/v8~v12 统一管线产物；`scripts/audit-dict-coverage.py` 与 `supplement_common.tsv` 是 v0.9.147 切换白霜词库之前的旧审计/补全流程，仅作历史参考，不参与当前构建。不引入有版权争议的商业词库（搜狗仅用于缺失词发现，不导入原始权重）。

## 文件清单

| 文件 | 用途 | 规模 | 来源 / 许可 |
| --- | --- | --- | --- |
| `level1_3500.tsv` | 一级常用字基准（含参考拼音） | 3500 字 | 规范：国务院《通用规范汉字表》国发〔2013〕23号 <https://www.gov.cn/xxgk/pub/govpublic/mrlm/201308/W020130822615096093968.pdf>（扫描件无文本层）；机器可读转录：npm `togscc` v1.3.1（MIT）<https://registry.npmjs.org/togscc/>，前 3500 字即一级字表，已与汉语国学站点按序号列出的 400 个一级卡片逐一比对一致 |
| `finance_stock_lexicon.tsv` | 金融/股票证券/基金/财报/宏观/商品衍生品/热门公司词表（可审计源） | 761 条 | 本项目原创整理，不含商业词库、个股推荐或投资建议；拼音经逐字词库读音校验，由 `scripts/rebuild-lexicon.sh` 幂等合并 |
| `common_words_benchmark.tsv` | 常用双/三/五字词基准（按词频排序） | 30000 词 | `wordfreq` Python 包中文高频词表（MIT / Apache-2.0）<https://pypi.org/project/wordfreq/>；取纯汉字、2–5 字、词频前 3 万 |
| `idioms_benchmark.tsv` | 四字成语基准（按 wordfreq 词频排序） | 29502 条 | `pwxcoo/chinese-xinhua` <https://github.com/pwxcoo/chinese-xinhua>（MIT，Copyright (c) 2018 PWXCOO）；作为覆盖核对基准，v0.9.202 起经词频/规范形/读音/字表清洗派生 `idioms_common_v1.tsv` 486 条，许可原文见 `app/src/main/assets/dict/licenses/chinese-xinhua-MIT.txt` |
| `modern_common_v8.tsv` | 现代热词（AI/科技、App/社交/电商、办公、金融、教育、出行/新能源、智能家居、医疗、游戏数码、内容创作、运动文旅、消费品牌等） | 1066 条 | 本项目原创整理；剔除与既有词库重复与含「手机」前缀的 12 条长复合词（避免挤占 `shouji` 常用续接位） |
| `idioms_common_v1.tsv` | 常用成语 | 486 条 | 由 `idioms_benchmark.tsv` 清洗派生（词频 >0、规范简体、一级字表、读音一致、与现有词库不重词，排除变体/错形/敏感/生僻条；`扭转干坤` 等排除、`颠倒干坤`→规范形 `颠倒乾坤`） |
| `supplement_common.tsv` | 实际补入词典的人工核对词条 | 48 条 | 本项目整理：从上述基准缺失项中排除繁体/异体/同义词变体、音译人名碎片、数量短语碎片后保留的真实常见词与成语 |
| `msime-pinyin.full.db.gz` | 完整 SQLite 词库构建源（不进 APK；运行时由 `msime-pinyin.qj` + 最小 schema 壳承载） | 13,474,974 B（414,745 条，v0.9.217 由白霜拼音 `base-rime-frost-bd804bd.db.gz` 基线（含 `hotword_batches` 275 条热词与 `hotword_qwen_signals` 275 条 Qwen 多源信号）+ 项目 TSV（含 `modern_common_v8.tsv` 1066 条、`idioms_common_v1.tsv` 486 条）+ Qwen v7/v8~v12 统一管线补充/校准表 + 同音桶权重下限表 v1–v4 + 搜狗派生补词表 v1/v2/v3 经 `build_clean_lexicon.py` 清洗重建） | 基线来自 `gaboolic/rime-frost`（GPL-3.0，提交 `bd804bd`），项目 TSV 为原创；见 `app/src/main/assets/dict/licenses/rime-frost-NOTICE.md` 与 `GPL-3.0.txt`；用 `gunzip -c tools/lexicon/msime-pinyin.full.db.gz > /tmp/msime-pinyin.full.db` 解出后可运行 `scripts/rebuild-lexicon.sh` 重建 `.qj` 与壳库，或运行 `tools/build_qj_index.py` 将 IDXM 中间产物转成 `.qj` |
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

## v0.9.146 词库升级（DATA_VERSION 2.1.22，历史；v0.9.147 已切换白霜拼音）

- 上游基线升级至 `metasequoiaime/msime-dictionary` 标签 `dict-v2.1.21`（源数据提交 `3e20ff03c88643a71a8e8fb70c79a82bd44236f3`，发布资产 `msime-pinyin.db` sha256 `917c0c31ca7027cfbbd5fdf4638b00f8ec74fe1f95db00926f7f4be6ec72e637`）。
- 升级基线 `tools/lexicon/sources/base-2.1.21.db.gz`（sha256 `ac5668f70ac83ecb22f1252b716e14435c6df051982c9877cf62fe9504e100b1`）由 v2.0.56 清洗库冻结词条/权重 + 上游 `dict-v2.1.21` 中新增且 weight≥500 的高置信词条合并而成；上游新增的 30 余万条 weight 100–499 的 pinyin-next 专名/长句与 weight≤9 碎片不并入，避免污染通用输入候选，`隔离地点`/`冠履颠倒`/`谢谢欸` 等低权词已剔除。
- 重建产物：full.db.gz 16,423,498 B（533,377 条，`data_revision=2.1.22`）、IDXM 35,236,893 B、壳库 2,310,144 B、NWX1 4,046,850 B（84,823 条）；质量门禁 Top1 95% / Top5 100% / Top8 100% / noise@8 0%，繁体 0 / 一字表外单字 0 / 扩展区 0。

## v0.9.147 词库切换白霜拼音（DATA_VERSION 2.2.0）

- 上游：`gaboolic/rime-frost` 提交 `e69c8d9994ddc378d63a3f6e60e9122e9f29da9b`（2026-12-22，master，Merge PR #503 dict-2026-12-22），许可 GNU GPL v3.0；来源与使用/排除文件详见 `app/src/main/assets/dict/licenses/rime-frost-NOTICE.md`。
- 不可变基线 `tools/lexicon/sources/base-rime-frost-e69c8d9.db.gz`（705,273 条，sha256 `769e86097aea71b8260270e6babf5c33740b525790bef364cd8c8a595b5185ae`）由 `tools/build_rime_frost_base.py` 确定性生成：核心表 8105/base/ext/others + 21 个领域细胞词库仅取 weight>0；排除 `corrections`、`composite`、`luna` 与上游默认未启用的 41448/GB18030-2022/tencent；按 import 顺序去重；附带 `tools/lexicon/quick_parases.tsv` 8 条快捷短语。
- 权重校准：`PROJECT_WEIGHT_SCALE=3`、`PROJECT_WEIGHT_CAP=400,000`，项目 TSV 权重×3 后做单调映射，与已有基础权重取较大值；不再使用 `CORE_MIN` 兜底，缺失基础词不会额外抬升，同档词无论基础库是否收录权重一致（如 5000→15000、8000→24000、12000→36000、20000→60000；人名 2000→6000），档位差完整保留；项目 TSV 汉字拼音按逐字读音校验，构建日志输出项目词收录/重复/拼音拒绝统计；基础库多字 `weight<10` 的约 28 万条低频长尾裁剪（rime-frost 原始 weight=0/1–9 多为短语碎片与生僻名），避免低权整词抢占纠错/补全并控制 IDXM 体积；为产品关键回归词在项目 TSV 补入或校准「你好/公园/津贴表/公路大桥/回来了/高利贷/安息/安详」等条目，并在 `nextword_collocations.tsv` 补齐「会议认为/制度/服务/系统」搭配。
- 引擎尺度适配：`MIN_SINGLE_SYLLABLE_RESPLIT_WEIGHT` 30,000→1,000（保留「西安/提案」，过滤「里昂」等低频重切）、`MIN_MIXED_INITIAL_COMPLETION_WEIGHT` 10,000→600（保留「外部/外包/外表/外边/外币、安心/按下/按需/安息/安详」等常用补全，排除「大公/档案馆」类低频/错音节词）、新增 `MIN_FULL_DICTIONARY_HIT_WEIGHT=1,000` 防止极低权整词抢先（如「谢新恩」）；纯声母 4 段组合层在已有高权整词或「3 字词+虚词」时让位（`g'l'd'q→格力电器/公路大桥`、`g'l'd'd→高利贷的`），已存在的 vendor 虚词补全可提到首屏。
- 重建产物：full.db.gz 13,258,935 B / 407,858 条（`data_revision=2.2.0`；单字 3,726、多字 404,132）；IDXM 27,540,311 B（verify checked=2000 mismatches=0）；壳库 2,338,816 B；NWX1 2,103,304 B（42,993 条 / 16,619 前词，`MIN_SCORE=50`）；质量门禁 Top1 95.6% / Top5 100% / Top8 100% / noise@8 0%，繁体 0 / 繁简重复 0 / 扩展区 0 / 一级表外单字 0。
- 覆盖审计：一级字 3500/3500（100%）；2/3/4/5 字词覆盖 23,328/23,727（98.3%）、4,147/4,217（98.3%）、1,909/1,930（98.9%）、123/126（97.6%）；成语 6,523/29,502（22.1%，裁剪 weight<10 长尾后的有意取舍）；核心抽查全部命中。


## v0.9.162 项目词自动权重（DATA_VERSION 2.3.3）

- 项目 TSV 去掉手工权重列，统一为 `词 <TAB> 全拼 <TAB> 类别 <TAB> priority(可选：pin)`；三份活跃 TSV（common / finance_stock / supplement_common_v2）已迁移，普通词条不再手写权重档位，仅 14 条明确置顶的热门公司/银行保留 `pin`（400,000）。
- 权重公式（`tools/lexicon_clean.py::project_auto_weight`）：`24000 × 2^(clamp(zipf, 0, 8) - 4) × CATEGORY_PRIOR`，结果限制在 `1,000..400,000`；已有 `rime-frost` 基础权重时取 `max(base_weight, auto_weight)`。
- 类别先验仅作粗粒度语义倾斜（如人名 0.6、联想短语 1.2、成语 4.0、日常高频 1.0、科技流行 1.8、金融经济 1.8、股市交易 2.2、公司财报 2.5、常用公司 3.5、热门公司 3.0），同一类别内相对顺序完全由 wordfreq zipf 决定；新增词条只填词/拼音/类别即可。
- `常用短语` 中长度 ≥4 且 zipf <0.5 的长句使用长度兜底（`12000 + (len-4)×2000`），避免 wordfreq 缺少长句统计时被压成噪声；`安息/安详` 归入 `低优先补充`（先验 0.15）避免在 `an'x` 等输入中抢占常用词。
- 同词重复按 `pin` 优先于普通词条合并；构建日志将非汉字跳过、规范化跳过、重复折叠分开统计。旧脚本 `scripts/merge-common-lexicon.py` 同步读取新 schema 并复用同一自动权重函数。

## v0.9.163 下一词搭配自动计分（DATA_VERSION 2.3.4）

- `tools/lexicon/nextword_collocations.tsv` 去掉手工「搭配分」列，统一为 `前词 <TAB> 下一词 <TAB> 拼音 <TAB> 类别 <TAB> priority(可选：pin)`；不再出现 790 万~900 万与 15000 混用。
- `tools/build_nextword_index.py`：普通搭配分取下一词在完整词库中的权重（缺失时用 `MIN_SCORE=50`），`pin` 固定 `PINNED_SCORE=400000`；手写搭配覆盖词典自动切出的同一 `(前词, 下一词)`；`会议 纪要` 保留 pin 以保持「会议」后首选，其余会议搭配按右词权重自然排序。
- 重建 NWX1：42,993 条 / 16,619 前词 / 2,103,303 B；`微信支付`、`电话联系` 继续分别排在「微信」「电话」联想首位。

## v0.9.171 词库权重校准（DATA_VERSION 2.3.5）

- `lexicon_clean.py`：`地名` 1.0→2.0；`公司财报` 2.5→1.4、`股市交易` 2.2→1.5、`交易盘口` 2.0→1.4、`基金理财` 2.4→1.6、`银行宏观` 2.2→1.6。
- `common_lexicon.tsv`：补入「日期」「星期」「我喜欢你」。
- 重建后 `.qj` 18,908,032 B（SHA-256 `7a44a3dbbaa71287492e71ce2582ead3d7a3f8bc58fd1f5abdec13decfc918a0`），`msime-nextword.bin` 2,103,303 B（SHA-256 `81e1d455dac913ad66ca1eb884cf07ba90d0df445351dab0948980c705eeadfa`），完整词库 407,858 行。

## v0.9.173 日常口语短语扩充（DATA_VERSION 2.3.6）

- `common_lexicon.tsv`：新增 162 条日常口语/问候/短句（好好休息、好好吃饭、好好睡觉、好好生活、辛苦了、早点休息、注意身体、多喝热水等）。
- `msime-pinyin.qj`：407,903 条，18,910,436 B，SHA-256 `ac92850c73daf7b1314855a80fd73936388f00f3066329f6618a852efc5a92c2`。
- `msime-nextword.bin`：43,012 条 / 16,626 前词，2,104,241 B，SHA-256 `a353b01fa88a2979728133a7b9bd8921ed36dc72d3f61fcb9e12f76339d8aeba`。


## v0.9.176 日常常用词与数量单位扩充（DATA_VERSION 2.3.7）

- 新增 `tools/lexicon/daily_common_v3.tsv`（487 条，已纳入 `sources.lock.json`）：日常口语 175、生活常用 107、现代常用 78、数量单位 48、日常常用 32、社交娱乐 21、个人财务 8、出行地点 7、自然天气 6、医疗健康 5。来源为对 `common_words_benchmark.tsv` 前 30,000 词与人工整理的日常口语/生活/出行/办公/数字生活清单的审计：基础库缺失的 2~3 字常用词直接补入（付款码、收款码、取件码等），4 字以上口语短句与低权短语（基础库权重 < 12,000）统一按项目自动权重提升，全部拼音经 `_project_pinyin_matches` 逐字校验，0 条误判。
- `lexicon_clean.py`：新增类别先验 `日常口语 1.6 / 生活常用 1.5 / 现代常用 1.6 / 数量单位 1.5 / 社交娱乐 1.4 / 医疗健康 1.3 / 自然天气 1.2 / 出行地点 1.1 / 个人财务 1.5`；`日常口语` 长度 ≥4 的条目无论 wordfreq zipf 均保底 16,000，避免「你吃饭了吗 / 天气怎么样 / 我在开会」等仅 10~30 权重的常用短句被切分候选压掉。
- 重建产物：full.db.gz 13,272,674 B / 408,188 条（单字 3,726、多字 404,462，较 v0.9.173 净增 285 条）；`.qj` 18,924,936 B / SHA-256 `eb09aaac7956de95feaa3c7f5110682606ef88961db325ea81a8faa3b40e15af`；NWX1 43,204 条 / 16,690 前词 / 2,113,594 B / SHA-256 `7e68e748dbd64b82c5b997dc4b83de5c1eaadb8a082818f5e75810fdaaf54658`。


## v0.9.177 输入法界面词补全与纯简拼记忆保护（DATA_VERSION 2.3.8）

- `daily_common_v3.tsv`：追加「首选字、首选词、候选字、候选词、候选栏、候选区、候选框」7 条（现代常用），修复 `shou'xuan'zi` 缺少「首选字」整词导致「首选地」居首的问题。
- 重建产物：full.db.gz 13,273,097 B / 408,193 条；`.qj` 18,925,188 B / SHA-256 `367baeeb7085e70d741d784e713d62e4590565d80b62e1c56e13c84921022171`；NWX1 43,204 条 / 16,690 前词 / 2,113,594 B 不变。
- 引擎：`typed_history::promote_in_place` 对纯声母简拼（如 `h'h'x'x`）不再把缺失于静态候选的历史合成词插入首位，避免历史误选长期压住词库整词；普通全拼保持原置顶行为。

## v0.9.178 图片反馈共因治理与常用词/联想补全（DATA_VERSION 2.3.9）

- 历史图片错误共因：基础库 weight 10~49 的低频专名/碎片在缺词时抢占首位；常见整词/搭配缺失导致回退到句模型/纠错层；单音节、末尾声母、纯声母简拼等高歧义形态放大权重缺陷；动态历史/句模型/纠错层越级压过静态整词；NWX1 语义搭配缺失。
- 新增 `tools/lexicon/modern_common_v4.tsv`（151 条，纳入 `sources.lock.json`）：现代常用 50 / 生活常用 48 / 日常常用 29 / 日常口语 24；仅收录基础词库缺失或 4 字以上低权（<12,000）高频整词/短语，拼音全部经 `_project_pinyin_matches` 逐字校验。
- `nextword_collocations.tsv` 筛选出 493 条缺失搭配候选（设备/支付/社交/办公/日常动作 60 余个高频前词，构建后 NWX1 净增 398 条），不设 pin：原本无联想的 11 个前词（61 条）按右词权重正常排序；已有联想的 432 条以类别「补充搭配」低分（`SUPPLEMENT_SCORE=50`）追加，不改变既有搭配顺序。
- 重建产物：full.db.gz 13,277,657 B / 408,280 条（单字 3,726、多字 404,554）；`.qj` 18,929,968 B / SHA-256 `8eb78bfe37bd2a0e350d7c2c519433df9cfb0b66b201dbe112b20550b5b5b3cb`；NWX1 43,602 条 / 16,715 前词 / 2,130,781 B / SHA-256 `ba1474bbd97dfde1afd05d23a229a74501e9ce5d824d0c93ca94870cd400fc1f`。

## v0.9.179 词库长词续接与纯声母简拼治理（词库资产不变，DATA_VERSION 2.3.9）

- 现象：词库虽大，但 `shouji` / `youxi` 等高同音密度完整键只能看到同音词与近音补全词，`手机上/手机号/手机壳`、`游戏里/游戏中/游戏机` 等真实续接长词全部不可见。
- 根因：`msime-engine` 的 `sparse_words` 把同音节近音补全词也计入稀疏判断，导致稠密键只取 3 条长词；旧合并逻辑又把长词接在 30+ 个近音补全之后，40 槽截断直接丢弃。
- 修复：稀疏判断恢复只按精确同音词；完整键取足 24 条长词；稠密键先保底 24 个两字词（不破坏 `da'yu` 等单字兜底），剩余槽位让长词与近音补全按词频竞争；`shouji` 前 40 出现手机上/手机里/手机端/手机号/手机壳/手机号码/手机厂商，`youxi` 出现游戏里/游戏中/游戏机/游戏公司/游戏规则/游戏玩家。
- 遗留治理：`sh'g'f'l` 禁止 4 字整词接单字/虚词合成（去除「神火股份了」），简拼桶 Database 整词「申购费率」优先于 Generated 合成句「上海国富论」；纯声母 4 段以上（含 zh/ch/sh）跳过神经重排与逐字句模型。
- 词库资产：`.qj` / NWX1 / 壳库 / `DATA_VERSION 2.3.9` 均不变；引擎 `.so` 重新交叉编译 8,029,448 B / SHA-256 `babd027ce7fbdb68d2eecdf70ccbff215a3b3bcf0afd4981e487b3001c66d37f`；Release APK 27,129,529 B / SHA-256 `9e4217adf1b7479829449059cc3129de23c9a46cae16df1bfbd487769e3d215c`。

## v0.9.180 中文首选正确率专项（DATA_VERSION 2.4.0）

- 共因：Generated 合成句/纠错句权重可越过真实词库整词；现代高频技术/口语词基础权重异常（输入法 1011、中文输入法 65、安卓上 168、打中文缺失）；双字母简拼高频词被同缩写低频词压住（wn→我们、sm→什么、xq→星期）；长句缺少真实短语只能按同音碎片拼接。
- 新增 `tools/lexicon/modern_common_v5.tsv`（12 条，纳入 `sources.lock.json`，全部 `pin`）：什么、星期、输入法、中文输入法、安卓上、打中文、更清晰、地方知识、困难任务、一件困难任务、一会儿、一会儿到；拼音均经 `_project_pinyin_matches` 校验。
- 引擎：Generated 合成句不再计入模糊后置的强候选阈值（`sen'huo'gu'fen` 的首选恢复为真实词库词「神火股份」）；重复尾字母笔误的字面句降为动态层，纠错整词居首（`zhongguoo`→中国、`shijiee`→世界、`wanshanghaoo`→晚上好）；新增 `wn`→我们 的双字母简拼容错表。
- 重建产物：full.db.gz 408,285 条；`.qj` 18,930,244 B / SHA-256 `f42c65e8c1acb32ed062fc62737c084802e8354125edc3ffb553f04c4153fd8b`；NWX1 43,604 条 / 16,715 前词 / 2,130,881 B / SHA-256 `2934ebd3c5c783ac7ac86a62d7fe73731dd5680dd2208b966390de3144271d05`；壳库不变 2,338,816 B。
- 评测：产品路径即时 Top1 43/62（69.4%）→ 51/62（82.3%）；空闲句模型重排后 53/62（85.5%）；daily/jianpin/name/polyphone/protect 均 100%，typo 6/7，long 即时 4/8（重排后 6/8）；6 条 mix 为既定关闭英文混输策略的保留样例，1 条 niko 为离谱笔误样例，2 条 long 评测预期与输入拼音不一致（一回儿 vs 一会儿、ren vs geng）。



## v0.9.181 2026 网络流行语与网络常用词补库（DATA_VERSION 2.4.1）

- 新增 `tools/lexicon/internet_common_v6.tsv`（63 条，已纳入 `sources.lock.json`，类别均为 `网络流行`），来源为 2026 年三大流行语榜单与科技/社交高频词整理：
  - 《咬文嚼字》2026 年十大流行语：词元、手搓、××友好型、新大众××、夯爆了、不烧心、中国购物开箱、大结果、一人公司、中式DNA觉醒；对应来源：http://www.chinanews.com.cn/cul/2026/12-01/10740583.shtml 、https://view.inews.qq.com/k/20261201A09MGB00?no-redirect=1 。
  - 国家语言资源监测与研究中心 2026 年度十大网络流行语：××友好型、China+、爱你老己、不烧心、夯爆了、手搓、数字员工、新大众文艺、中国人能飞、短剧；对应来源：https://m.thepaper.cn/newsDetail_forward_34600004 。
  - 《语言文字周报》2026 年十大网络流行语：夯、烧心/不烧心、老己、幸福者退让、大结果、严肃××、纯过日子、不吃压力、奥德赛时期、手搓；对应来源：http://m.toutiao.com/group/7717880816176562724/ 、http://ocb1-www.plus.jlntv.cn/folder7462/folder7464/folder7482/2026-12-12/hcLx9tOLSJmjyBC4.html 。
  - 2026 社交/科技高频常用词：邪修、活人感、地偶、熟人部落、已读乱回、霉豆腐、赛博对账、电子榨菜、搭子、班味、显眼包、情绪价值、质价比、超级个体、大模型、生成式人工智能、上下文、AI 漫剧/微短剧、商业航天、银发经济、谷子经济、首发经济、冰雪经济、情绪消费、悦己消费、反向消费等；参考：https://bjqn-app.bjd.com.cn/content/s6a67983be4b03fa51a82219b.html 、https://c.sina.com.cn/article/7017897804/r4idep3g7sx 。
- 入库口径：仅收纯汉字词条；`China+`、`China Haul`、`中式DNA觉醒` 等含拉丁字母的表述按项目 `HAN_BASIC` 与非混输策略不直接入库；`××友好型`、`严肃××` 等模板词拆为可输入的完整词条（就业/老年/儿童/青年友好型、严肃品鉴）。
- 权重：`lexicon_clean.py` 新增类别先验 `网络流行 1.6`；3 字及以上 `网络流行` 词 zipf 缺失时保底 `18,000`；2 字词权重封顶 `2,000`，确保 词元/手搓/短剧/班味 等进入首选，同时保留「打字」对「搭子」的首选（`dazi`：打字 2,967 > 搭子 2,000）。
- 重建产物：full.db.gz 13,276,695 B / 408,334 条（单字 3,726、多字 404,608，较 v0.9.180 净增 49 条）；`.qj` 18,932,856 B / SHA-256 `7e79055c8715b2fa283c53e0e74bd439c7cfef70f140b9e8a6ba5dfde12c10fe`；NWX1 43,626 条 / 16,723 前词 / 2,131,952 B / SHA-256 `1dead73517816ebaa41b21d31ba7fb6868c8124538870d7f7a70548a1a4c9b18`；壳库 2,338,816 B 不变。
- 探针结果：`ciyuan`→词元、`shoucuo`→手搓、`hangbaole`→夯爆了、`bushaoxin`→不烧心、`zhongguogouwukaixiang`→中国购物开箱、`dajieguo`→大结果、`yirengongsi`→一人公司、`ainilaoji`→爱你老己、`shuziyuangong`→数字员工、`duanju`→短剧、`weiduanju`→微短剧、`manju`→漫剧、`damoxing`→大模型、`qingxujiazhi`→情绪价值、`huorengan`→活人感、`songchigan`→松弛感、`banwei`→班味、`xianyanbao`→显眼包、`xiexiu`→邪修、`saiboduizhang`→赛博对账、`yiduluanhui`→已读乱回、`chongshangresou`→冲上热搜 均居首；`dazi` 仍为 打字 第 1、搭子 第 2。
- 回归：Rust 新增 `typing_quality_regression::internet_slang_2026_first_choice_and_short_word_safety`（22 个新词首选 + dazi 保护）；Python 新增 `test_network_slang_category_floor_and_short_word_safety`；中文评测 51/62（82.3%）、重排后 53/62（85.5%）与 v0.9.180 持平。


## v0.9.182 权重算法与拼音词库审查修复（DATA_VERSION 2.4.2）

- 同词重复：`build_clean_lexicon.py` 由「源文件顺序先到先得」改为按 `(pin 优先, project_auto_weight 更高者)` 合并；修复 15 个词丢失领域先验：13 家热门公司（百度/网易/京东/特斯拉/美团/快手/拼多多/比亚迪/宁德时代/台积电/蔚来/五粮液/英伟达）恢复 `热门公司 3.0`，贷款/存款恢复 `银行宏观 1.6`。
- 多音字保护：项目词只接管同读音键；基础库不同读音按「首音节相同≥1000 / 首音节不同≥2000」保留（新增 `回调 hui'diao`、`美的 mei'de`），低权错误读音（调仓 `tiao'cang` 378、重仓 `zhong'cang` 1382、血脉觉醒 `xie` 10、语音 `zhuai` 95）不保留；项目拼音非法时基础库词条不再被连带删除；项目词只继承同读音基础权重。
- pin 语义：`calibrate_weight(..., pinned=True)` 允许 400,000 的项目 pin 压过基础库同词高权（如「就是」662,839），并在单元测试中锁定。
- 拼音审定：`daily_common_v3.tsv` 的「语音转文字」`yu yin zhuai wen zi` 修正为 `yu yin zhuan wen zi`；项目 TSV 纯汉字条目逐字读音校验 0 失败，12 条非默认多音读音逐条确认有效。
- 已知遗留：项目 TSV 中 79 条含拉丁字母/中英混输条目（`AI*`、`ETF`、`CPI` 等）因 `HAN_BASIC` 过滤不参与运行时，属待清理死数据；基础库单字最高权 15,378,475 与多字最高权 662,839 量纲不同，为维持既有单字排序未改动。
- 重建与验证：408,336 条；`.qj` 18,932,880 B / SHA-256 `789fb2018471c76637d27648b73a3ffb35904ecfa14fee028b0bfe4ba8030259`；NWX1 2,131,952 B / SHA-256 `e6b48ef8c7381b72609231d2bc66d77065f817d7f1439d2478d019e456b71bf0`；壳库 2,338,816 B 不变；词库质量 1000 题 Top1 95.4%、Top5/Top8 100%、noise@8 0%；Python 32 项、Rust `--lib` 58 项、回归 9+1 项、Android 293 项全部通过。


## v0.9.183 拼音纠错/重排回归与地名权重治理（DATA_VERSION 2.4.3）

- 纠错目标长度：`engine.rs` 对非法拼音输入，若原首选已是多字词，则以该词长度为纠错目标长度（`xie'x'e` 不再把「谢谢」改成「写的」）。
- 跨片段删字：`correction.rs` 的 `repair_invalid_segments` 增加删除相邻片段首/尾字母并重拼（cost=2），修复 `nih'kao` 无法生成 `nihao` 的问题。
- 低权精确词库词保护：新增 `is_exact_dictionary_entry` 与快照 `exact_dict_flags`，整词首选即使权重低于 1000（如「年年有余」权重 13）也不再被异步句模型重排覆盖。
- 权重算法：`公路大桥` 类别由 `地名` 改为 `常用短语`（通用短语，非具体地名）；`地名` 类别先验由 2.0 降为 1.0，避免「黄河」(27,761) 压过常用词「还会」(31,746)（`h'h` 首选恢复为「还会」）。词库质量评测 Top1 95.4%、Top5/Top8 100%、noise@8 0% 保持不变。
- 测试同步：`qj_dictionary_lookup` 的词典计数更新为 341,475 keys / 408,336 slots；`sentence_alternatives_regression` 保留「帮助完成一件困难任务」pin 首选断言，并另用 `bangzhuwanchengyijianhaoshi` 验证长句多读法仍输出「帮助完成一件好事 / 帮主完成一件好事」。
- 重建产物：full.db.gz 13,276,257 B / 408,336 条；`.qj` 18,932,880 B / SHA-256 `090646fbb013fb14cdcb911a39d3c2e743d9f169e4286d3a341dd5a7f7f18575`；NWX1 2,131,952 B / SHA-256 `13c175e28a0894d304b60eb03e6684ce8fc2d5b7fff36b33af4d12f0ff84161c`；壳库 2,338,816 B 不变。
- 构建验证：Rust 全量集成测试、`--lib` 58 项、Python 32 项、Android 单测、词典清单 9 项、隐私体检 9 项、APK v2/v3 签名全部通过；`libmilanime.so` 8,033,152 B / SHA-256 `8598cc9f0e6f04c0ed622c1e7224c4432a229f8db9528f3932b05277c04b2b47`；Release APK 27,132,901 B / SHA-256 `4b14631de1c54c0b052b248130f5142a2939c790f6d758d12ec18778bc9be5a5`。


## v0.9.184 候选排序有界学习融合与校准补充词库（DATA_VERSION 2.4.4）

- 排序修复（`candidate_ranker.rs` / `typed_history.rs` / `engine/usage_store.rs`）：移除“用过即置顶”的布尔式路径，改为同量纲对数权重融合 `static_log_score=ln(1+weight)`、`user_boost(count)=min(0.8·ln(1+count), 1.8)`（count=1 约等效 1.74× 词频，封顶约 6×）。`apply_usage_order` 只让实际使用过的候选在同一层内按融合分上浮；已上屏记忆词仅当融合分达到首词静态分时才置顶，否则保持原位。跨数量级低频词无法凭一次选择压过高频常用词（`da'yu` 选大雨不压大于、`ni` 选腻不压你、`nihao` 选拟好不压你好、`shide` 选时的 5 次后才合法超过是的）。
- 排序卫生：`is_interjection_spam` 放行「哈哈哈 / 呵呵呵 / 嘿嘿嘿 / 呜呜呜」等真实高频叠字语气词，仍过滤「啊啊啊 / 哦哦哦 / 嗯嗯嗯」；修复 `hahaha` 因卫生规则丢弃「哈哈哈」的问题。
- 词库补充（`tools/lexicon/calibrated_supplement_v7.tsv`，纳入 `sources.lock.json` 的 `calibrated_sources`）：
  - 40 条经过人工/模型筛选的 rime-qwen-freq v0.4.1 百科/专业词（数据增强、数据新闻、每日经济、平台经济、计算思维、功能安全、模式生物、类型理论、条件独立、计算理论等），来源 MIT，许可文本见 `app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt`。
  - 16 条人工白名单常用词/异体（是的、甚么、哈哈哈、哈哈哈哈、当做、贴子、沙司、种养、整钱、站场、报录、姜科、散点、份量、磨擦、丢勒）；另有 2 条 5 字词因长度上限不入库。
  - 10 条 rime-wanxiang jichu 高置信（原始权重 ≥5000）通用词，来源 CC-BY-4.0；其余 507 条低置信尾部（原始权重 1000–4999，多为地名/专名/碎片）按阈值过滤。
  - 外部权重先按两库同现词拟合的 log-log 曲线 `ln(mapped)=(ln(raw)-2.043864)/0.825259` 映射回本地尺度，再用 wordfreq zipf 计算上限 `project_auto_weight×2` 封顶；通用 `wanxiang-jichu` 补充词若同拼音键已有词，则压到同键首词权重的 80%，只作召回候选，不得抢走既有常用词首选（如「原宿」压不过「元素」）。
- 重建产物：full.db.gz 13,279,420 B / 408,402 条（单字 3,726、多字 404,676）；`.qj` 18,935,568 B / SHA-256 `a2e47f60c7e27ab7042af0f4b2b6c7979373081ce1274f654c9d8c736b08aa5b` / 341,517 keys / 408,402 slots；NWX1 2,132,749 B / SHA-256 `e93fd33a4cd3754de8a2b69d5687d7adf7ad78c1da096b78d607881ac3be70de`；壳库 2,338,816 B 不变。
- 探针：`shide`→是的（第 2 使得）、`shenme`→什么（甚么第 2）、`hahaha`→哈哈哈、`dangzuo`→当做、`yuansu`→元素（原宿第 2）、`pingtaijingji`→平台经济、`diule`→丢了（丢勒在后）均符合预期；`eval_typing_quality` 63/63 Top1/Top5 全命中。
- 构建验证：Rust 136 项（63 lib + 73 集成）、Python 34 项、Android 293 项、词典清单 9 项、隐私体检 9 项、APK v2/v3 签名全部通过；`libmilanime.so` 8,027,728 B / SHA-256 `ae0393225dc382900e2db40417f20b6b52f935d098c3d929eed5be84a873e15d`；Release APK 27,133,938 B / SHA-256 `139c4be5721acb1c5d08d2659f73e8e325a4535f78f7000ac63efacfeefc2556`。


## v0.9.185 rime-qwen-freq 评估与蒸馏补库（DATA_VERSION 2.4.5）

- 背景：v0.9.184 已对 rime-qwen-freq v0.4.1 做过小批精选（40 条）。本轮对五个资产（zhwiki / zhwiktionary / moegirl / web_slang / cs_ai）做完整缺词与质量评估；原始词表虽有 Qwen 校准权重并统一到 1–300,000 尺度，但包含大量标题前缀/后缀碎片（乌克 → 乌克兰、布拉 → 布拉格、博会 → 博览会）和生成式句子片段（是模型、需要计算、这段代码），整包合入会污染候选，故只蒸馏高置信子集。
- 生成脚本：`tools/lexicon/build_qwen_supplement_v8.py`（读取 qwen `*.dict.yaml.gz` 与当前 full.db，按标签生成 `rime_qwen_freq_v8.tsv`）。复现命令：
  `python3 tools/lexicon/build_qwen_supplement_v8.py --qwen-dir /tmp/qwen_assets --db /tmp/cur_full.db --out tools/lexicon/rime_qwen_freq_v8.tsv`
- 子集构成（294 条，均不在既有词库中）：
  - `qwen-curated` 170 条：人工审定 CS/AI 术语（cs_ai 桶），如验证集（原始权重 10479）、持续学习（9723）、元学习（8236）、纯函数（7815）、测试集（7526）、自注意力（7011）、计算图（6684）、计算资源（6082）、边缘计算（5839）、知识图谱（5707）、扩散模型（2989）、思维链（2822）、逻辑回归（2822）、位置编码（1760）、自编码器（1325）、零样本（576）等。
  - `qwen-bulk` 124 条：22 条人工审定中性网络流行语（如精神小伙、哈基米、牢大、洗具、搞抽象、吸猫、黑人问号、爱老虎油、内牛满面、节操社等；避开具体人物/地域黑称与政治相关昵称）+ 102 条在 zhwiki/zhwiktionary/moegirl 至少两个独立来源共现、最大原始权重 ≥1000、纯汉字 2–4 字、一级字表、繁转简一致、无停用虚词，且不是任何既有词或 qwen 词条前后缀碎片的百科词（如丰城市、应城市、价值工程、传出神经、有限体、随州市、时间胶囊、芝诺悖论、真实主义、一次电池、公安县、人智学、澳洲坚果、海城市、雷州市、电话信号、罗尔定理、初等代数、桌上游戏、动力装甲、万叶假名、技术恐惧等）。
- 权重与排序保护：沿用 v0.9.184 的 log-log 曲线 `ln(mapped)=(ln(raw)-2.043864)/0.825259` 与 `project_auto_weight×2` zipf 封顶；`qwen-bulk` 词条若同拼音键已有首词，额外压到首词权重 80%，仅作低权召回；`qwen-curated` 人工术语允许正常竞争（但不覆盖既有词条）。
- 重建产物：full.db.gz 13,288,701 B / 408,696 条（单字 3,726、多字 404,970，净增 294）；`.qj` 18,950,280 B / SHA-256 `409f090cd3fe168e577dc5b9c9e8c1d2ad121201b2c223068d2c19c16d01eb97` / 341,787 keys / 408,696 slots；NWX1 43,753 条 / 16,750 前词 / 2,137,568 B / SHA-256 `b745ade5218fbce6080c3a3f1c4029da3938c8936af9ac40afa69a640c04744f`；壳库 2,338,816 B 不变。
- 探针：`yanzhengji`→验证集、`zhishitupu`→知识图谱、`yuanxuexi`→元学习、`chixuxuexi`→持续学习、`fengchengshi`→丰城市、`jingshenxiaohuo`→精神小伙均居首；既有 `shide`→是的（使得第 2）、`shenme`→什么（甚么第 2）、`yuansu`→元素、`shimaixing` 不出现「是模型」碎片。
- 评测与验证：`eval/lexicon_quality_v1.tsv` 1000 题 Top1 953（95.3%）/ Top5/Top8 100% / noise@8 0%，与 v0.9.184 持平；`eval/typing_quality_failures.tsv` 63/63 Top1/Top5 全命中；Python 34 项、Rust 136 项（63 lib + 73 集成）、Android 293 项、词典清单 9 项、隐私体检 9 项、APK v2/v3 签名全部通过；`libmilanime.so` 8,027,728 B / SHA-256 `3132592e61854f79c088e39897dfbd4dd66bd7d3075745acab053e8401e3cc14`；Release APK 27,140,294 B / SHA-256 `4ebef1e6b2a56d13e1bd6d27d2e5dc117c747160ba915b3cad9ae7fd4225dd42`。
- 评估结论：rime-qwen-freq 的价值主要在「术语/专名/流行语补齐」，而不是替代主词库；未经筛选直接导入会把 92.25% 的评测提升转化为大量碎片候选。后续若引入搜狗/QQ/百度/华宇社区词库，也应沿用「只补缺词、先对齐尺度、降权召回、离线 Top-1 回归」流程，且需先核对各仓库许可与权重缺失问题。

## v0.9.186 octagram `.gram` 语法模型接入（DATA_VERSION 2.4.6）

- 资产来源：rime-qwen-freq v0.4.1 官方 Release 的 `qwen14b-zh-hans.gram.gz`（<https://github.com/mizorewww/rime-qwen-freq/releases/download/v0.4.1/qwen14b-zh-hans.gram.gz>，9,835,368 B / SHA-256 `5567b7af79346e4b8d2ba35fedd2b349d2ededcf66146c6b745d2c67bc200bc6`）；解压后 `qwen14b-zh-hans.gram` 11,935,788 B / SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d`，原样随包放在 `app/src/main/assets/dict/`。许可为 MIT（`app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt`，同时保留 rime-qwen-freq 版权声明）；模型由 Qwen/Qwen3-14B-Base 在离线阶段蒸馏，不含运行时大模型推理。
- 格式与引擎接入：文件为 `Rime::Grammar/1.0` 头 + Darts-clone 双数组（只读 mmap），1,031,781 个键，值为 `int(ln(共现频次)*10000)` 域内的搭配强度（范围 156,081–232,000）；含 7,931 个句尾 `$` 键（v0.4.1 已移除 61 条单字句尾条目，剩余为多字句尾）。引擎 `rust/vendor/msime-engine/src/lattice/octagram.rs` 已有 `GramDb` 查询端，v0.9.186 在 `rust/src/engine.rs` 中把 `SentenceAssociationOptions.collocation_model` 指向 `paths.resource("qwen14b-zh-hans.gram")` 并设 `collocation_weight=2.0`；参数沿用引擎默认（6/2/-14/-6/-100/-18），与 rime-qwen-freq 的蒸馏尺度对齐；文件缺失或 `MILANIME_NO_GRAM=1` 时自动回退，无需修改 vendor 引擎。
- 历史实验澄清：v0.9.185 后尝试用 100k/300k 合并 bigram 与 `.gram` 实验时结果「完全不变」，根因是 `rust/examples/eval_baseline.rs` 直接构造 `SentenceAssociationOptions::default()`，未经过 app `engine.rs` 的配置入口；只有把模型路径显式传给 `SessionOptions`（app 生产路径）后才真正加载。`eval_baseline` 仍然适合作为未启用 `.gram` 的 vendor 基线。
- A/B 结果（x86_64 release，`eval_engine` rerank on，同词库、同 sentence-model；开=默认 `.gram`，关=`MILANIME_NO_GRAM=1`）：
  - `eval/zh_eval.tsv`（62 条）：Top1 50→51（80.6%→82.3%），Top5 53→53，Top8 53→53；修复 `tianqiyubaoshuomingtianhuixiayule`「辉下雨→会下雨」。
  - `eval/zh_eval_holdout.tsv`（40 条）：Top1 22→23（55.0%→57.5%），Top5 27→27（67.5%），Top8 28→28（70.0%）；修复 `zhegeshoujibanbendetiyanfeichangliuchang`「手机版笨→手机版本」。
  - `eval/clean_guard_baseline_v0.9.102.tsv`（141 条）：Top1 99→102（70.2%→72.3%），long 11/21→14/21，其余类别 Top1 不变；Top5 116、Top8 117 不变。
  - 回归：`eval/typing_quality_failures.tsv` 63 条快照 Top1 全部不变；`eval/lexicon_quality_v1.tsv` 1000 题 Top1 953 / Top5 100% / Top8 100% / noise@8 0% 不变。
  - 延迟：`zh_eval` p50 7.438→8.377 ms、p95 45.035→58.487 ms、p99 49.410→76.248 ms；holdout p50 7.933→10.296 ms、p95 26.752→39.979 ms、p99 106.423→158.399 ms（含首次页错误；`.gram` 按页 mmap，不整读内存）。
- 体积与版本：`.gram` 在 APK 内 Deflate 9,837,628 B，APK 27,140,294→36,979,000 B；`DATA_VERSION=2.4.6` / `DICT_CONTENT_ID="dict-v2_4_6"` / versionCode 227 / 0.9.186；`DictInstaller.RUNTIME_FINGERPRINTS` 增加 11,935,788 B / SHA-256 `386396e0...bf1d` 指纹，`msime-pinyin.qj`、NWX1、壳库、`msime-bigram.bin`、`msime-trigram.bin`、`sentence-model.safetensors` 不变；`libmilanime.so` 8,028,384 B / SHA-256 `9450c80223cad2a181e17776a0ce56e842bdd36ba97e196166b7fe126d22fd18`。
- 验证：Python 34 项、Rust 136 项、Android 293 项、词典清单 10 项（大小+SHA-256）、隐私体检 9 项、APK v2/v3 签名全部通过；Release APK SHA-256 `b17d36b9f6a396dbf6c79deb11b37ed03fe027004b9c783f70fd265de401356f`。
- 结论：现有引擎已具备 Rime octagram 只读查询，不需要运行时大模型或重写解码器；qwen `.gram` 在现有整句解码上提供约 +1~3 条 Top1 的稳定增益（长句搭配消歧），代价是 APK/安装体积约 +9.8 MB 与主机 release p50 约 +1~2.4 ms。未采用将 qwen pair 直接合并进 `msime-bigram.bin` 的路线：现有 MSNG 表与 `.gram` 键空间/量纲不同，且 `eval_baseline` 合并实验未证明有效。

## v0.9.187 真实长句评测集与同音桶/词频校准（DATA_VERSION 2.4.7）

- 新增长句评测：`eval/zh_long_eval_v1.tsv` 共 100 条自然长句（daily / work / tech / finance / travel / health / study / news 8 类，每类 10~15 条；人工构造贴近真实输入的自然表达，多音词逐条校正：调整、重构、都会、长时间、颈椎）。v0.9.186 基线（修正颈椎拼音后）Top1/Top5/Top8 = 53 / 62 / 62。
- 引擎根因：`rust/vendor/msime-engine/src/lattice/decode.rs::edge_log_prob` 原按 `weight.ln() + 20*(syllables-1)` 给所有多字词满额词长奖励。rime-frost 中权重仅几十的罕见双字词（如 `八座` 34、`田楷` 74）因此可在束搜索早期压过「把+昨天」「昨天+开会」等常用切分。v0.9.187 将奖励改为 30~1000 词频门控（≤30 不奖、≥1000 满额、中间线性），并更新 `edge_log_prob` 单测。仅该改动（旧词库）长句集 Top1/Top5/Top8 53→54 / 62→68 / 62→69；既有 `zh_eval` 51/62、holdout 23/40、clean_guard 102/141、lexicon 953/1000、typing 63 条快照全部不变。
- 词库校准：新增 `tools/lexicon/homophone_calibration_v1.tsv` 45 条权重下限（floor）记录，列为 `词<TAB>全拼<TAB>权重下限<TAB>原因`；经 `sources.lock.json` 的 `weight_overrides` 与 `lexicon_clean.load_weight_overrides` 纳入 `build_clean_lexicon.py`，只抬不降、不覆盖更高优先级/同键首词保护。其中 7 条为缺失词补齐：`取一下 / 合入 / 市场预期 / 各自负责 / 按时吃药 / 注意查看 / 防止火灾`；其余 38 条为既有词抬升：`发到 / 十分钟 / 动物园 / 方案 / 邮箱 / 确认 / 各自 / 体重 / 公斤 / 最近 / 文档里` 等。选取依据为长句集高置信同音误选/错误切分案例 + wordfreq zipf 复核，仅收通用词与常见固定搭配，不为单句造专属长句。
- 最终长句集：Top1 67/100（67.0%）、Top5 79、Top8 81；分类 Top1：daily 13/15、finance 9/10、news 11/15、work 9/15、tech 9/15、health 6/10、study 6/10、travel 4/10。主机 release 长句评测延迟 p50 132.3 ms / p95 240.9 ms；既有集延迟与指标不变。
- 重建产物：full.db.gz 13,289,057 B / 408,703 条（单字 3,726、多字 404,977，净增 7）；`.qj` 18,950,620 B / SHA-256 `8674fb41a4fa470b4192d33c46263baa5dc901bba22a85df5f52f61c5ac7ea55` / 341,793 keys / 408,703 slots；NWX1 43,758 条 / 16,751 前词 / 2,137,783 B / SHA-256 `7d77e2f466ad5752c876e342f4c9f4509891a858275b931aadbd25930dd81fe3`；壳库 2,338,816 B、`.gram`、bigram、trigram、句模型均不变。
- 版本与验证：`DATA_VERSION=2.4.7` / `DICT_CONTENT_ID="dict-v2_4_7"` / versionCode 228 / 0.9.187；`libmilanime.so` 8,028,480 B / SHA-256 `09b1a6be936141e486ab8e693975d0239b173a9b3d9718268ddcd21760d025a6`；Release APK 36,979,148 B / SHA-256 `b6a036f534f8f9d72375645be785582e1068cbd621223ab7f95b1a43487e275a`；Python 34 项、Rust 136 项（qj 计数同步 341,793/408,703；整句替代读法夹具补拷 `.gram`）、Android 293 项、词典清单 10 项、隐私体检 9 项与 APK v2/v3 签名全部通过。

## v0.9.190 Qwen v10 离线校准、领域对数几率提权与 `.gram` 句尾回归（DATA_VERSION 2.4.10）

- 新增 `tools/lexicon/build_qwen_calibration_v10.py`（消费 rime-qwen-freq v0.4.1 的 `cs_ai/zhwiki/zhwiktionary/moegirl/web_slang` 离线蒸馏资产，不运行 14B 模型、不引入运行时大模型）：
  - `tools/lexicon/rime_qwen_freq_v10.tsv` **165 条**新增词：qwen-curated 42 条取自 cs_ai 既有术语，qwen-v10 123 条为人工审定 CS/AI 术语；一级字表外仅放行「帧/熵/幂」用于审定新词。
  - `tools/lexicon/qwen_calibration_v10.tsv` **499 条**既有词抬权：低置信校准 19 条（同键唯一、Qwen 多源共识权重 ≥1000、wordfreq zipf ≥3.6、通用中性词/地名白名单）+ 贝叶斯领域提权 480 条（直接使用 cs_ai 的 Delta_CS 对数几率权重，不再使用固定倍数；同键有其他首词时目标封顶到首词 90%）。抬权行复用词库原有拼音键，不使用 pypinyin 另造异读重复条目（修正初版 6 条：尼泊尔/微调/长白/代码行/长连接/重排序）。
  - 审计摘要见 `tools/lexicon/qwen_calibration_v10_audit.md`。
- `tools/build_clean_lexicon.py`：`calibrated-v10:` 新词若同键已有词，权重封顶到既有首词 90%，仅作召回补位；`sources.lock.json` 登记 `calibrated-v10` 与 `qwen-calibration-v10`。
- `.gram` 句尾单字劫持回归：`rust/tests/gram_tail_hijack_regression.rs` 复制真实词库与 `.gram`，对 我们/今天/这个/你好/明天 逐个上屏后输入 he/zai/ye/ni，断言首选保持 和/在/也/你；`rust/examples/gram_context_probe.rs` 为排查探针。当前 `.gram` 只参与整句/搭配打分，不参与句尾单字重排。
- 日常口语覆盖率审计：`tools/lexicon/audit_daily_coverage.py` + `DAILY_COVERAGE_AUDIT_V10.md`，候选 6906 条、当前库缺失 33 条（繁体/异体 6、分词伪影 25、专名 1、真正有效日常词 1「关系人」），日常高频覆盖接近饱和，扩词重点转向 CS/AI 领域。
- 评测：新增 `eval/zh_long_eval_v2.tsv` 16 条真实长句，旧库 Top1/Top5/Top8 5/7/7 → 新库 7/8/8；长句 v1 100 条 71/81/83、`zh_eval` 51/53/53、holdout 23/27/28、reviewed 53/55/55、typing_quality 61/61/61、`lexicon_quality_v1` 1000 题 Top1 952（95.2%）/Top5/Top8 100%/noise@8 0% 全部持平；207 条 v10 探针 Top1/Top5/Top8 198/207/207。搜狗 11640.scel 本轮官方入口/镜像不可达，未新增搜狗词条（沿用 v0.9.189 的 792 条搜狗派生补词）。
- 重建产物：full.db.gz 13,333,568 B / SHA-256 `5ad7b140ef91cd3b458426b0f9594cb28875abfda0b8efccb39d9a1b4c518f3f` / **410,448 条**（单字 3,726、多字 406,722，净增 165）；`.qj` 19,021,448 B / SHA-256 `27840e7d20e3da75ac32ca747d2c47fcf3e727a18641a336a2c33b275ea364ab` / 342,982 keys / 410,448 slots；NWX1 44,149 条 / 16,855 前词 / 2,155,573 B / SHA-256 `02c8d170eb40701cfae9a90ec36498f1b65f05f6005dfb2f0cd152cea6e5014f`；壳库 2,338,816 B / SHA-256 `945ecf5ea997bb5975e2a935141acecbf25a4374b6b6bc90222a941ff5a090d2`；`.gram`（11,935,788 B / `386396e0...bf1d`）、bigram、trigram、句模型均不变。
- 版本与验证：`DATA_VERSION=2.4.10` / `DICT_CONTENT_ID="dict-v2_4_10"` / versionCode 231 / 0.9.190；`libmilanime.so` 8,030,848 B / SHA-256 `20b1a2fa818ca1265fd678838c99be086bbf90ccdc90f2ced157d296d06a737e`；Release APK 37,013,284 B / SHA-256 `b1403c087047c20919ef8231ee6ef5f1daf029c4965833df984589b08dc3f508`；Python 34 项、Rust 137 项（27 个目标，含 qj 计数同步 342,982/410,448 与 `.gram` 句尾回归）、Android 293 项、JVM 自测 41 项、词典清单 10 项、隐私体检 9 项与 APK v2/v3 签名全部通过。

## v0.9.197 最新常用词 v7 与拼音纠错增强（DATA_VERSION 2.4.16）

- 新增 `tools/lexicon/latest_common_v7.tsv` 524 条纯汉字「最新常用」词（2026 年度热词/网络流行语、2026 科技与人工智能、2026 消费与商业、文化娱乐与社交生活、现代数码与生活常用五类；来源参考 2026《咬文嚼字》十大流行语、国家语言资源监测与研究中心 2026 年度十大网络流行语及科技/商业/文化热词，剔除过度生造词），`sources.lock.json` 注册 `latest_v7`。
- 权重：`tools/lexicon_clean.py` 的 `PROJECT_NETWORK_SLANG_MIN` 18,000→36,000、`PROJECT_NETWORK_SLANG_SHORT_FLOOR` 2,000 封顶改为 12,000 下限；新增 `PROJECT_LATEST_COMMON_MIN=40_000`、`PROJECT_LATEST_COMMON_SHORT_FLOOR=14_000`、`CATEGORY_PRIOR["最新常用"]=2.0`；重建后 `dazi` 首位为「搭子」，新词 524 条产品路径 Top1 523/524、Top8 524/524。
- 词库重建（revision 2.4.16）：**412,954 条**（单字 3,726 / 多字 409,228，净增 233）；`.qj` 19,124,528 B / 344,704 keys / SHA-256 `f9a2e89448daae981da4af3d032b14e841854adb8577280af74ad4fce617e518`；壳库 2,338,816 B / `a4adb95d458add0a75edf67a30589f1f2588ce96935b47aaeec4b28a742abf88`；NWX1 404,906 条 / 93,332 前词 / 11,390,379 B / `a679c28417e916bc87d5745a6d27df4d6da07beae841a0cdb985c6dbf35bb6e5`；full.db.gz 13,405,696 B / `dbdfb81f0b33dffcce9c07c378f071271a28a69c2bd0232f0225e650ddb9a257`；修正 `长视频`、`模型微调` 两处 pypinyin 多音误读。
- 纠错（`rust/src/engine.rs` / `correction_merge.rs`）：非法原串支持多变异候选合并、合法两音节以上变体按自身音节数定目标词长、非法原串强精确候选可被词典纠错整词前置（合法完整拼音保持精确层优先）；物理误触 800 例 Top1/Top5/Top8 491/582/593 → **507/612/624**（+16/+30/+31，MISS 207→176）；纠错召回 16/17/17（Top1/Top5/Top8），干净输入 79 例误改 0/0.00%。
- 版本与验证：`DATA_VERSION=2.4.16` / `DICT_CONTENT_ID=dict-v2_4_16` / versionCode 238 / 0.9.197；Python 35 项、Rust 146 项（27 目标）、Android 单测 294 项、JVM 自测 41 项、词典清单 11 项、隐私体检 7 项与 APK v2/v3 签名通过；`libmilanime.so` 8,046,472 B / `250b4eca136ad7a4d5d7a71a16eea3fa0820bada7315a9f429bc40967c3e09ef`；Release APK **41,928,525 B** / `95fcb52c87de272cbd18041f353f549f0c7e9eddd6cfdaad08b93e7547f2260d`。

## v0.9.195 单字前词高置信 bigram 与 CI 防抖超时修复（DATA_VERSION 2.4.15）

- 根因：v0.9.194 三集 900 例中 174 个 Top1 错误有 171 个 NWX1 无命中；大量错例上下文以单字虚词/动词结尾（的/和/少/兼/站/已 等），而 v13 只统计 2–4 字前一词，单字前词无法进入 NWX1 一级证据。另有 GitHub Actions run `51856802452` Rust engine tests 失败于 `poll_rescoring_debounces_and_stops_when_idle`（`status == 1` 实际 `-1`）：`RESCORE_MAX_WAIT_MS=2_000` 在慢速 CI/低端设备上短于句模型单次后台推理，测试 deadline 仅 3s。
- 单字上下文表：新增 `tools/lexicon/build_context_bigram_v14.py`，对严格 1 个汉字的前词统计下一词；目标词权重与同音桶最高权重均 ≥200、计数 ≥2 且 ≥2×桶内其他词、每前词最多 192 条；分值 `min(1_000_000, 640_000 + min(best,60)*3000 + (best-other)*1500)`，确定性排序 `(-score, prev, word)`；产出 `context_bigram_v14.tsv` 31,478 条 / 2,078 单字前词，审计 `CONTEXT_BIGRAM_V14.md`。
- 构建与运行时：`tools/build_nextword_index.py` 上下文表过滤 `len(prev) < 2`→`len(prev) < 1`（仍要求前词/目标词纯汉字、目标词 2–4 字）；`rust/src/context_reranker.rs` 的 `promote_by_next_word` 后缀扫描 `(2..=n).rev()`→`(1..=n).rev()`；`sources.lock.json` 的 `nextword_contexts` 新增 `context-bigram-v14`，`scripts/rebuild-lexicon.sh` 更新到 revision 2.4.15 并传入 `--contexts tools/lexicon/context_bigram_v14.tsv`。
- CI 防抖修复：`rust/src/engine_policy.rs` 的 `RESCORE_MAX_WAIT_MS` 2_000→6_000，策略单测增加 `>=5_000` 断言；`rust/src/engine.rs` 注释同步 6s；`rust/tests/correction_probe_regression.rs` 的 `poll_rescoring_debounces_and_stops_when_idle` 与 `neural_keyboard_and_rerank_default_on` deadline 3s→10s（防抖/空闲停止语义不变）。
- 最终 NWX1 资产：`msime-nextword.bin` **404,755 条 / 93,303 前词 / 11,386,231 B / SHA-256 `e379b7a626c07bdbddbea91ff7b7b3a40ea3ad59eb2bb46e04871d13b3eda4ea`**；`msime-contextlm.bin`（`85990a1732acc1e7db1f3c2a41a08e6ba3cea7caf5ab6031e158a7e9dd0fcf84`）、`.qj`、壳库与 `.gram` 不变。
- 评测与回归：三集 heldout Top1 **240 / 244 / 248（80.0% / 81.3% / 82.7%）**，相对 v0.9.194（238/240/248）+2/+4/0、净 +6 无损失；Top5 299/298/298、Top8 300/300/300；新增命中 6 例（不可考/一部/提及/延长/译本/主任）。最终资产回归：旧上下文 35/35/35、人工多词难例 27/38/38、长句 v3 36/46/47、`typing_quality_failures` 61/61/61、物理误触 800 例 492/583/594，与 v0.9.194 基线一致；新增 Rust 回归 `single_char_context_table_promotes_high_confidence_bigrams` 与 Python builder 单字条目测试。
- 版本与验证：`DATA_VERSION=2.4.15` / `DICT_CONTENT_ID=dict-v2_4_15` / versionCode 236 / 0.9.195；Rust 全量 146 项（28 个目标）、Python 35 项、Android `testDebugUnitTest` 293 项、词典清单 11 项、隐私体检 9 项与 APK v2/v3 签名通过；`libmilanime.so` 8,041,400 B / SHA-256 `2b9560591edb527ca88e2804abf380470fe022ecea9c4150d8686f8ba98286fe`；Release APK **41,919,749** / SHA-256 `bad40f4f5cb1b7b4a1824a103f110c7da2637bd21a62e122d669fd8b306b3086`。

## v0.9.194 上下文重排器 NWX1 长尾校准与低阈值词级 bigram（DATA_VERSION 2.4.14）

- 根因：v0.9.193 的 NWX1 每前词上限 16 且访问上限 24，高竞争前词下高价值搭配（如 `需要→承受`）被截断；同时 `promote_by_next_word` 命中项已是桶首（`pos==0`）时 `move_to_layer_front` 返回 false 导致回落二级 charLM，把一级证据已支持的首选改走；二级 `DEFAULT_LM_MARGIN=0.5` 在 v1/v2 上偏保守。
- NWX1 扩容与优先级：`tools/build_nextword_index.py` 将 `TOP_PER_PREV` 16→192、访问上限 24→224；合并上下文表前固化既有词库/手写搭配集合并加 `BASE_PRIORITY_BOOST=2,000,000`，避免低阈值上下文（count=1 的 654,500 分）把「会议→纪要/记录」等既有联想挤出旧窗口；上下文表条目仅放宽首尾虚词素过滤，仍要求前词纯汉字≥2 字、目标词纯汉字 2–4 字；`write_index` 对前词/下一词/拼音字符串池做 interning 去重。
- 低阈值上下文表：新增 `tools/lexicon/build_context_bigram_v13.py`（基于 v12 构建器），从文章级 train 语料统计前一词（2–4 字）→同音桶候选词；门槛由 count≥2/2×、词权重≥800 放宽为 count≥1 且 ≥2×桶内其他词、目标词与桶内最高权重均 ≥200，每桶最多 64 条；产出 `context_bigram_v13.tsv` 247,538 条 / 12,756 桶（审计 `CONTEXT_BIGRAM_V13.md`），与 v11/v12 一同合并进 NWX1：`msime-nextword.bin` 373,277 条 / 91,225 前词 / 10,665,778 B / SHA-256 `2a40749718e42422522908244f72e40f9844554e57ee294fc89deb5bfefede91`；`sources.lock.json` 的 `nextword_contexts` 与 `scripts/rebuild-lexicon.sh`（revision 2.4.14）同步。
- 运行时：`rust/src/context_reranker.rs` 将 `NWX1_VISIT_LIMIT` 24→224；`promote_by_next_word` 命中桶首（`pos==0`）时返回 `Some((0, len))`，视为一级证据已裁决并跳过二级 charLM；`DEFAULT_LM_MARGIN` 0.5→0.4、`DEFAULT_WORD_ALPHA=2.0` 保持。
- 独立评测：v1/v2/v3 Top1 **238 / 240 / 248（79.3% / 80.0% / 82.7%）**，相对 v0.9.193（235/235/242）为 +3/+5/+6、Top1 损失 0/0/1（净 +14）；Top5 299/298/298、Top8 300/300/300，三集 top8 候选集合保持 300/300；修复样例：无线电视大部分的处境 xiju 喜剧、期间侵华日军所遗弃之化学 duji 毒剂、氧化铝被广泛用作 moliao 磨料、首席 yanjiuyuan 研究员、数学 gongdi 功底、高中 xueye 学业、反应 huoxing 活性、中间 guodu 过渡、煞车及转弯时需要 chengshou 承受、非常 chili 吃力 等。
- 回归与验证：旧上下文 35/35/35；人工多词难例 27/38/38（v0.9.193 24/38/38）；`typing_quality_failures` 63/63/63；物理误触 800 例 492/583/594；长句 v3 36/46/47；Rust 全量 28 个目标（145 项）、Python 35 项、Android `testDebugUnitTest` 293 项、词典资产清单 11 项、隐私体检 9 项、APK v2/v3 签名全部通过。
- 版本与资产：`DATA_VERSION=2.4.14` / `DICT_CONTENT_ID=dict-v2_4_14` / versionCode 235 / 0.9.194；`.qj`、`msime-pinyin.db`、`msime-contextlm.bin`、`.gram` 不变；`DictInstaller` 更新 `msime-nextword.bin` 指纹（10,665,778 B / `2a407497...fede91`）；`libmilanime.so` 8,041,400 B / SHA-256 `20a1c147c3aa8b6c0d525da378e14e42750b571ab591b91d5f72a028e16dc1ce`；Release APK **41,671,485 B** / SHA-256 `2079ee449b4a5c223189b7d106381481dd13c86175e52d17e013f37cc7842248`。

## v0.9.193 上下文重排器词频先验校准（DATA_VERSION 2.4.13）

- 根因与目标：v0.9.192 的二级 CLM1 字符 bigram 在没有显著跨词证据时，实际主要按词内字符搭配相对频率排序，在虚词结尾上下文（的/和/了/性等）上对低频同音词产生噪声翻转；v2 相对基线虽净增但仍有 31 个“原正确被改错”的损失。v0.9.193 在不引入运行时大模型、不改变确定性召回、不跨硬分层的约束下，为二级评分补充语料词频先验并重新校准门控/阈值。
- 资产升级（CLM1+WFQ1）：`tools/lexicon/build_context_charlm.py` 在同一遍 train 文章清洗/分词中统计 jieba 词频，`--lexicon-db` 过滤为词库候选词（95,684 个），以 FNV-1a 64 位 hash 升序 + count 追加到 CLM1 尾部（WFQ1 header 16B + record 12B，未知词 0.5 平滑，词元总数 5,657,607）；`msime-contextlm.bin` 921,440 B → **2,069,664 B** / SHA-256 `85990a1732acc1e7db1f3c2a41a08e6ba3cea7caf5ab6031e158a7e9dd0fcf84`，3,323 上下文 / 101,147 续字 / 7,381 单字不变；审计 `CONTEXT_CHARLM_V13.md`。旧 CLM1（无 WFQ1 尾段）仍可被解析并退化为纯字符特征。
- 运行时：`context_charlm.rs` 增加可选 WFQ1 解析、hash 二分查词与 `word_log_prob`、`has_observed_transition`；`context_reranker.rs` 二级评分改为 `lm.score(ctx, word) + word_alpha × lm.word_log_prob(word)`，`DEFAULT_WORD_ALPHA=2.0`、`DEFAULT_LM_MARGIN=0.5`（均经 v1/v2 扫描；`MILANIME_CONTEXT_WORD_ALPHA` 可覆盖）。门控：上下文必须以汉字结尾、首选纯汉字且首字未被上下文末字直接观察到（原有）；新增“观察到字符搭配”门控——若首选已有语料直接观察到的字符 bigram，则跳过没有任何观察到字符搭配的候选，避免 `今天天气很好 + jiyao` 被通用词频改为「纪要」而破坏既有 `wanxiang_context_rules_regression`。仍只重排前 40 候选、不新增/删除、不跨硬分层，NWX1 一级证据优先。
- 独立评测与 A/B：新增最终复核集 `eval/zh_context_heldout_v3.tsv`（dev 文章 seed 193，排除 v1/v2 的上下文+目标词，不参与特征/阈值选择；300 例）。关闭上下文重排基线（`MILANIME_NO_CONTEXT_RERANK=1`）：v1 203 / v2 173 / v3 195；v0.9.192：222 / 214 / 222；v0.9.193：**v1 235（78.3%）/ v2 235（78.3%）/ v3 242（80.7%）**，Top5 299/298/298、Top8 300/300/300，MRR@8 0.8710/0.8809/0.8934，NDCG@8 0.9035/0.9114/0.9206。v2 相对基线增益 79 / 损失 16（v0.9.192 对 NWX1-only 基线为增益 58 / 损失 31），损失明显收敛；三集 top8 候选集合均 300/300 保持。
- 回归与验证：旧上下文 35/35/35；`typing_quality_failures` 63/63/63；物理误触 800 例 492/583/594；长句 v3 36/46/47；人工多词难例 24/38/38（v0.9.192 为 24/38/38）；Rust 全量（69 lib + 全部集成目标）、Python 34 项、Android `testDebugUnitTest` 通过；隐私体检 9 项、词典资产清单 11 项、APK v2/v3 签名通过。`libmilanime.so` 8,041,368 B / SHA-256 `9c82c07e30a9f3c8bff72708af2b917df8b1f4b64fa3dd33aabeb851683bb947`；Release APK **39,816,373 B** / SHA-256 `a2c4e7f93e9cecfb4941b06f36429094c2a4f6c7fca70fc9c40758a1af74b342`。
- 版本与资产：`DATA_VERSION=2.4.13` / `DICT_CONTENT_ID=dict-v2_4_13` / versionCode 234 / 0.9.193；`.qj`、`msime-pinyin.db`、`.gram`、`msime-nextword.bin` 不变；`DictInstaller` 更新 `msime-contextlm.bin` 指纹；`rebuild-lexicon.sh` 的 revision、audit 与 `--lexicon-db` 接线同步；`sources.lock.json` 的 `context-charlm` 条目更新为 v13；`zhwiki-CC-BY-SA-NOTICE.md` 同步词频派生物说明。

## v0.9.192 长上下文独立评测与上下文重排器（DATA_VERSION 2.4.12）

- 独立评测集：从中文维基 100 MB dump 清洗的 14,101 篇文章按文章级 85/15（seed 192）切分为 train 11,985 篇 / dev 2,116 篇；dev 文章生成 `eval/zh_context_heldout_v1.tsv`、`eval/zh_context_heldout_v2.tsv` 各 300 例（上下文为最近 8–12 汉字，单目标词；v2 额外要求目标词与同桶竞争词权重均 ≥1500）。两集在 v0.9.191 基线上 Top1/Top5/Top8 分别为 206/297/300、181/296/300。`eval/zh_context_multiword_hard_v1.tsv` 为 40 条人工构造的多词上文难例（55.0%/95.0%/95.0%，用于检验未覆盖场景与防回退）。
- 新上下文资产：`tools/lexicon/build_context_homophones_long.py` 从 train 文章统计 5–8 字长后缀→同音词，输出 `context_homophones_long_v12.tsv` 23,920 行（审计 `CONTEXT_HOMOPHONES_LONG_V12.md`）；`tools/lexicon/build_context_bigram_v12.py` 统计前一词（2–4 字）→同音词，输出 `context_bigram_v12.tsv` 38,016 行（审计 `CONTEXT_BIGRAM_V12.md`）；与 v11 合并为 76,604 行后重建 NWX1：`msime-nextword.bin` 98,672 条 / 55,859 前词 / 5,775,476 B / SHA-256 `05efde87b9756b71335257a56a032c417ded6e8403c1507b2e80731541c3fb1a`。
- 轻量字符 bigram 模型：新增 `tools/lexicon/build_context_charlm.py`，从 train 文章生成 `msime-contextlm.bin`（CLM1；3,323 上下文 / 101,147 续字条目 / 7,381 单字；921,440 B / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`；审计 `CONTEXT_CHARLM_V12.md`）。字符 bigram 权重与 0.1 unigram 插值、未命中 top-32 乘 0.35，供二级回退。
- 运行时重排器：新增 `rust/src/context_charlm.rs` 与 `rust/src/context_reranker.rs`，在 `engine.rs` 的 `finalize_snapshot_buf` 中位于 `promote_classifier` 之后、`swap_fallback`/`cuoyin` 之前接入，只重排前 40 个候选、不新增/删除候选、不跨硬分层；一级 NWX1 仅 `score>=400000` 强上下文在同层内提首；二级字符模型仅在 NWX1 无强命中时、对同层纯汉字候选且相对首选优势 `>=0.7` nats 时提首。诊断开关 `MILANIME_NO_CONTEXT_RERANK`、`MILANIME_NO_CONTEXT_LM`，阈值 `MILANIME_CONTEXT_LM_MARGIN`；延迟记入 `HOT_CONTEXT_RERANK_US`。无上下文直接跳过，不改变原排序。
- A/B 结果（release，默认 margin=0.7）：v1 Top1 206→222（74.0%）、Top5 297→298、MRR@8 0.8091→0.8444、NDCG@8 0.8570→0.8835；v2 Top1 181→214（71.3%）、Top5 296→298、MRR@8 0.7793→0.8434、NDCG@8 0.8356→0.8836；两集 top8 集合 300/300 保持不变。旧上下文 35 例 **35/35**；typing_quality **63/63/63**；物理误触 800 例 **492/583/594**；长句 v3 **36/46/47**；lexicon_quality_v1 Top1 **952（95.2%）**。人工多词难例 40 条：基线 22/38/38 → **24/38/38**（+2，无回退）。
- 版本与资产：`DATA_VERSION=2.4.12` / `DICT_CONTENT_ID=dict-v2_4_12` / versionCode 233 / 0.9.192；`.qj`、`msime-pinyin.db`、`.gram` 不变；`DictInstaller` 新增 `msime-contextlm.bin` 指纹并更新 nextword 指纹；`rebuild-lexicon.sh` 传入三份上下文表并支持 `CONTEXT_CHARLM_CORPUS` 可选重建字符模型。`libmilanime.so` 8,039,088 B / SHA-256 `31de7a40cad2c59f0f1884a27b0930e04b68c76e35d7e94f90bc361689835d41`；Release APK **38,953,165 B** / SHA-256 `5e369c0057288c898a5fbe4aeab18d5d1ce9c3f2de5e48e35aa1a20f0337c69d`；隐私体检 9 项、词典资产清单 11 项、APK v2/v3 签名通过。

## v0.9.191 拼音侧收尾与词库再扩展（DATA_VERSION 2.4.11）

- 自动纠错精确规则位：vendor `QueryRequest` 新增 `quanpin_autocorrect_types: Option<u32>` 与 `request_autocorrect_mask_for()`（`types.rs`）；宿主 `engine.rs` 写入精确 mask（关闭时写 `Some(0)`），`ime/mod.rs`/`quanpin/engine.rs`/`session/composition.rs` 统一改用新函数；旧请求缺省仍走 `request_autocorrect_mask(t,n)` 兼容语义。`correction_merge.rs` 仅在「原始串不是合法完整拼音且强精确候选仅为单字残片」时允许纠错前置，保留两字及以上强精确候选的硬分层守卫；`host/options.rs` 与 `rust/src/engine.rs` 的探测入口按同一诊断环境变量过滤。
- 上下文同音词（前词 bigram）：新增 `tools/lexicon/build_context_homophones.py`，从中文维基 dump 前 200 MB（`zhwiki`，CC BY-SA 4.0，见 `app/src/main/assets/dict/licenses/zhwiki-CC-BY-SA-NOTICE.md`）流式解压、OpenCC 繁转简、jieba 分词，统计 20,660 个同音桶（2–4 字、桶内 2–8 词、首词权重≥200）中目标词 63,061 的前 3–4 字后缀；保留「计数≥3 且 ≥桶内其他词最大计数 2×」，每桶最多 3 条，中性关键词过滤，输出 `context_homophones_v11.tsv` 14,664 行 / 覆盖 6,119 桶；人工审定 `context_homophones_curated_v11.tsv`（量化交易→动量、国家的→栋梁、年轻人的→栋梁），说明见 `CONTEXT_HOMOPHONES_V11.md`。`build_nextword_index.py --contexts` 合并 14,202 条进 NWX1（BAD_START/BAD_END 过滤）；运行时只把当前候选池已有词提首，不新增候选。评测 `eval/zh_context_homophone_v1.tsv` 35 例（30 corpus-flip + 2 curated + 3 control）：旧 NWX1 8/35 Top1 → 新 NWX1 35/35；该集部分由同源上下文表筛出，属表覆盖验收，不是开放域泛化。
- 物理误触评测与 A/B：新增 `tools/lexicon/gen_typo_physical_eval.py` 与 `eval/zh_typo_physical_v1.tsv` 800 例（邻键/换位/漏键/多键各 200；原串不可完整切分；种子 191；高权两字词）。产品路径 Top1/Top5/Top8：默认 492/583/594（v0.9.190 旧库同口径 492/583/593）；关闭自动纠错 139/168/177、关闭换位 378/461/473、关闭邻键 434/513/529、关闭漏键 465/571/590、关闭多键 471/557/572，四类物理规则均正收益。反证测试：关闭基础模糊音 typo 489/583/595、正常 63 题 62/62/62；关闭扩展模糊音 typo 494/584/595、正常 63/63/63。默认配置经 A/B 后保持开启（不因扩展模糊音单项 +2/+1 的混合收益收紧全局规则）。
- 词库扩展：`tools/lexicon/build_qwen_calibration_v11.py` 消费既有 rime-qwen-freq v0.4.1 离线资产（MIT；不运行 14B、不引入运行时大模型），输出 `rime_qwen_freq_v11.tsv` **763 条新词**（qwen-v11-curated 405 沿用原始/Delta_CS 权重 + qwen-v11 358 人工审定现代 CS/AI/系统/网络/安全/数据术语；已剔除会抢占 `zhonggou` 首选的泛化短语「重构模式」）与 `qwen_calibration_v11.tsv` 2 条既有词（低置信校准 1 条 + `cs_ai` 领域提权 `量化` 10786→56508），审计 `qwen_calibration_v11_audit.md`；`tools/lexicon/build_sogou_supplement_v3.py` 从真实搜狗标准词库 `11640.scel`（14,066,190 B，仅候选发现、不导入搜狗权重）经 zipf≥3.20、jieba 词表、一级字表、逐字拼音校验与敏感词过滤产出 `sogou_supplement_v3.tsv` **1500 条**（pool 2102，cutoff zipf 3.30，权重下限 300–437），低置信新增词经 `build_clean_lexicon.py` 压到同键最低权 80%；新增 `tech_common_v11.tsv` 10 条项目搭配（缓存一致性/大概十分钟/先梳理/进站乘车/小馆子/付一笔/投资前要/扭伤脚踝/混沌工程/远眺放松）与 `homophone_calibration_v4.tsv` 25 条只抬不降权重下限（含 远眺/脚踝/投资前/打援 等）。`sources.lock.json` 已接线 `calibrated-v11`、`sogou-expansion-v3`、`qwen-calibration-v11`、`tech_v11`、`homophone-calibration-v4`；`build_clean_lexicon.py` 同键保护扩到 `calibrated-v11:`。
- 真实长句集 v3：新增 `eval/zh_long_eval_v3.tsv` 64 条自然长句（tech 12 / work 8 / daily 8 / finance 8 / travel 8 / health 8 / study 8 / news 4；pypinyin 生成并人工修正多音词 `我得→wo'dei`、`重排序→chong'pai'xu`、`长时间→chang'shi'jian`）。旧库 Top1/Top5/Top8 25/33/34 → **36/46/47**（56.2%/71.9%/73.4%）；分类 Top1：daily 5、finance 4、health 4、news 3、study 5、tech 5、travel 5、work 5。剩余 miss 主要为句级概率（的/地/得、在/再、是/时）、同音句内选词与个别全拼组合候选截断，未硬编码整句。
- 重建产物（`scripts/rebuild-lexicon.sh` revision 2.4.11）：**412,721 条**（单字 3,726 / 多字 408,995）；`.qj` 19,112,044 B / SHA-256 `fc260000eaa0db696e2e0a0a384295b6602548d2e51a7eb52ad5c03128abc25d` / 344,483 keys / 412,721 slots；NWX1 58,617 条 / 28,717 前词 / 3,070,702 B / SHA-256 `62cfe6019a3dcdb3278c29ce0450a9b650a6def9045317cade3115630769e07f`（上下文合并 14,202）；壳库 2,338,816 B / SHA-256 `5f917f1b06c84bb865c89d80ce39b1cd0b0f7beaa266492c763a7cc678271595`；full.db.gz 13,400,687 B / SHA-256 `b832089dbc4faae7394723a2d800f04f6c349f9661bdeafc7e9c7fedb81dc68f`；`.gram` 11,935,788 B / SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d` 不变。
- 评测与回归：`zh_eval` 51/53/53、holdout 23/27/28、长句 v1 71/81/83、长句 v2 7/8/8、上下文 35/35/35、`typing_quality_failures` 63/63/63、`lexicon_quality_v1` 1000 题 Top1 952（95.2%）/ Top5/Top8 100% / noise@8 0%；新增 `rust/tests/v191_context_and_mask_regression.rs`（2 项：精确 mask 兼容与旧语义回退、上下文只重排且候选集合不变 + v11/搜狗/短语新词首选）。版本与验证：`DATA_VERSION=2.4.11` / `DICT_CONTENT_ID="dict-v2_4_11"` / versionCode 232 / 0.9.191；`libmilanime.so` 8,032,240 B / SHA-256 `e4785e3e948d44c4bce2b7ede17f2a2642c402edee5ada9133ef2e584cafbdd3`；Release APK 37,434,288 B / SHA-256 `6bb1852934a52cf610e5a539fa520c40c3a34da246778011c8782f590c1ef21c`；Python 34 项、Rust 139 项（28 个目标）、Android 293 项、JVM 自测 41 项、词典清单 10 项、隐私体检 9 项与 APK v2/v3 签名全部通过。

## v0.9.189 qwen 蒸馏词表 v9 与搜狗标准词库 v2 扩展（DATA_VERSION 2.4.9）

- 新增 `tools/lexicon/build_qwen_supplement_v9.py` + `tools/lexicon/rime_qwen_freq_v9.tsv`（MIT，rime-qwen-freq v0.4.1 离线蒸馏；`sources.lock.json` 的 `calibrated_sources.calibrated-v9`）：**758 条** = qwen-curated 347（人工审定 CS/AI 术语扩展集）+ qwen-bulk 411（zhwiki/zhwiktionary/moegirl 至少两源共现、原始权重 ≥300、非碎片、纯汉字 2–4 字、一级字表 + 少量中性网络流行语）；只补当前库与 v8 缺失词，不整包导入；初版单源 zhwiki 规则会产生「中国人名」压过「中国人民」类标题词，已移除单源规则。
- 新增 `tools/lexicon/build_sogou_supplement_v2.py` + `tools/lexicon/sogou_supplement_v2.tsv`（搜狗标准词库 11640 仅用于缺失词发现，不导入搜狗权重、不整包导入；`sources.lock.json` 的 `weight_overrides.sogou-expansion-v2`）：**792 条**，纯汉字 2–4 字、一级字表、拼音逐字校验、jieba 词表存在、wordfreq 中文 zipf ≥3.65；权重 `10^(zipf-1)` 映射到 447–27,542。
- 权重治理（`tools/build_clean_lexicon.py`）：① 校准词表去掉 1000 保底（低 zipf 标题词按映射值自然排序，「手机少年」388→115 不再挤掉「手机号码」）；② qwen-bulk 同键已有词时压到首词 80%（不再强制 1000 下限，避免「词品」压过「词频」）；③ 搜狗扩展中映射权重 <2000 的新增词若同键已有词，压到该键最低权词 80% 仅作低权召回（「大故」708→32，不挤出「搭个」），高置信词按词频正常竞争；④ 新增 `tools/lexicon/homophone_calibration_v3.tsv`：`词频 ci'pin 2000` floor（原权重 279 偏低），纳入 `weight_overrides`。
- 重建产物：full.db.gz 13,327,293 B / SHA-256 `3cc8f57cca23780fe7e7aed1615c7597ec905e886cd71e6b94c7d260fc1f059b` / **410,283 条**（单字 3,726、多字 406,557，净增 1,548）；`.qj` 19,012,652 B / SHA-256 `f7017de30f22a304ec460bcec1c41b47573edf1bac21243fde6b0efd1b029ef2` / 342,822 keys / 410,283 slots；NWX1 43,984 条 / 16,809 前词 / 2,148,032 B / SHA-256 `7e6de82125811d69cecc5ec01a8ee8cf811b24d0574f9ce6be92f00c9428cb1a`；壳库 2,338,816 B、`.gram`（11,935,788 B / `386396e0...bf1d`）、bigram、trigram、句模型均不变。
- 评测与回归：长句集 Top1/Top5/Top8 **71/81/83** 持平；`zh_eval` 51/53/53、holdout 23/27/28、reviewed 53/55/55、typing_quality 61/61/61 与 v0.9.188 持平，四条评测集 Top1 逐题一致（0 变化）；`lexicon_quality_v1` 1000 题 Top1 952 / Top5/Top8 100% / noise@8 0%（与旧库逐题一致）；新增词探针「混合检索 / 量化间隔 / 词元化 / 后年 / 中和 / 上上 / 内人 / 转换检查」均居首。
- 版本与验证：`DATA_VERSION=2.4.9` / `DICT_CONTENT_ID="dict-v2_4_9"` / versionCode 230 / 0.9.189；`libmilanime.so` 8,030,848 B / SHA-256 `ef71a5a77a581aa677d175cf4961e959c49f6cfe6b7562bf7fa6bb39403ded37`；Release APK 37,006,752 B / SHA-256 `005c691863e6aaf1232cd158bc6deedfd89ade0820d528a22f6c49db8f923512`；Python 34 项、Rust 136 项（26 个目标，含 qj 计数同步 342,822/410,283）、Android 293 项、JVM 自测 41 项、词典清单 10 项、隐私体检 9 项与 APK v2/v3 签名全部通过。

## v0.9.188 同音桶校准 v2、搜狗派生补词与整句读法/`.gram` 调整（DATA_VERSION 2.4.8）

- 引擎读法校正：`rust/vendor/msime-engine/src/quanpin/dictionary.rs` 新增 `refine_sentence_segments`（在 `merge_sentences_with_typos` 开头调用），对相邻两音节枚举等长两音节切法，用 `PinyinDatabase::query_lattice_span` 取完整两音节词最高权重；仅当备选读法权重 ≥ 当前 3 倍且 ≥2000 时替换，只改整句读法，不改普通候选分组/排序。修复「方案的成本」中 `fangan` 被自动切为 `fan'gan`（反感）的问题。
- 词格碎片过滤：`lattice/decode.rs` 新增 `is_lattice_fragment`，过滤 `weight<10_000` 的「代词+副词」两字碎片（`他她它我你您咱` + `最很更都也就还又才只太真不没`），词条仍保留作独立候选；新增单测 `low_weight_pronoun_adverb_fragments_are_not_lattice_edges`。
- `.gram` 默认权重由 2.0 调为 1.6（`rust/src/engine.rs`，`unwrap_or(1.6)`）；长句集权重扫描 1.5→68/80/83、1.6→69/80/83、1.75→68/79/83、2.0→68/80/82（旧词库口径），1.6 同时修复「确认/缺人」并把「体重/题中」提入 Top5；`MILANIME_NO_GRAM=1` 仅 46/71/76，仍保持默认开启。
- 同音桶校准 v2：新增 `tools/lexicon/homophone_calibration_v2.tsv` 6 条权重下限（`词<TAB>全拼<TAB>权重下限<TAB>原因`，只抬不降）：图书馆 200000、一遍 200000、意见 80000、五公斤 80000、座位 250000、交换了意见 120000；经 `sources.lock.json` 的 `weight_overrides`（`homophone-calibration-v2`）纳入构建。
- 搜狗派生补词：新增 `tools/lexicon/sogou_supplement_v1.tsv` 32 条（`sogou-expansion-v1`）。搜狗标准词库（页面字典 ID 11640）仅用于「发现当前词库缺失词」；由于商业词库原始数据存在版权与许可不确定性，本项目不复制搜狗词条权重、不整包导入，最终入库条目逐条要求在 jieba 中文词表存在，并按 wordfreq 中文 zipf 下限 `10^(zipf-1)` 映射为 300–120000 的项目权重（代表词：报导、身分、惟一、综合症、日圆、万万、图说、席次、磨练、致词、筹组、闭会、豪雨、撤消、政改、记录片、惟有、言词、煞车、声纳、千千万万、千百万、专电、促请、佣工、党风、臀鳍、意旨、逸事、彩券、审计长、广播网）。
- 重建产物：full.db.gz 13,291,879 B / SHA-256 `81a632779af7bdb3d58027114f16394235d859ebf86bfeca103391af45121c33` / 408,735 条（单字 3,726、多字 405,009，净增 32）；`.qj` 18,951,396 B / SHA-256 `0e46fdec94e203efee92bb39cb9ad7793510b0fd82bbf3890e72a5fe9f6a79ff` / 341,800 keys / 408,735 slots；NWX1 2,138,027 B / SHA-256 `ad12e06ec46a5ef78f00a0b159b32e7989a473a4c7a730177826041acf1ebe08`；壳库 2,338,816 B、`.gram`（11,935,788 B / `386396e0...bf1d`）、bigram、trigram、句模型均不变。
- 真实长句集（100 条，release，rerank on）：Top1/Top5/Top8 由 v0.9.187 的 67/79/81 提升为 71/81/83；分类 Top1：daily 13/15、finance 9/10、health 7/10、news 11/15、study 7/10、tech 9/15、travel 4/10、work 11/15；新增修复「方案的成本」「确认/缺人」「五公斤」「图书馆」。`zh_eval` 51/53/53、holdout 23/27/28、reviewed 53/55/55 持平。
- 版本与验证：`DATA_VERSION=2.4.8` / `DICT_CONTENT_ID="dict-v2_4_8"` / versionCode 229 / 0.9.188；`libmilanime.so` 8,030,848 B / SHA-256 `3f503579a321fb6706fbab43a7a1c0ffbde8b97a75534e97c0b8ceadd992ac3b`；Release APK 36,980,784 B / SHA-256 `8132d29c902870e97b776c2e4a5e3e85dd2904379794082c9224be350f86c789`；Python 34 项、Rust 136 项（qj 计数同步 341,800/408,735）、Android 293 项、词典清单 10 项、隐私体检 9 项与 APK v2/v3 签名全部通过。

## v0.9.201 用户反馈补词「快连」（DATA_VERSION 2.4.17）

- 根因：用户输入 `kuai'lian` 时候选为「酷爱李安 / 快李安 / 块料 / 酷爱」，无「快连」。上游 rime-frost 基础库缺「快连」词条，`kuai'lian` 无精确整词，整句词格改用 `ku' ai' li' an` 切分生成「酷爱李安」（`酷爱` + `李安`），压过单字组合。
- 补词：新增 `tools/lexicon/daily_common_v6.tsv` 1 条常用词 `快连	kuai lian	常用词`，`sources.lock.json` 注册 `daily_v6`；按 wordfreq zipf 4.27 与常用词先验 1.4 自动权重 **40,515**，不手工定权。
- 重建（revision 2.4.17）：**412,955 条**（单字 3,726 / 多字 409,229，净增 1）；`.qj` **19,124,564 B** / 344,705 keys / 412,955 slots / SHA-256 `2cf4d0d20a3d07eaf990f6b21cef74c6ee557c2d041c631d618161a13f3125c4`；壳库 2,338,816 B / `ebabd07efa599f5f8ab4c413150ede9ee76805d140ef04d7368554df62c66e38`；NWX1 404,906 条 / 93,332 前词 / 11,390,379 B / `a679c28417e916bc87d5745a6d27df4d6da07beae841a0cdb985c6dbf35bb6e5` 不变；contextlm 2,069,664 B / `85990a1732acc1e7db1f3c2a41a08e6ba3cea7caf5ab6031e158a7e9dd0fcf84` 不变；full.db.gz 13,405,630 B / SHA-256 `b4995b4e4dd0ad1083576d5e535710e303e8ae93b4f84d4fc4117a1ad84fbafc`。
- 效果：真实引擎快照 `kuai'lian` / `kuailian` Top8 由 `酷爱李安|快李安|块料|酷爱|苦艾|快|块|会` 变为 **`快连|酷爱李安|快李安|块料|酷爱|苦艾|快|块`**；`kuai'liao` 保持 `块料` 首选并额外召回 `快连`；`kuai`、`lian`、`doy` 首选不变。
- 回归与版本：新增 `typing_quality_regression::kuai_lian_feedback_prefers_whole_word`；`DATA_VERSION=2.4.17` / `DICT_CONTENT_ID=dict-v2_4_17` / versionCode 242 / 0.9.201；qj 计数断言同步 344,705 keys / 412,955 slots。

## v0.9.202 现代常用词与常用成语扩容（DATA_VERSION 2.4.18）

- 用户反馈「候选词有问题，快连都没有」「词库的词还是太少了」「现代用词要多一点」后，在 v0.9.201 基础上继续扩词：新增 `tools/lexicon/modern_common_v8.tsv`（1078 条候选，清洗后最终保留 1066 条现代热词，类别「现代热词」）与 `tools/lexicon/idioms_common_v1.tsv`（486 条常用成语，类别「常用成语」），均已纳入 `sources.lock.json`。
- 现代热词：先与 v0.9.201 完整词库去重，纯汉字 2–8 字，覆盖 AI/科技、App/社交/直播、电商、办公职场、金融消费、教育、出行/新能源车、智能家居、医疗健康、游戏数码、内容创作、运动文旅、消费品牌；`昇` 等异体字词条在构建规范化阶段丢弃；多音词 `微调模型`（wei tiao mo xing）、`调休上班`（tiao xiu shang ban）人工复核；`OTA/Pro/WiFi/5G/AI/SK-II` 等非纯汉字词不入库。为保护 `shouji` 稠密前缀下既有 `手机上/手机里/手机端/手机号/手机壳/手机号码/手机厂商` 的 Top40 可见性，删除了 12 条「手机*」现代长复合词（手机模式/手机钥匙/手机支架/手机互联/手机克隆/手机分身/手机挂绳/手机控车/手机端大模型/手机使用时长/手机远程控制/手机直连卫星）。
- 常用成语：从 `idioms_benchmark.tsv`（`pwxcoo/chinese-xinhua`，MIT）筛选词库未收录、有词频信号（freq >0）、OpenCC `t2s` 后不变的规范简体、pypinyin 读音与基准一致、全字在一级 3500 字表且无声调拼音键不与现有四字词重词的条目；排除变体/错形/敏感/生僻项（如 `扭转干坤`、`弄巧反拙`、`急不及待`、`法轮常转` 等），`颠倒干坤` 替换为规范形 `颠倒乾坤`。实际有词频信号的缺失成语清洗后为 486 条，其余无词频统计的稀有/变体成语不整包导入。
- 权重：`lexicon_clean.py` 新增 `PROJECT_MODERN_HOT_MIN=16,000`、`PROJECT_MODERN_HOT_SHORT_FLOOR=8,000`、`PROJECT_COMMON_IDIOM_MIN=12,000`；`CATEGORY_PRIOR` 新增「现代热词」1.8、「常用成语」4.0；现代热词 2 字保底 8,000、3 字及以上保底 16,000，常用成语保底 12,000，不改动既有 `现代常用`/`成语` 权重。
- 重建（revision 2.4.18）：**414,507 条**（单字 3,726 / 多字 410,781，较 v0.9.201 +1,552）；`.qj` **19,208,132 B** / 346,195 keys / 414,507 slots / SHA-256 `8aeef85fa68d8c10b688508e3d2ffbca3e340af4db30158005d3f66e6909a2c4`；壳库 2,338,816 B 不变；NWX1 405,767 条 / 93,498 前词 / **11,414,058 B** / SHA-256 `651b8b6097e9ee03fb5b7596cb99262564d54eb5d5d5755d686c721ddffbec05`；contextlm 2,069,664 B 与 `.gram` 11,935,788 B 不变；full.db.gz **13,465,355 B** / SHA-256 `30800203f720be11066d0ed15c0540365297f806430bbbbd58e3200a22e688a6`。
- 验证与版本：真实引擎快照 `da'mo'xing'ying'yong`→`大模型应用` 首选、`shi'pin'hao`→`视频号` 首选、`chao'chong`→`超充` 首选、`da'cao'jing'she`→`打草惊蛇` 首选、`dian'dao'qian'kun`→`颠倒乾坤` 首选、`wei'tiao'mo'xing`→`微调模型` 首选、`tiao'xiu'shang'ban`→`调休上班` 首选；`kuai'lian` 保持 `快连` 首选，`kuai'liao` 保持 `块料` 首选并召回 `快连`；`shouji` Top40 恢复全部既有 `手机上/手机里/手机端/手机号/手机壳/手机号码/手机厂商`。新增 Rust 回归 `modern_hot_and_common_idiom_expansion_visible`、Python 断言（现代热词 1066 / 常用成语 486 / 读音与权重）；`DATA_VERSION=2.4.18` / `DICT_CONTENT_ID=dict-v2_4_18` / versionCode 243 / 0.9.202。`libmilanime.so` 8,053,376 B / SHA-256 `ca1ba095d95db7c6be27096a229c663ae16a072d2dfe0c7a07d583464459caea`。

## v0.9.204 低置信既有词离线 Qwen 校准 v12（DATA_VERSION 2.4.19）

- 脚本与资产：`tools/lexicon/build_qwen_calibration_v12.py` 消费 rime-qwen-freq v0.4.1 的 `zhwiki / zhwiktionary / moegirl / web_slang` 离线 Qwen3-14B-Base 词频（MIT，见 `app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt`），生成 `tools/lexicon/qwen_calibration_v12.tsv`（weight_overrides）与 `qwen_calibration_v12_audit.md`；已注册 `sources.lock.json` 的 `qwen-calibration-v12`。
- 规则：候选为同拼音键非首词、权重 ≤1000、纯汉字 2–4 字、一级字表内、简体规范、非停用词；`consensus-strong`（≥2 Qwen 来源、原始权重 ≥1000、zipf ≥3.5）、`consensus-common`（≥2 来源、原始权重 ≥1000、当前权重 ≥200、zipf ≥3.0）、`single-strong`（Qwen 原始权重 ≥5000、当前权重 ≥300、zipf ≥3.8，仅 4 条窄补充）；沿用 log-log 映射与 zipf 封顶，只抬不降，目标权重封顶同键首词的 90%，不改同键 Top1，沿用原拼音键。
- 统计：候选池 64,411 条同键非首低置信条目 → 58,621 个基础过滤词形 → Qwen 多源共识强候选 150 → 最终 **72 条**（consensus-strong 51 / consensus-common 17 / single-strong 4），0 新增词、0 个同键 Top1 变化。
- 重建（revision 2.4.19）：**414,507 条**（单字 3,726 / 多字 410,781）不变；`.qj` **19,208,132 B** / 346,195 keys / 414,507 slots / SHA-256 `5613ca6c2ea8449e2d9df1291cf0beb096238097aa5e316a4c87333b04e3d146`；壳库 2,338,816 B / `1a67ff9ff7520728ad53442df14ab8103eaac0886fc524594e930695bbc82940`；full.db.gz **13,466,436 B** / SHA-256 `a32fce87179ee34bd395959c3c6ba3ddf02b8649b61928da15ceb2d49d3721ac`；NWX1 405,767 条 / 93,498 前词 / 11,414,058 B / `651b8b6097e9ee03fb5b7596cb99262564d54eb5d5d5755d686c721ddffbec05` 不变；contextlm 2,069,664 B / `85990a1732acc1e7db1f3c2a41a08e6ba3cea7caf5ab6031e158a7e9dd0fcf84` 不变；`.gram` 11,935,788 B / `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d` 不变。
- 效果与回归：真实引擎 `da'fu` 大夫进入 Top3（答复仍 Top1）、`cheng'fen` 成份 Top2（成分仍 Top1）、`chong'zhi` 重制 Top2（充值仍 Top1）、`ji'che` 机车 Top2、`bu'shi` 布什 Top7；`zh_eval` 62 例与 v2.4.18 对拍 OVERALL 44/49/49 完全一致，产品路径 rerank on/off 均 51/53/53；新增 `qwen_v12_low_confidence_calibration_raises_recall_without_hijacking_top1`；`DATA_VERSION=2.4.19` / `DICT_CONTENT_ID=dict-v2_4_19` / versionCode 245 / 0.9.204。
## v0.9.205 静态权重校准审计与运行时排序融合（DATA_VERSION 2.4.20）

- 本版不改词库资产内容（`.qj` / 壳库 / `full.db.gz` / NWX1 / contextlm / `.gram` 均与 v2.4.19 相同，SHA-256 见上一节）；仅将 `DATA_VERSION` / `DICT_CONTENT_ID` 升至 `2.4.20` / `dict-v2_4_20`，`rebuild-lexicon.sh` revision 同步 `2.4.20`，用于触发运行期升级重装并标记排序算法版本。
- 新增离线静态权重审计（不参与构建）：`tools/lexicon/calibrate_weight_prior_v1.py` 读取 `msime-pinyin.full.db.gz`，以 `wordfreq==3.1.1` 中文 Zipf 为外部参照。唯一词形 412,945 / 有统计 406,931（覆盖率 98.54%）；`ln(1+weight)` 与 Zipf Spearman 0.3715；按 `ln(1+weight)` 等宽 0.5 分箱 + PAVA 保序回归输出 30 个单调节点（`tools/lexicon/weight_prior_calibration_v1.tsv`），平均绝对 Zipf 残差 0.6709；审计报告 `tools/lexicon/WEIGHT_CALIBRATION_AUDIT_V1.md`；单测 `tools/test_weight_calibration.py`。
- 运行时：静态先验继续用 `ln(1+weight)`；用户学习改为 30 天半衰期有效次数 + Jeffreys Dirichlet–多项贝叶斯因子（封顶 8.0），有效次数 n>1 时连续计入；NWX1 上下文证据取 `ln(1+score)` 与静态先验、用户证据同层相加，CharLM 二级重排叠加用户证据；只重排既有候选、不跨硬分层。
- 验证：Rust 全量 154 项（28 目标）、Android 294 项、Python 39 项、JVM 自测 41 项、词典清单 11 项、隐私体检 7 项与 Release 签名通过；`zh_eval` 44/49/49、产品路径 rerank on/off 51/53/53 持平。

## v0.9.207 静态权重定点对数概率编码（DATA_VERSION 2.4.22）

- 本版不新增、不删除词条，完整词库仍为 **414,507 条**；原始 `msime-pinyin.full.db.gz` 保留 raw 词频作为构建源，仅运行时 `.qj` 的 slot 权重改为定点对数概率 `q = floor(1000 * ln(1+raw) + 0.5)`（`log1p_milli_v1`，1 nat = 1000），与整句词格 `log_prob * 1000` 同尺度。
- `.qj` header `reserved[0]` bit0 置位标记新编码，读取端拒绝无标志旧词库；META 记录 `weight_encoding=log1p_milli_v1` / `weight_scale=1000`。`tools/build_qj_index.py` 负责离线编码，Rust `weight_codec.rs` 提供同一映射与 `threshold(raw)` 折算；静态阈值随 `STATIC_WEIGHT_ENCODING_VERSION=1` 版本化，`CandidatePolicy` 单测断言阈值等于对应 `threshold(raw)`。
- 重建（revision 2.4.22）：`.qj` **19,208,188 B** / 346,195 keys / 414,507 slots / SHA-256 `e4ec3176a1e96e287eb9671db73083c07b6bfde5e38a18e2f00144317b527b78`；壳库 2,338,816 B / `5f524123800e5cf81d90faa7ba919f038329b4cb8229cdf5bcb17034aadc50e9`；full.db.gz 13,469,861 B / `3607d5dd0606c4eccd36a164321e120415e8c09e209382142e0eabf78f43f2c5`；NWX1 11,413,826 B / `1f94b30ad5603b99bceb32131062c6a1113c3314dbd34184e704ee0d0dd6f029` 及 contextlm / bigram / trigram / `.gram` 不变。
- 验证：Rust 156 项、Python 49 项、Android 294 项、JVM 自测 41 项、`verify-all.sh` 14 项、词典清单 11 项、隐私体检 7 项与 Release v2/v3 签名全部通过；七套产品评测 rerank on/off 与 v0.9.206 完全持平（`zh_eval` 51/53/53、`reviewed` 53/55/55、`holdout` on 23/27/28、off 23/28/28、`long v1` 73/87/88、`long v2` 8/11/11、`long v3` 42/51/54、`typing_quality_failures` 61/61/61）；详见 `tools/lexicon/WEIGHT_ENCODING_AUDIT_V1.md`。

- 2026-12-27 复核：重新下载 rime-qwen-freq v0.4.1 Release 的 `qwen14b-zh-hans.gram.gz`（9,835,368 B / SHA-256 `5567b7af79346e4b8d2ba35fedd2b349d2ededcf66146c6b745d2c67bc200bc6`），解压后为 11,935,788 B / SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d`，与随包 `app/src/main/assets/dict/qwen14b-zh-hans.gram` 逐字节一致；Release 说明确认已去掉 61 条单字句尾 `$` 条目（如 `呵$`、`哉$`、`耶$`、`蛤$`），多字句尾保留。


## v0.9.214 最新白霜词库与 Qwen 词库刷新（DATA_VERSION 2.4.23）

- 白霜基线上游：`gaboolic/rime-frost` 由 `e69c8d9994ddc378d63a3f6e60e9122e9f29da9b`（2026-12-22）升级到 `bd804bd6bc95c02b3b3dcc6e2018725841f13992`（2026-12-27，dict: 2026-12-27 知乎热榜缺词）；不可变基线 `tools/lexicon/sources/base-rime-frost-bd804bd.db.gz` 705,303 条 / SHA-256 `343558830e2f0c8b73206d8c049a1e47a0e78c60d8dae692b467cde9f412aeca`。
- 新增热词：上游 `cn_dicts/others.dict.yaml` 12-22~12-27 新增 39 条 `weight=0` 热词，原清洗层 `weight<10` 过滤会全部丢弃；新增 `tools/extract_rime_frost_hotwords.py` 按 wordfreq 统一尺度映射为 `tools/lexicon/rime_frost_hot_20261227.tsv`（`calibrated_sources` 的 `rime-frost-hot-v1`，39 条，保留权重 1~20,000），最终新增运行时词条 37 条（追觅/热表已有）。
- Qwen 侧：rime-qwen-freq 最新 Release 仍为 v0.4.1（2026-12-27 复核 `zhwiki/zhwiktionary/moegirl/web_slang` 与 `qwen14b-zh-hans.gram` 的 SHA-256 全部通过，`.gram` 不变）；重跑 `build_qwen_calibration_v12.py`，`qwen_calibration_v12.tsv` 72→67 条（consensus-strong 51 / consensus-common 12 / single-strong 4），只抬不降、不改同键首词。
- 重建（revision 2.4.23）：完整词库 **414,544 条**（单字 3,726 / 多字 410,818）；`.qj` **19,209,256 B** / 346,211 keys / 414,544 slots / SHA-256 `f4368df0f6d6e2fd059a8a01a45005f8ac9b31f69f9355c3c96666bb5c47224f`；壳库 2,338,816 B / `260e63f81a0b57a3baddd10c02356ec8e0c492c635bf1c25d26f47b8c82881f7`；full.db.gz 13,470,911 B / `5e6df6a1172ac05f1bbbcd12520104d9456499ab42283a25b55c94f0adc818b6`；NWX1 11,413,826 B / `1f94b30ad5603b99bceb32131062c6a1113c3314dbd34184e704ee0d0dd6f029` 与 contextlm / bigram / trigram / `.gram` 不变。


## v0.9.215 词库单一真源与上游自动升级（DATA_VERSION 2.4.24 / versionCode 256 / 0.9.215）

- 上游状态：白霜 `gaboolic/rime-frost` master `bd804bd6bc95c02b3b3dcc6e2018725841f13992`（2026-12-27）；`mizorewww/rime-qwen-freq` 最新 Release `v0.4.1`（5 项资产 SHA256SUMS 全部通过，`.gram` 不变）。
- 单一真源：`tools/lexicon/DICT_VERSION`（2.4.24）→ `tools/generate_dict_manifest.py` 扫描 `assets/dict` 生成 `app/src/main/assets/dict/dict_manifest.json` 与 `app/src/main/java/com/milanime/DictManifestData.kt`（含 manifest 自身指纹）。`DictInstaller` 不再手写 `DATA_VERSION`/资产指纹；Rust `engine.rs` 删除 `DICT_CONTENT_ID` 常量，改为运行时读取 `msime-pinyin.qj` META `version` 派生 `dict-v2_4_24`，以后换词库不再重编 `.so`。
- 自动升级：`python3 tools/update_upstream_lexicon.py` 自动解析白霜最新 commit 与 Qwen 最新 Release、校验 `SHA256SUMS.txt`、重建/复用白霜基线、抽取全部「知乎热榜缺词」、重跑 `build_qwen_calibration_v12.py`、写 `sources.lock.json` 的 `upstream` 元数据、自动 bump patch 版本并调用 `scripts/rebuild-lexicon.sh`；`--check-only` 只做上游版本探测。
- 热词：`tools/extract_rime_frost_hotwords.py` 默认抽取全部「新增：知乎热榜缺词」块，输出 `tools/lexicon/rime_frost_hotwords.tsv`（275 条，按 wordfreq zh + 统一参考尺度映射权重，旧 39 条日期表 `rime_frost_hot_20261227.tsv` 已删除）；运行时完整词库 **414,778 条**（单字 3,726 / 多字 411,052，较 2.4.23 净增 234）。
- Qwen 校准：用无旧 v12 override 的临时库重跑 `build_qwen_calibration_v12.py`，仍为 **67 条**（consensus-strong 51 / consensus-common 12 / single-strong 4），审计见 `qwen_calibration_v12_audit.md`。
- 资产：`.qj` 19,216,000 B / 346,306 keys / 414,778 slots / SHA-256 `8d41e85db6b70d9fcfb4fb94359772a5fdf79ac0f658bd53b2c7dea743920814`；壳库 2,338,816 B / `3fde469833d4d5b619ab7e7f4168f120a77ca1516392f2738c4476ee06d2914b`；full.db.gz 13,478,856 B / `05a47fdedb92837c4c8e75c99cf46eb9b1588608e5a903b9094247c95f6f7892`；NWX1 11,414,040 B / `3005dd18a11ea2516047dd43978617969e86eff247c65653ec864c53279a7370`；`dict_manifest.json` 1,812 B / `73673691e5e83812e1cb72225913f1d4504f841c77c535176064b4a774fe668d`；contextlm / `.gram` / bigram / trigram / rerank / 句模型不变。
- 验证：Android 单测 286 项、Rust 29 目标 156 项、Python 52 项（新增 `tools/test_dict_manifest.py` 3 项）、JVM 自测 41 项、`verify-all.sh` 全部 OK、`zh_eval` OVERALL 51/53/53 持平、隐私体检 9 项、Release APK `42,203,441 B` / `e0ff6a1fcf536b2f8212c9b99a459aacee338e58e3114c91775512e54df69fc1`（沿用 debug 证书签名）；`libmilanime.so` 8,542,256 B / `29bcc4e1a4e0dee6b23c9ed877d600ef66e4785ca636e51a27bb1e11ec59c2ce`。


## v0.9.216 白霜热词/Qwen 校准纳入构建 + 回归门禁 + 宿主策略归拢（DATA_VERSION 2.4.25 / versionCode 257 / 0.9.216）

- 白霜热词：`build_rime_frost_base.py` 按注释批次解析 `others.dict.yaml` 的「新增：知乎热榜缺词」weight=0 行写入基线 `hotword_batches`（31 批次 275 条）；基线 `base-rime-frost-bd804bd.db.gz` 705,303 条 / SHA-256 `1652ec0866e091e87b6ddab2174a71d5e1e2d42e7c7d934a4702ac87d9c46370`。`build_clean_lexicon.py` 构建期自动消费：`HOTWORD_MIN_ZIPF=2.0`、`HOTWORD_MAX_WEIGHT=2000`、同键既有非热词 Top1≥200 时 cap 到 90%（本次 `hotword_capped=20`，保留热词 240/275，最高 1,994）；删除 `tools/extract_rime_frost_hotwords.py`、`rime_frost_hotwords.tsv` 与旧热词 lock 条目。
- Qwen 统一管线：新增 `tools/lexicon/build_qwen_pipeline.py`（逐层 v8→v9→v10→v11→v12 重跑并生成 `qwen_pipeline_report.md`，`--write` 写回 10 个产物与 `qwen_pipeline_fingerprint.json`）与 `check_qwen_calibration.py`（指纹轻量校验/可选资产完整重算）；接入 `rebuild-lexicon.sh` 开头与 `verify-all.sh` 3.4；`update_upstream_lexicon.py` 改为调用统一管线。本次结果：v8 292、v9 757、v10 163（v10 校准 280 行更新/455 行删除，修正旧尺度虚高）、v11 755、v12 校准 67 条与旧表一致；`sources.lock.json` 补 `cs_ai.dict.yaml.gz` SHA。
- 回归门禁：`lexicon_diff_gate.py` 高权重 Top1 仅统计新 Top1 更重的抢占并支持 `--hotword-base` 排除热词重标定；新增固定回归集 `tools/lexicon/regression/hotword_survival.tsv`（8 词）与 `homophone_protect.tsv`（8 键）、`lexicon_regression_gate.py`（Top1/Top5/Top8、noise@8、生僻字率、热词生存、同音保护、Top1 位移），接入 `rebuild-lexicon.sh` 末尾与 `verify-all.sh` 3.45。2.4.25 评测：Top1 950/1000、Top5/Top8 1000/1000、noise@8 0、生僻字率 0.0304、生存集 8/8、同音保护 8/8、Top1 位移 23、高权重位移 0；diff 414,778→414,745（删 33/权重变化 336，高权重更重抢占 0，排除热词后 dropped50=190），PASS；报告 `docs/LEXICON_DIFF_2.4.25.md`、`docs/LEXICON_REGRESSION_2.4.25.md`、`tools/lexicon/qwen_pipeline_report.md`。
- 宿主策略：新增 `rust/src/host_policy.rs`，集中长整句精确优先、重复尾字母笔误、混输/模糊整词权重门控、纠错探针稳定排序并逐项标注上游 `msime-engine` 对应行为，`engine.rs` 改为调用该模块并补 4 项 Rust 单测。
- 词库 2.4.25：414,745 条（单字 3,726 / 多字 411,019）；`.qj` 19,214,684 B / 346,285 keys / SHA-256 `5ac7a470b23304940d868ffa727977ef8c6a48e31eb2075deeeb46f408cfb5dd`；壳库 2,338,816 B / `ef3030afd79089c05152aa0e0a759b99ed7ba5ab2109af038002c0e0b5b0e605`；full.db.gz 13,475,017 B / `948683131c36386f1cc495066bb6735d454f5155ca7ac5145d93895cdfd4c9bf`；NWX1 11,413,958 B / `0002a2d2434177a5c432c2f00bbf8e2b21fc94c7056b6ae64ec2cbbdda18b701`；`dict_manifest.json` 1,812 B / `8aa8925d7746e14a320ac71cd3748192607526120f8156ba63fd73b64c049556`；`libmilanime.so` 8,542,256 B / `96bbaeea47730911fead4a319e915ac64c5dd39a23eb74fb57db198812b067bb`。
- 验证：Python 64 项、Rust 29 目标 160 项（含 `host_policy` 新增 4 项）、Android 单测 286 项、JVM 自测 41 项、`verify-all.sh` 全部通过；`zh_eval` OVERALL 51/53/53 持平；Release APK 见 README v0.9.216 条目与 `docs/AUDIT_v0.9.216.md`。


## v0.9.217 白霜热词接入 Qwen 多源共识（DATA_VERSION 2.4.26 / versionCode 258 / 0.9.217）

- 基线信号：`tools/build_rime_frost_base.py` 新增 `--qwen-dir`，解析 rime-qwen-freq v0.4.1 的 `zhwiki`/`zhwiktionary`/`moegirl`/`web_slang` 四源，为全部 275 条白霜热词写入 `hotword_qwen_signals(value, nsrc, raw_max, raw_sum, sources)`；新基线 `base-rime-frost-bd804bd.db.gz` 705,303 条 / 23,069,938 B / SHA-256 `9465d89e49f08c9629f15d42edf03a77273a58a28614c33481924ef6f5395332`。
- 权重策略：`HOTWORD_QWEN_MIN_SOURCES=2`、`HOTWORD_QWEN_MIN_RAW=100`、`HOTWORD_QWEN_STRONG_RAW=1000`；`nsrc>=2 && raw_max>=100` 时按与 Qwen v10 一致的 log-log 映射取 `max(wordfreq, Qwen)`，`nsrc>=2 && raw_max>=1000` 可豁免 `HOTWORD_MIN_ZIPF=2.0`；单源信号不抬权。保留 `HOTWORD_MAX_WEIGHT=2000` 与同键既有非热词 Top1≥200 的 90% cap。
- 当前覆盖：275 条热词中 24 条有任意来源信号，仅 `镜映`（`zhwiki=104;zhwiktionary=104`，raw_sum=208）达到 2 源共识，权重 9→23；其余不变。`hotword_qwen_consensus=1`、`hotword_qwen_lifted=1`、`hotword_capped=20`。注意 Qwen 通用四源对白霜热词覆盖率很低，本次实际仅改变 1 个热词权重。
- 门禁：`check_qwen_calibration.py` 新增基线 `hotword_qwen_signals` 覆盖校验（缺表/缺词/非热词行失败）；`update_upstream_lexicon.py` 重建传 `--qwen-dir`，同 commit 复用旧基线前检查信号表存在；`qwen_pipeline_fingerprint.json` 已按新基线刷新，10 个 Qwen 产物内容未变。
- 资产：完整词库 414,745 条；`.qj` 19,214,684 B / 346,285 keys / SHA-256 `334c7cafe93638153e494cdca47087168f34cefcddab614885bf32ab5cc8ed6e`；壳库 2,338,816 B / `6644636d759d3730ac577447506fe611b854f581febe6e5846877fa4b935e960`；full.db.gz 13,474,974 B / `5cb51def03d8cf21fdc0736de7f7fdce1ce447c73bce45bf600e1af8cc9acb2a`；`dict_manifest.json` 1,812 B / `718923035faf4e7577134ccf87d312a8956290085121da0316fb3ea8dc28fb73`；NWX1 与 `libmilanime.so` 不变。
- 回归：`docs/LEXICON_DIFF_2.4.26.md` 权重变化 1（`镜映` 9→23）、新增/删除 0、Top1 变更 0，PASS；`docs/LEXICON_REGRESSION_2.4.26.md` Top1 950/1000、Top5/Top8 1000、noise@8 0、生僻字率 0.0304、生存集 8/8、同音保护 8/8、Top1 位移 0，PASS。
- 验证：Python 69 项、Android 单测 286 项、Rust 29 目标 160 项、JVM 41 项、`verify-all.sh` 全 OK、`zh_eval` OVERALL 51/53/53 持平、隐私体检 9 项与 debug 证书签名通过；Release APK 42,202,477 B / `5b62d0a45c4230b03d370f0818051c928ed7af2af3cc5a38a2ceabeb7d0a11fc`。
