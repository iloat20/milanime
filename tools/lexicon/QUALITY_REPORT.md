# 词库质量审计报告

- 审计库：`tools/lexicon/msime-pinyin.full.db.gz`（解压后审计）
- 总词条：407,858（v0.9.147 切换白霜拼音 rime-frost e69c8d9 基线，并裁剪多字 weight<10 低频长尾；较 v0.9.146 的 533,377 减少 125,519 条，质量门禁 Top1≥95% / Top8≥99.5% / noise<2% 保持通过）
- 含繁体条目：0
- 繁简重复组：0
- 单字条目：3,726（不同汉字 3,500，一级表外 0）
- 单字音节键：401；top8 含繁体键 0；top8 含非一级字键 0
- 含非基本区/扩充区字符条目：0（含扩充区 0）
- 平坦权重簇：weight=9 12；weight=100 758；weight=0 0（多字 weight<10 长尾已裁剪，评测 noise@8 仍为 0）

## v0.9.139 重建前后对照（历史）

| 指标 | 重建前 | 重建后 |
| --- | ---: | ---: |
| total | 581,970 | 532,446 |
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
| weight_flat_9 | 28,348 | 287 |
| weight_flat_100 | 27,405 | 25,502 |
| weight_zero | 5,009 | 0 |

## v0.9.147 基线切换复核（白霜拼音 rime-frost e69c8d9）

| 指标 | v2.1.22（v0.9.146） | v2.2.0（当前，v0.9.147） |
| --- | ---: | ---: |
| total | 533,377 | 407,858 |
| single_entries | 3,726 | 3,726 |
| contains_traditional | 0 | 0 |
| trad_simp_duplicate_groups | 0 | 0 |
| non_basic_han_entries / ext_entries | 0 / 0 | 0 / 0 |
| single_outside_level1 | 0 | 0 |
| weight_flat_9 / weight_flat_100 | 287 / 25,502 | 12 / 758 |
| weight_zero | 0 | 0 |
| 质量评测 Top1 / Top5 / Top8 / noise@8 | 95% / 100% / 100% / 0% | 95.6% / 100% / 100% / 0% |
| 一级字覆盖 | 3500 / 3500 | 3500 / 3500 |
| NWX1 条目 | 84,823 | 42,993 |

## v0.9.146 基线升级复核（msime-dictionary dict-v2.1.21，历史）

## 目标

- 运行时含繁体 0、繁简重复组 0、扩展区垃圾 0；单字严格收敛到一级 3500 字 + 审定多音字。
- 多字词按 wordfreq zipf 校准核心/扩展权重带，保留合法一级字表外专名与项目词。
- 评测门禁见 Task 5：Top1 ≥95%、Top8 ≥99.5%、noise@8 <2%。
