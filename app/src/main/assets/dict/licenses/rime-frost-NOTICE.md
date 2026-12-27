# 白霜拼音（gaboolic/rime-frost）词库来源与许可说明

- 上游仓库：https://github.com/gaboolic/rime-frost
- 固定提交：`bd804bd6bc95c02b3b3dcc6e2018725841f13992`（2026-12-27，`master`，dict: 2026-12-27 知乎热榜缺词）
- 上游许可：GNU General Public License v3.0（全文见同目录 `GPL-3.0.txt`；米兰键盘仓库本身亦为 GPL-3.0）
- 上游 README 说明：白霜拼音基于雾凇拼音（iDvel/rime-ice，提交 `af2480b`）配置与词库改写，并使用约 7.45 亿字高质量语料重新统计字频/词频；`cn_dicts/base.dict.yaml` 文件头还列有华宇野风系统词库、清华大学开源词库（THUOCL）、现代汉语常用词表、腾讯词向量等来源及《现代汉语词典》《同义词词林》《新华成语大词典》参考。

## 米兰键盘使用的文件与转换

`tools/build_rime_frost_base.py` 按上游 `rime_frost.dict.yaml` 的 `import_tables` 顺序读取：

- 核心表：`cn_dicts/8105.dict.yaml`、`cn_dicts/base.dict.yaml`、`cn_dicts/ext.dict.yaml`、`cn_dicts/others.dict.yaml`
- 领域细胞词库（仅保留 `weight > 0`）：`medication`、`industry_product`、`exthot`、`chess`、`chess2`、`animal`、`game`、`idiom`、`sport`、`media`、`shulihua`、`food`、`inputmethod`、`history`、`place`、`geography`、`name2`、`literature`、`music`、`computer`、`name`

未并入的文件及原因：

- `cn_dicts/corrections.dict.yaml`：错音/错字提示表（`weight=0`），不是正常候选词
- `cn_dicts_cell/composite.dict.yaml`：约 62 万条低权网络组合短语，体积会超过 APK 门禁
- `cn_dicts_cell/luna.dict.yaml`：约 9.7 万行全部 `weight=0`
- `cn_dicts/41448.dict.yaml`、`cn_dicts/GB18030-2022.dict.yaml`、`cn_dicts/tencent.dict.yaml`：上游默认按需启用或注释未启用

转换仅做格式适配：跳过表头直到 `...`；带调拼音去声调、空格分隔改为单引号、`ü` 转 `v`；仅保留基本区汉字词条；同一 `(拼音编码, 词语)` 按 import 顺序先出现者生效；写入与既有基线一致的 SQLite `tbl_*` 表，并附带项目 `quick_parases.tsv` 快捷短语。随后 `tools/build_clean_lexicon.py` 再用 OpenCC 过滤繁体、用一级字表过滤单字、裁剪多字 `weight<10` 低频长尾、按 rime-frost 权重尺度校准并并入项目 TSV 词表（`common_lexicon.tsv`、`finance_stock_lexicon.tsv`、`supplement_common_v2.tsv`）。

上述相对路径均指上游仓库；数据内容未修改词条文本，仅做格式转换、筛选与权重尺度校准。再分发时请保留本说明及 `GPL-3.0.txt`。
## v0.9.216 热词构建流程

上游 `cn_dicts/others.dict.yaml` 中全部「新增：知乎热榜缺词」块（当前 275 条 `weight=0` 热词）会被项目清洗层 `weight<10` 过滤，因此由 `tools/build_rime_frost_base.py` 按注释批次解析并写入不可变基线库 `hotword_batches` 表（`key`/`jp`/`value`/`pinyin`/`batch_date`/`weight`），再由 `tools/build_clean_lexicon.py` 在构建期自动消费：wordfreq 中文 zipf <2.0 丢弃、单条上限 2000、同键既有非热词 Top1 权重 ≥200 时 cap 到其 90%。不再维护按日期命名的热词 TSV；v0.9.217 起基线额外内嵌 `hotword_qwen_signals`（来源为 rime-qwen-freq v0.4.1 的 zhwiki/zhwiktionary/moegirl/web_slang 四源对热词的命中计数，仅作权重共识信号，不引入新词条），至少 2 源共现才抬权、至少 2 源强共识（raw_max≥1000）才豁免 zipf 噪声阈值；词条文本与拼音均来自上游，未改动上游源文件。
