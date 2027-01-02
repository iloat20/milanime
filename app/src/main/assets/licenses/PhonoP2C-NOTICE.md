# 来源与许可 / Provenance and licensing

## 模型 / Model

Phono P2C Beta01 RVQ96 r3 · Phono project · [CC BY-NC 4.0](https://creativecommons.org/licenses/by-nc/4.0/).
完整条款见模型包内的 `license.txt` 和发行仓库根目录的 `LICENSE`。转载时请保留署名、来源和许可链接，并标明修改。
The model license covers the rights Phono can grant in the inference weights, including the segmenter. Credit the Phono project, retain the source and license link, and indicate changes. The grant excludes third-party works, dataset rights, and separately licensed software. It does not authorize commercial use of the weights.

- [PhonoP2C](https://github.com/phono-project/PhonoP2C/tree/a608b1277ad4eebe5f60bd593ebb76ac2cff1fcf) and [Phono-PinyinSegment](https://github.com/phono-project/Phono-PinyinSegment/tree/c49f276178a918d11cf1861f09e5ef158a47f068) · Apache-2.0 source code. [phono-core](https://github.com/phono-project/phono-core/tree/4f7839395fd29aadc89e53f6363c2813a7a7e52c) is obtained separately.
- 主干训练配置 / Backbone sampling weights (v3): [LCCC Large](https://huggingface.co/datasets/silver/lccc) 20%, [MMChat raw dialogue text](https://huggingface.co/datasets/silver/mmchat#licensing-information) 20%, [Zhihu-KOL](https://huggingface.co/datasets/wangrui6/Zhihu-KOL) 25%, IC2 35% (local layout consistent with [BAAI IndustryCorpus2](https://huggingface.co/datasets/BAAI/IndustryCorpus2), exact snapshot unconfirmed).
- 分词模型 / Segmenter uses the earlier v2 corpus with LCCC, MMChat, Zhihu-KOL and [CLUECorpusSmall](https://huggingface.co/datasets/austenjs/ClueCorpusSmallDataset). See also [LCCC](https://arxiv.org/abs/2008.03946) and [MMChat](https://arxiv.org/abs/2108.07154).
- MMChat 请求仅作非商业使用。Zhihu-KOL 数据卡未列明确许可。此处列出来源不代表上游认可或已授予额外权利。包中不含训练语料。
  MMChat requests noncommercial use. The Zhihu-KOL card provides no explicit license. Attribution implies neither endorsement nor additional clearance. No training corpus is distributed.

## 词典 / Dictionary

Phono Base r3 · Phono project · GPL-3.0-only for Phono's contributions to the adapted lexicon. See `dictionaries/LICENSE` or the dictionary's `license.txt`. The corresponding code retains its own licenses. The independent encoder model is separately licensed. Original rights and notices remain with their authors.

词面取自以下版本，保留 2–8 个汉字，按词面合并，重新注音后按统计剪枝并编码。未沿用上游排序、词频或读音。
We extracted surfaces of 2–8 Han characters, deduplicated and sorted them, reassigned pronunciations, pruned by sampled retrieval statistics and encoded the result.

- [THUOCL](https://github.com/thunlp/THUOCL/tree/a30ce79d895d01ab5132a5c74c29703ff7efb4cc/data), 11 categories. 使用了清华大学开放中文词库。Copyright (c) 2018 THUNLP, MIT.
- [雾凇拼音 Rime Ice](https://github.com/iDvel/rime-ice/tree/31ab2d1b4d0b12e94ec7346d9994998c4b02ff25/cn_dicts), iDvel and contributors, base.dict.yaml and ext.dict.yaml, GPLv3 repository. Its [credits](https://github.com/iDvel/rime-ice/blob/31ab2d1b4d0b12e94ec7346d9994998c4b02ff25/others/docs/Credits.md) identify 华宇野风, 现代汉语常用词表, THUOCL, [Tencent AI Lab embeddings](https://ai.tencent.com/ailab/nlp/en/download.html) (CC BY 3.0, selection by Huandeep), and [简化字八股文](https://github.com/rime/rime-essay-simp) (Rime contributors, LGPLv3). These are upstream attributions, not a blanket relicensing of underlying materials.
- [fcitx5-pinyin-zhwiki 0.3.1](https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/tag/0.3.1), Felix Yan and contributors, zhwiki-20261018.dict.yaml. [Generator](https://github.com/felixonmars/fcitx5-pinyin-zhwiki/blob/0.3.1/README) under Unlicense. Generated data follows [Wikimedia dump terms](https://dumps.wikimedia.org/legal.html). Credit [Chinese Wikipedia contributors](https://zh.wikipedia.org/) for namespace-zero titles. Text under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/) where applicable. For applicable adaptations see [one-way compatibility with GPLv3](https://creativecommons.org/share-your-work/licensing-considerations/compatible-licenses/).
- [pypinyin](https://github.com/mozillazg/python-pinyin) 0.55.0, MIT, mozillazg and contributors. Pronunciation resources include [pinyin-data](https://github.com/mozillazg/pinyin-data) and [phrase-pinyin-data](https://github.com/mozillazg/phrase-pinyin-data). See their upstream credits.

词典包内附许可文本。模型权重的非商业限制不作为附加条件施加于 GPL 词表。
The dictionary package includes notices. No model noncommercial restriction is added to the GPL lexicon.
