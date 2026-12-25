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
| `msime-pinyin.full.db.gz` | 完整 SQLite 词库构建源（不进 APK；运行时由 `msime-pinyin.qj` + 最小 schema 壳承载） | 13,258,935 B（解压 30,801,920 B，407,858 条，v0.9.147 由白霜拼音 `base-rime-frost-e69c8d9.db.gz` 基线 + 3 个项目 TSV 经 `build_clean_lexicon.py` 清洗重建） | 基线来自 `gaboolic/rime-frost`（GPL-3.0，提交 `e69c8d9`），项目 TSV 为原创；见 `app/src/main/assets/dict/licenses/rime-frost-NOTICE.md` 与 `GPL-3.0.txt`；用 `gunzip -c tools/lexicon/msime-pinyin.full.db.gz > /tmp/msime-pinyin.full.db` 解出后可运行 `scripts/rebuild-lexicon.sh` 重建 `.qj` 与壳库，或运行 `tools/build_qj_index.py` 将 IDXM 中间产物转成 `.qj` |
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
