# 词库质量审计报告

- 审计库：`clean.db`
- 总词条：492,360
- 含繁体条目：0
- 繁简重复组：0
- 单字条目：3,726（不同汉字 3,500，一级表外 0）
- 单字音节键：401；top8 含繁体键 0；top8 含非一级字键 0
- 含非基本区/扩充区字符条目：0（含扩充区 0）
- 平坦权重簇：weight=9 0；weight=100 0；weight=0 0

## 前后对照

| 指标 | 重建前 | 重建后 |
| --- | ---: | ---: |
| total | 581,970 | 492,360 |
| contains_traditional | 5,427 | 0 |
| trad_simp_duplicate_groups | 3,283 | 0 |
| single_entries | 50,155 | 3,726 |
| single_unique_chars | 41,500 | 3,500 |
| single_outside_level1 | 38,000 | 0 |
| single_keys | 424 | 401 |
| single_keys_with_trad_top8 | 103 | 0 |
| single_keys_with_non_l1_top8 | 275 | 0 |
| non_basic_han_entries | 23,227 | 0 |
| ext_entries | 7,022 | 0 |
| weight_flat_9 | 28,348 | 0 |
| weight_flat_100 | 27,405 | 0 |
| weight_zero | 5,009 | 0 |

## 目标

- 运行时含繁体 0、繁简重复组 0、扩展区垃圾 0；单字严格收敛到一级 3500 字 + 审定多音字。
- 多字词按 wordfreq zipf 校准核心/扩展权重带，保留合法一级字表外专名与项目词。
- 评测门禁见 Task 5：Top1 ≥95%、Top8 ≥99.5%、noise@8 <2%。

## v0.9.139 重建评测结果

- 真实质量评测集 `eval/lexicon_quality_v1.tsv`（1,000 条，种子 76 条 + benchmark 924 条）：
  - 重建前：Top1 94.4%，Top5/Top8 99.3%，noise@8 0.2%。
  - 重建后：**Top1 96.0%，Top5 100.0%，Top8 100.0%，noise@8 0.0%，含繁体候选 0**。
- 单字：3,726 条 / 3,500 个一级汉字（3500 基础字 + 多音字附加读音），表外字 0。
- 多字：488,634 条，按 wordfreq zipf 校准核心（≥200,000）与扩展（1,000–50,000）权重带。
- 幂等：连续两次 `bash scripts/rebuild-lexicon.sh`，full.db.gz / idx / shell db / nextword 哈希一致。
- 说明：OpenCC t2s 会把一级规范字「乾」单字误转为「干」，审计中按 keep 例外处理；该字保留。
