# v0.9.116 简拼词典整词优先

日期：2026-12-20。修复用户反馈 `g'l'd'q` 首选为“过来的去”而非“格力电器”。

## 改动
- `is_full_dictionary_hit()` 扩展支持简拼整词：候选读音与输入逐段缩写一致（`item.pinyin` 字母序列等于输入、且 `is_segment_abbreviation(item.pinyin, canonical_pinyin)`）时视作词典整词命中，与全拼词典整词一样稳定前置并受 `exact_dict_leader` 保护，不被句模型覆盖。
- 以 `g'l'd'q` 为例，候选由 `["过来的去","格力电器","公路大桥",...]` 修正为 `["格力电器","公路大桥",...]`。

## 回归
- 四字词集：Top1 48/48（100%），保持。
- 复核集 62 条：Top1 44/62（71.0%）、Top5 50/62（80.6%），保持。
- 留出集 40 条：Top1 20/40 → 21/40（52.5%），无回退。
- 新增 Rust 回归测试 `jianpin_dictionary_word_beats_character_by_character_sentence`。
