#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v0.9.193：从文章级 train 语料构建轻量字符 bigram + 词频先验上下文模型（CLM1+WFQ1）。

用途：上下文重排器的二级回退特征。只在 NWX1 上下文表没有任何候选命中时，
用已上屏上下文尾部（最多 4 个汉字）对候选词逐字打分，并叠加语料词频先验；
若相对当前首选有足够置信优势才在硬分层内提升；不生成候选、不改拼音召回。
格式（小端）：
  Header 48B: magic b"CLM1", version u32=1, ctx_count u32, entry_count u32,
    uni_count u32, ctx_off u32, ctx_size u32, entry_off u32, entry_size u32,
    uni_off u32, uni_size u32, unigram_total u32
  CtxRecord 16B: prev_cp u32, start u32, len u16, pad u16, total u32（按 prev_cp 升序）
  Entry 8B: next_cp u32, count u32（每个前字的 top-K 续字，按计数降序）
  Uni 8B: cp u32, count u32（按 cp 升序）
  WordFreq 尾段（可选，v0.9.193 起）:
    Header 16B: magic b"WFQ1", version u32=1, word_count u32, word_total u32
    WordRecord 12B: fnv1a64 u64, count u32（按 hash 升序）
"""
from __future__ import annotations
import argparse, collections, json, math, re, sqlite3, struct
from pathlib import Path
import jieba

HAN = re.compile(r"^[\u4e00-\u9fff]+$")
SPLIT_RE = re.compile(r"[。！？；\n]+")
BLOCKED = ("政治","政府","军事","战争","历史","王朝","皇帝","宗教","民族","独立","主义","极权","宪兵","战役","殖民","侵略")
MAGIC = b"CLM1"; VERSION = 1
WFQ_MAGIC = b"WFQ1"; WFQ_VERSION = 1
HEADER = struct.Struct("<4sIIIIIIIIIII")
CTX = struct.Struct("<IIHHI"); ENTRY = struct.Struct("<II"); UNI = struct.Struct("<II")
WFQ_HEADER = struct.Struct("<4sIII"); WFQ_REC = struct.Struct("<QI")
HEADER_SIZE = HEADER.size
assert HEADER_SIZE == 48


def blocked(t: str) -> bool: return any(w in t for w in BLOCKED)


def fnv1a64(s: str) -> int:
    h = 0xcbf29ce484222325
    for b in s.encode("utf-8"):
        h ^= b
        h = (h * 0x100000001b3) & 0xFFFFFFFFFFFFFFFF
    return h


def load_lexicon_words(db_path: str) -> set[str]:
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    words: set[str] = set()
    for (t,) in con.execute("select name from sqlite_master where type='table' and name like 'tbl_%'"):
        for (v,) in con.execute(f'select distinct value from "{t}"'):
            if v:
                words.add(str(v))
    con.close()
    return words


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus-jsonl", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--audit", required=True)
    ap.add_argument("--lexicon-db", help="仅保留词库中出现的候选词词频；不传则保存全部词")
    ap.add_argument("--top-k", type=int, default=32)
    ap.add_argument("--min-context-total", type=int, default=50)
    args = ap.parse_args()
    jieba.setLogLevel(20)
    lexicon_words = load_lexicon_words(args.lexicon_db) if args.lexicon_db else None
    uni = collections.Counter()
    bi = collections.defaultdict(collections.Counter)
    word_counts = collections.Counter()
    articles = chars = word_tokens = 0
    for line in open(args.corpus_jsonl, encoding="utf-8"):
        if not line.strip(): continue
        a = json.loads(line)
        if blocked(a.get("title", "")) or blocked(a.get("text", "")[:500]): continue
        articles += 1
        for sent in SPLIT_RE.split(a.get("text", "")):
            if blocked(sent): continue
            # 词频先验使用与评测相同的 jieba 精确分词，只统计纯汉字词。
            for tok in jieba.cut(sent, cut_all=False, HMM=False):
                if not tok or not HAN.match(tok):
                    continue
                word_tokens += 1
                if lexicon_words is None or tok in lexicon_words:
                    word_counts[tok] += 1
            h = "".join(ch for ch in sent if "\u4e00" <= ch <= "\u9fff")
            if len(h) < 2: continue
            chars += len(h)
            for c in h: uni[c] += 1
            for i in range(1, len(h)):
                bi[h[i - 1]][h[i]] += 1
    pruned = []
    entries = 0
    for prev, counter in bi.items():
        total = sum(counter.values())
        if total < args.min_context_total: continue
        items = counter.most_common(args.top_k)
        pruned.append((ord(prev), sorted(items, key=lambda kv: (-kv[1], kv[0])), total))
        entries += len(items)
    pruned.sort(key=lambda x: x[0])
    uni_items = sorted(((ord(ch), cnt) for ch, cnt in uni.items()), key=lambda x: x[0])
    # 词频 hash 表：相同 hash 合并计数，按 hash 升序。
    wf_map: dict[int, int] = {}
    for w, c in word_counts.items():
        if c <= 0:
            continue
        h = fnv1a64(w)
        wf_map[h] = wf_map.get(h, 0) + int(c)
    wf_items = sorted(wf_map.items())
    # 布局：header + ctx + entries + uni + [WFQ1 header + word freq records]
    ctx_off = HEADER_SIZE
    ctx_size = len(pruned) * CTX.size
    entry_off = ctx_off + ctx_size
    entry_size = entries * ENTRY.size
    uni_off = entry_off + entry_size
    uni_size = len(uni_items) * UNI.size
    out = bytearray()
    out += HEADER.pack(MAGIC, VERSION, len(pruned), entries, len(uni_items),
                       ctx_off, ctx_size, entry_off, entry_size, uni_off, uni_size, sum(uni.values()))
    start = 0
    for cp, items, total in pruned:
        out += CTX.pack(cp, start, len(items), 0, total)
        start += len(items)
    for cp, items, total in pruned:
        for ch, cnt in items:
            out += ENTRY.pack(ord(ch), int(cnt))
    for cp, cnt in uni_items:
        out += UNI.pack(cp, int(cnt))
    if wf_items:
        out += WFQ_HEADER.pack(WFQ_MAGIC, WFQ_VERSION, len(wf_items), word_tokens)
        for h, c in wf_items:
            out += WFQ_REC.pack(h, c)
    Path(args.out).write_bytes(bytes(out))
    # 审计
    with open(args.audit, "w", encoding="utf-8") as fh:
        fh.write("# v0.9.193 轻量字符 bigram + 词频先验上下文语言模型审计（CLM1+WFQ1）\n\n")
        fh.write(f"- 语料：`corpus/train_articles.jsonl`（文章级 85% train 划分，中文维基百科片段，CC BY-SA 4.0）；"
                 f"有效文章 {articles} 篇、汉字约 {chars/1e6:.1f}M、词元约 {word_tokens/1e6:.1f}M。\n")
        fh.write(f"- 字符 unigram {len(uni_items)} 个；保留前字上下文 {len(pruned)} 个（总频 ≥{args.min_context_total}），"
                 f"每前字保留 top-{args.top_k} 续字，共 {entries} 条。\n")
        fh.write(f"- 词频先验：保留词库内候选词 {len(wf_items):,} 个（按 FNV-1a 64 位 hash 升序存储），"
                 f"词元总数 {word_tokens:,}；未知词使用 0.5 平滑。\n")
        fh.write(f"- 文件 {len(out):,} 字节；运行时只读加载，不引入神经网络大模型或在线推理。\n")
        fh.write("- 评分：`P(c|prev)` 用 bigram 计数加 0.2 平滑；命中 top-K 按真实计数，未命中按 0.35 折扣后再与 unigram 0.1 插值；"
                 "词频作为独立特征 `alpha * ln P_word(candidate)` 与字符分相加，alpha 默认 2.0；默认 margin=0.5。\n")
    print(f"articles={articles} chars={chars} ctx={len(pruned)} entries={entries} uni={len(uni_items)} "
          f"words={len(wf_items)} tokens={word_tokens} bytes={len(out)}")


if __name__ == "__main__":
    main()