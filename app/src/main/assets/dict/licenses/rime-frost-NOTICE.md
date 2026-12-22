# 白霜拼音（gaboolic/rime-frost）词库来源与许可说明

- 上游仓库：https://github.com/gaboolic/rime-frost
- 固定提交：`e69c8d9994ddc378d63a3f6e60e9122e9f29da9b`（2026-12-22，`master`，Merge PR #503 dict-2026-12-22）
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