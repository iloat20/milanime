#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v0.9.222：从文章级 train 语料构建纯轻量字符 bigram 上下文模型（CLM1）。

用途：上下文重排器的二级回退特征。只在 NWX1 上下文表没有任何候选命中时，
用已上屏上下文尾部（最多 4 个汉字）对候选词逐字打分；相对当前首选有足够
置信优势才在硬分层内提升；不生成候选、不改拼音召回。
v0.9.222 起取消 WFQ1 维基词频先验：不再分词统计候选词频，也不再写入词频尾段。
格式（小端）：
  Header 48B: magic b"CLM1", version u32=1, ctx_count u32, entry_count u32,
    uni_count u32, ctx_off u32, ctx_size u32, entry_off u32, entry_size u32,
    uni_off u32, uni_size u32, unigram_total u32
  CtxRecord 16B: prev_cp u32, start u32, len u16, pad u16, total u32（按 prev_cp 升序）
  Entry 8B: next_cp u32, count u32（每个前字的 top-K 续字，按计数降序）
  Uni 8B: cp u32, count u32（按 cp 升序）
"""
from __future__ import annotations
import argparse, collections, json, re, struct
from pathlib import Path

SPLIT_RE = re.compile(r"[。！？；\n]+")
BLOCKED = ("政治","政府","军事","战争","历史","王朝","皇帝","宗教","民族","独立","主义","极权","宪兵","战役","殖民","侵略")
MAGIC = b"CLM1"; VERSION = 1
HEADER = struct.Struct("<4sIIIIIIIIIII")
CTX = struct.Struct("<IIHHI"); ENTRY = struct.Struct("<II"); UNI = struct.Struct("<II")
HEADER_SIZE = HEADER.size
assert HEADER_SIZE == 48


def blocked(t: str) -> bool: return any(w in t for w in BLOCKED)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus-jsonl", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--audit", required=True)
    ap.add_argument("--top-k", type=int, default=32)
    ap.add_argument("--min-context-total", type=int, default=50)
    args = ap.parse_args()
    uni = collections.Counter()
    bi = collections.defaultdict(collections.Counter)
    articles = chars = 0
    for line in open(args.corpus_jsonl, encoding="utf-8"):
        if not line.strip(): continue
        a = json.loads(line)
        if blocked(a.get("title", "")) or blocked(a.get("text", "")[:500]): continue
        articles += 1
        for sent in SPLIT_RE.split(a.get("text", "")):
            if blocked(sent): continue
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
    # 布局：header + ctx + entries + uni（CLM1 恰好在 unigram 段结束，无 WFQ1 尾段）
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
    Path(args.out).write_bytes(bytes(out))
    # 审计
    with open(args.audit, "w", encoding="utf-8") as fh:
        fh.write("# v0.9.222 纯字符 bigram 上下文语言模型审计（CLM1，已取消 WFQ1 维基词频）\n\n")
        fh.write("- 语料：`corpus/train_articles.jsonl`（文章级 85% train 划分，中文维基百科片段，CC BY-SA 4.0）；"
                 f"有效文章 {articles} 篇、纳入统计汉字约 {chars/1e6:.1f}M。\n")
        fh.write(f"- 字符 unigram {len(uni_items)} 个；保留前字上下文 {len(pruned)} 个（总频 ≥{args.min_context_total}），"
                 f"每前字保留 top-{args.top_k} 续字，共 {entries} 条。\n")
        fh.write("- 已取消 WFQ1 维基词频先验：不统计词元/词库候选词频，资产不携带任何词频尾段。\n")
        fh.write(f"- 文件 {len(out):,} 字节；运行时只读加载，不引入神经网络大模型或在线推理。\n")
        fh.write("- 评分：`P(c|prev)` 用 bigram 计数加 0.2 平滑；命中 top-K 按真实计数，未命中按 0.35 折扣后再与 unigram 0.1 插值；"
                 "二级模型只在硬分层内提升含已观察字符 bigram 的候选，默认 margin=0.4。\n")
    print(f"articles={articles} chars={chars} ctx={len(pruned)} entries={entries} uni={len(uni_items)} bytes={len(out)}")


if __name__ == "__main__":
    main()
