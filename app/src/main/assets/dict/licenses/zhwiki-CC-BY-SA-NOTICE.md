# 中文维基语料派生上下文表许可说明

`tools/lexicon/context_homophones_v11.tsv`（并合入 `msime-nextword.bin` 的上下文搭配段）中的
前词→同音词关系统计自中文维基百科 dump 的前 200 MB 文本（`zhwiki`，中文维基百科项目）。
`tools/lexicon/context_homophones_long_v12.tsv`、`tools/lexicon/context_bigram_v12.tsv` 与
`app/src/main/assets/dict/msime-contextlm.bin`（纯 CLM1 字符 bigram 计数；v0.9.222 起已移除 WFQ1 词库候选词频先验）统计自同一中文维基 dump
按文章级 train 划分（11,985 篇）的清洗文本；均只保留离散统计计数，不含正文。
维基百科文本采用 **Creative Commons Attribution-ShareAlike 4.0 International（CC BY-SA 4.0）**
许可：<https://creativecommons.org/licenses/by-sa/4.0/>。

本项目仅保留经过阈值筛选（计数≥3、≥桶内其他词最大计数 2×、每桶最多 3 条）与中性关键词过滤的
离散「前文后缀→词条」统计结果，不包含维基百科正文、图片或原始页面；该派生表同样按 CC BY-SA 4.0
提供。修改、再分发或用于其他项目时请保留本说明与许可链接，并注明来源为中文维基百科。
