# Qwen v12 低置信既有词校准审计

本文件由 `tools/lexicon/build_qwen_calibration_v12.py` 生成；不运行 14B 模型，直接消费 rime-qwen-freq v0.4.1 已离线蒸馏的 Qwen3-14B-Base 权重资产（zhwiki / zhwiktionary / moegirl / web_slang）。

## 规则

- 候选池：既有词、同拼音键非首词、当前权重 <= 1000、纯汉字 2-4 字、一级字表内、简体规范、非停用词。
- `consensus-strong`：至少 2 个 Qwen 通用来源共现、原始权重 >= 1000、wordfreq zipf >= 3.5。
- `consensus-common`：至少 2 个来源共现、原始权重 >= 1000、当前权重 >= 200、zipf >= 3.0。
- `single-strong`：窄补充，Qwen 原始权重 >= 5000、当前权重 >= 300、zipf >= 3.8。
- 映射：沿用 `build_clean_lexicon.py` 的 log-log 映射与 zipf 封顶；目标权重封顶到同键首词的 90%，只抬不降，不改同键 Top1；抬权落回词库原有拼音键。
- 最小抬幅：目标 >= 当前 * 1.15 且 >= 当前 + 10。

## 统计

- 当前词条总数：414778（按 (拼音键, 词) 计）
- 低置信同键非首词（权重 <= 1000）：64584（按 (拼音键, 词) 计）
- 去重后通过基础形状过滤的词形：58761
- Qwen 任一来源命中（raw >= 300）：1057
- 多源共识强候选（>= 2 源且 raw >= 1000）：139
- 最终抬权条目：**67**（consensus-common: 12, consensus-strong: 51, single-strong: 4）
- 新增词条：0（仅校准既有词权重）

## 抬权幅度前 40 条（旧权重 → 目标权重）

| 词 | 旧权重 | 目标权重 | Qwen 原始权重 | 来源数 | zipf | 同键首词权重 | 规则 |
|---|---:|---:|---:|---:|---:|---:|---|
| 大夫 | 380 | 25212 | 33121 | 2 | 4.18 | 80000 | consensus-strong |
| 成份 | 959 | 5688 | 9693 | 1 | 3.82 | 14525 | single-strong |
| 全长 | 685 | 4453 | 17494 | 2 | 4.17 | 4948 | consensus-strong |
| 伊斯 | 172 | 2492 | 15556 | 2 | 3.67 | 28909 | consensus-strong |
| 十进 | 18 | 2492 | 7238 | 2 | 3.67 | 2790 | consensus-strong |
| 重制 | 782 | 2380 | 4722 | 3 | 3.94 | 3424 | consensus-strong |
| 马里 | 233 | 2349 | 4672 | 3 | 3.86 | 2622 | consensus-strong |
| 西西 | 209 | 2111 | 5067 | 3 | 3.90 | 2346 | consensus-strong |
| 永乐 | 363 | 1643 | 3479 | 3 | 3.84 | 25689 | consensus-strong |
| 维尔 | 519 | 1608 | 16505 | 1 | 3.92 | 1787 | single-strong |
| 布什 | 204 | 1603 | 3409 | 3 | 4.09 | 207946 | consensus-strong |
| 尤里 | 530 | 1322 | 2984 | 2 | 3.44 | 2734 | consensus-common |
| 张子 | 52 | 1253 | 2781 | 2 | 3.86 | 1578 | consensus-strong |
| 正一 | 55 | 1253 | 2782 | 2 | 4.47 | 7740 | consensus-strong |
| 江北 | 358 | 1230 | 15754 | 2 | 3.44 | 1367 | consensus-common |
| 爱尔 | 188 | 1224 | 14808 | 2 | 3.91 | 1360 | consensus-strong |
| 马可 | 357 | 1223 | 2727 | 3 | 4.33 | 2371 | consensus-strong |
| 石化 | 523 | 1147 | 60206 | 1 | 3.92 | 1275 | single-strong |
| 里斯 | 422 | 1132 | 39835 | 2 | 3.80 | 1258 | consensus-strong |
| 江户 | 273 | 1126 | 10135 | 3 | 3.38 | 4346 | consensus-common |
| 霍尔 | 907 | 1057 | 2417 | 3 | 3.77 | 1881 | consensus-strong |
| 世界时 | 165 | 1005 | 10943 | 2 | 4.76 | 1117 | consensus-strong |
| 列维 | 207 | 974 | 2839 | 2 | 3.33 | 1342 | consensus-common |
| 有明 | 149 | 921 | 2158 | 3 | 3.97 | 1475 | consensus-strong |
| 希拉 | 83 | 904 | 2124 | 2 | 3.61 | 4506 | consensus-strong |
| 大城 | 205 | 860 | 2038 | 2 | 3.68 | 6651 | consensus-strong |
| 金庸 | 314 | 788 | 3285 | 2 | 3.62 | 876 | consensus-strong |
| 记录片 | 300 | 782 | 2214 | 2 | 3.27 | 8492 | consensus-common |
| 米制 | 22 | 757 | 2326 | 2 | 4.06 | 842 | consensus-strong |
| 机车 | 501 | 732 | 6463 | 1 | 4.07 | 814 | single-strong |
| 安安 | 260 | 730 | 3039 | 3 | 3.62 | 812 | consensus-strong |
| 魔人 | 377 | 692 | 1703 | 2 | 3.55 | 6780 | consensus-strong |
| 成公 | 36 | 662 | 1642 | 2 | 3.67 | 47382 | consensus-strong |
| 异质 | 206 | 650 | 2004 | 2 | 3.22 | 82399 | consensus-common |
| 商都 | 71 | 611 | 1538 | 2 | 3.57 | 2541 | consensus-strong |
| 道县 | 17 | 597 | 1509 | 2 | 4.22 | 1160 | consensus-strong |
| 张本 | 107 | 594 | 1502 | 2 | 4.02 | 1411 | consensus-strong |
| 边长 | 333 | 586 | 1532 | 2 | 3.74 | 652 | consensus-strong |
| 巴拉 | 424 | 579 | 12230 | 2 | 3.61 | 644 | consensus-strong |
| 长毛 | 420 | 577 | 3161 | 3 | 3.20 | 642 | consensus-common |

## 约束核验

- 所有条目均为既有词、仅抬权；同键首词未纳入候选，且目标权重 <= 首词 90%，首词排序不受影响。
- 所有条目沿用原词库拼音键；未新增词条，未触碰 `.gram` 或运行时推理路径。
