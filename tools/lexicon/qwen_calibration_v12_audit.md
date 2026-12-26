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

- 当前词条总数：414507（按 (拼音键, 词) 计）
- 低置信同键非首词（权重 <= 1000）：64411（按 (拼音键, 词) 计）
- 去重后通过基础形状过滤的词形：58621
- Qwen 任一来源命中（raw >= 300）：1109
- 多源共识强候选（>= 2 源且 raw >= 1000）：150
- 最终抬权条目：**72**（consensus-common: 17, consensus-strong: 51, single-strong: 4）
- 新增词条：0（仅校准既有词权重）

## 抬权幅度前 40 条（旧权重 → 目标权重）

| 词 | 旧权重 | 目标权重 | Qwen 原始权重 | 来源数 | zipf | 同键首词权重 | 规则 |
|---|---:|---:|---:|---:|---:|---:|---|
| 大夫 | 380 | 25212 | 33121 | 2 | 4.18 | 80000 | consensus-strong |
| 伊斯 | 172 | 10090 | 15556 | 2 | 3.67 | 28910 | consensus-strong |
| 成份 | 961 | 5688 | 9693 | 1 | 3.82 | 14542 | single-strong |
| 全长 | 686 | 4464 | 17494 | 2 | 4.17 | 4961 | consensus-strong |
| 江户 | 274 | 3922 | 10135 | 3 | 3.38 | 4358 | consensus-common |
| 十进 | 16 | 2522 | 7238 | 2 | 3.67 | 2803 | consensus-strong |
| 重制 | 783 | 2380 | 4722 | 3 | 3.94 | 3438 | consensus-strong |
| 马里 | 233 | 2349 | 4672 | 3 | 3.86 | 2635 | consensus-strong |
| 郑和 | 498 | 2312 | 4611 | 2 | 3.18 | 7376 | consensus-common |
| 西西 | 209 | 2124 | 5067 | 3 | 3.90 | 2361 | consensus-strong |
| 献血 | 992 | 1843 | 15300 | 2 | 3.28 | 2048 | consensus-common |
| 伊甸 | 347 | 1711 | 3596 | 3 | 3.09 | 95605 | consensus-common |
| 永乐 | 364 | 1643 | 3479 | 3 | 3.84 | 25691 | consensus-strong |
| 维尔 | 520 | 1620 | 16505 | 1 | 3.92 | 1801 | single-strong |
| 布什 | 204 | 1603 | 3409 | 3 | 4.09 | 207954 | consensus-strong |
| 韩愈 | 715 | 1421 | 3086 | 2 | 3.27 | 6721 | consensus-common |
| 尤里 | 531 | 1364 | 2984 | 2 | 3.44 | 2743 | consensus-common |
| 张子 | 51 | 1253 | 2781 | 2 | 3.86 | 1590 | consensus-strong |
| 正一 | 52 | 1253 | 2782 | 2 | 4.47 | 7743 | consensus-strong |
| 江北 | 359 | 1232 | 15754 | 2 | 3.44 | 1369 | consensus-common |
| 爱尔 | 188 | 1225 | 14808 | 2 | 3.91 | 1362 | consensus-strong |
| 马可 | 357 | 1223 | 2727 | 3 | 4.33 | 2379 | consensus-strong |
| 列维 | 208 | 1208 | 2839 | 2 | 3.33 | 1343 | consensus-common |
| 弗兰 | 226 | 1205 | 3173 | 2 | 3.00 | 1339 | consensus-common |
| 杨梅 | 248 | 1205 | 2743 | 3 | 3.12 | 1339 | consensus-common |
| 长尾 | 602 | 1172 | 2632 | 2 | 3.19 | 1488 | consensus-common |
| 石化 | 524 | 1149 | 60206 | 1 | 3.92 | 1277 | single-strong |
| 里斯 | 423 | 1134 | 39835 | 2 | 3.80 | 1260 | consensus-strong |
| 霍尔 | 909 | 1057 | 2417 | 3 | 3.77 | 1894 | consensus-strong |
| 陆游 | 536 | 1045 | 5711 | 2 | 3.09 | 1162 | consensus-common |
| 世界时 | 163 | 1005 | 10943 | 2 | 4.76 | 1117 | consensus-strong |
| 记录片 | 300 | 950 | 2214 | 2 | 3.27 | 8504 | consensus-common |
| 有明 | 149 | 921 | 2158 | 3 | 3.97 | 1485 | consensus-strong |
| 希拉 | 83 | 904 | 2124 | 2 | 3.61 | 4511 | consensus-strong |
| 大城 | 205 | 860 | 2038 | 2 | 3.68 | 6656 | consensus-strong |
| 异质 | 207 | 842 | 2004 | 2 | 3.22 | 82404 | consensus-common |
| 金庸 | 315 | 790 | 3285 | 2 | 3.62 | 878 | consensus-strong |
| 米制 | 20 | 759 | 2326 | 2 | 4.06 | 844 | consensus-strong |
| 机车 | 502 | 733 | 6463 | 1 | 4.07 | 815 | single-strong |
| 安安 | 261 | 732 | 3039 | 3 | 3.62 | 814 | consensus-strong |

## 约束核验

- 所有条目均为既有词、仅抬权；同键首词未纳入候选，且目标权重 <= 首词 90%，首词排序不受影响。
- 所有条目沿用原词库拼音键；未新增词条，未触碰 `.gram` 或运行时推理路径。
