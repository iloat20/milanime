#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从中文维基语料离线统计「前文后缀 → 同音候选词」上下文表（v11）。

用途：为同音词消歧提供上下文条件概率信号。只统计当前词库里的多词同音桶，
最终将高置信度的 3~4 字前文后缀写入下一词索引 NWX1，由现有
`promote_context_next_word` 在候选池内重排；不生成新词，不改拼音匹配。

方法：
1. 从词库加载同音桶（2~4 字词，桶内 2~8 个词，首词权重 >= 200）。
2. 流式解压 zhwiki XML，提取 <text> 正文，剥离维基/HTML 标记。
3. jieba 分词；遇到目标词时，取其前 2~4 个连续汉字作为上下文后缀，计数。
4. 对同一同音桶，保留「目标词计数 >= 3 且至少为桶内其他词最大计数 2 倍」的上下文；
   每个桶最多保留 3 条，按（后缀长度、计数）优先。

用法：
  python3 tools/lexicon/build_context_homophones.py \
      --corpus /tmp/v191/corpus/zhwiki_200m.bz2 --db /tmp/v190/fix/full.db \
      --out tools/lexicon/context_homophones_v11.tsv \
      --audit tools/lexicon/CONTEXT_HOMOPHONES_V11.md
"""
from __future__ import annotations

import argparse
import bz2
import collections
import gzip
import html
import pickle
import re
import sqlite3
import sys
from pathlib import Path

import jieba
from opencc import OpenCC


HAN = re.compile(r"^[\u4e00-\u9fff]+$")
TEXT_OPEN = re.compile(r"<text[^>]*>")
TEXT_CLOSE = "</text>"
COMMENT_RE = re.compile(r"<!--.*?-->", re.S)
REF_RE = re.compile(r"<ref[^>]*/>|<ref[^>]*>.*?</ref>", re.S)
TAG_RE = re.compile(r"<[^>]+>")
TEMPLATE_RE = re.compile(r"\{\{[^{}]*\}\}", re.S)
LINK_RE = re.compile(r"\[\[(?:[^\]|]*\|)?([^\]|]+)\]\]")
EXTLINK_RE = re.compile(r"\[https?://[^\s\]]+\s*([^\]]*)\]")
URL_RE = re.compile(r"https?://\S+")
MULTI_SPACE = re.compile(r"\s+")

MIN_BUCKET_TOP_WEIGHT = 200
MAX_BUCKET_WORDS = 8
MIN_CTX_COUNT = 3
MAX_CTX_PER_BUCKET = 3
CTX_LENS = (4, 3)
# 中性内容过滤：不收录政治、历史、宗教、暴力等专名上下文，保持输入法词表干净。
BLOCKED = (
    "党", "政府", "人大", "政协", "主席", "总理", "书记", "革命", "政治", "共和国", "民国",
    "中央", "委员", "解放", "帝国", "皇帝", "战争", "军事", "军队", "民族", "独立", "宗教",
    "基督", "天主", "佛", "神", "魔鬼", "恐怖", "暴力", "色情", "性交", "性爱", "赌", "毒",
    "枪", "自杀", "裸", "淫", "香港", "台湾", "澳门", "新疆", "西藏", "社会主义",
    "资本主义", "世界大战", "特赦",
)


def blocked(text: str) -> bool:
    return any(word in text for word in BLOCKED)


def load_buckets(db_path: str):
    con = sqlite3.connect(db_path)
    keys: dict[str, dict[str, int]] = {}
    try:
        tables = [r[0] for r in con.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )]
        for t in tables:
            for key, value, weight in con.execute(f'select key, value, weight from "{t}"'):
                key = str(key or "")
                value = str(value or "")
                weight = int(weight or 0)
                if not HAN.match(value) or not (2 <= len(value) <= 4):
                    continue
                bucket = keys.setdefault(key, {})
                if weight > bucket.get(value, 0):
                    bucket[value] = weight
    finally:
        con.close()
    buckets = {}
    for key, bucket in keys.items():
        if not (2 <= len(bucket) <= MAX_BUCKET_WORDS):
            continue
        if max(bucket.values()) < MIN_BUCKET_TOP_WEIGHT:
            continue
        buckets[key] = bucket
    return buckets


def clean_wiki(text: str) -> str:
    text = html.unescape(text)
    text = COMMENT_RE.sub(" ", text)
    text = REF_RE.sub(" ", text)
    text = TEMPLATE_RE.sub(" ", text)
    text = TEMPLATE_RE.sub(" ", text)
    text = LINK_RE.sub(r"\1", text)
    text = EXTLINK_RE.sub(r"\1", text)
    text = URL_RE.sub(" ", text)
    text = TAG_RE.sub(" ", text)
    return text


def iter_wiki_text(path: str):
    dec = bz2.BZ2Decompressor()
    buf = ""
    in_text = False
    with open(path, "rb") as fh:
        while True:
            chunk = fh.read(1 << 20)
            if not chunk:
                break
            try:
                buf += dec.decompress(chunk).decode("utf-8", errors="ignore")
            except EOFError:
                break
            while True:
                if not in_text:
                    m = TEXT_OPEN.search(buf)
                    if not m:
                        # 保留最后 256 字符，避免标签跨块丢失
                        if len(buf) > 512:
                            buf = buf[-256:]
                        break
                    buf = buf[m.end():]
                    in_text = True
                pos = buf.find(TEXT_CLOSE)
                if pos < 0:
                    if len(buf) > 1 << 20:
                        yield buf[:-64]
                        buf = buf[-64:]
                    break
                yield buf[:pos]
                buf = buf[pos + len(TEXT_CLOSE):]
                in_text = False


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--audit", required=True)
    ap.add_argument("--max-han", type=int, default=60_000_000)
    ap.add_argument("--cache", default="", help="可选：pair 计数的 gzip pickle 缓存路径")
    ap.add_argument("--curated", default="", help="可选：人工审定上下文例 TSV（与统计结果合并）")
    args = ap.parse_args()

    jieba.initialize()
    cc = OpenCC("t2s")
    buckets = load_buckets(args.db)
    word_to_bucket: dict[str, tuple[str, dict[str, int]]] = {}
    for key, bucket in buckets.items():
        for word in bucket:
            # 同词在不同读音桶时，只保留最高权重的桶；同音桶歧义以读音本身为准。
            old = word_to_bucket.get(word)
            if old is None or max(bucket.values()) > max(old[1].values()):
                word_to_bucket[word] = (key, bucket)
    targets = set(word_to_bucket)
    print(f"同音桶 {len(buckets)} 个，目标词 {len(targets)} 个", flush=True)

    pair_counts: collections.Counter[tuple[str, str]] = collections.Counter()
    word_counts: collections.Counter[str] = collections.Counter()
    han_seen = 0
    text_seen = 0
    cached = None
    if args.cache and Path(args.cache).exists():
        with gzip.open(args.cache, "rb") as fh:
            cached = pickle.load(fh)
        pair_counts = cached["pair_counts"]
        word_counts = cached["word_counts"]
        han_seen = cached["han_seen"]
        text_seen = cached["text_seen"]
        print(f"载入缓存 {args.cache}：pair {len(pair_counts)}", flush=True)
    for raw in ([] if cached is not None else iter_wiki_text(args.corpus)):
        text = cc.convert(clean_wiki(raw))
        text_seen += len(text)
        # 粗略节流：只处理含汉字够多的段落
        if len(text) < 8:
            continue
        tail = ""
        for tok in jieba.cut(text, cut_all=False, HMM=False):
            if not tok:
                continue
            if not HAN.match(tok):
                tail = ""
                continue
            han_seen += len(tok)
            info = word_to_bucket.get(tok)
            if info is not None:
                word_counts[tok] += 1
                max_len = min(4, len(tail))
                for L in CTX_LENS:
                    if L <= max_len:
                        pair_counts[(tail[-L:], tok)] += 1
            tail = (tail + tok)[-4:]
        if han_seen >= args.max_han:
            break
    print(f"解压文本 {text_seen/1e6:.1f}M 字，汉字 {han_seen/1e6:.1f}M，pair 命中 {len(pair_counts)}", flush=True)
    if args.cache and cached is None:
        with gzip.open(args.cache, "wb", compresslevel=3) as fh:
            pickle.dump({"pair_counts": pair_counts, "word_counts": word_counts,
                         "han_seen": han_seen, "text_seen": text_seen}, fh, protocol=4)
        print(f"写入缓存 {args.cache}", flush=True)

    # 每个桶筛选高置信上下文：先按目标词归组，避免桶 × 全量 pair 的平方扫描。
    bucket_candidates: dict[str, list[tuple[int, int, str, str]]] = collections.defaultdict(list)
    for (ctx, word), cnt in pair_counts.items():
        info = word_to_bucket.get(word)
        if info is None or cnt < MIN_CTX_COUNT or blocked(ctx) or blocked(word):
            continue
        key, bucket = info
        other_max = max((pair_counts.get((ctx, w), 0) for w in bucket if w != word), default=0)
        if cnt < other_max * 2:
            continue
        bucket_candidates[key].append((cnt, len(ctx), ctx, word))

    selected: list[tuple[str, str, str, int, int, int, str]] = []  # ctx,next,pinyin,score,count,other_max,ratio_desc
    bucket_stats = []
    for key, candidates in bucket_candidates.items():
        bucket = buckets[key]
        # 同桶内优先长后缀、高计数；一个 ctx 只保留赢家
        candidates.sort(key=lambda x: (-x[1], -x[0], x[2], x[3]))
        seen_ctx = set()
        chosen = []
        for cnt, ctx_len, ctx, word in candidates:
            if ctx in seen_ctx:
                continue
            seen_ctx.add(ctx)
            other_max = max((pair_counts.get((ctx, w), 0) for w in bucket if w != word), default=0)
            chosen.append((ctx, word, cnt, other_max))
            if len(chosen) >= MAX_CTX_PER_BUCKET:
                break
        if chosen:
            bucket_stats.append((len(chosen), key, bucket, chosen))
            for ctx, word, cnt, other_max in chosen:
                # 分数映射到 NWX1：高置信上下文优先级高于普通搭配；仍保留可读的计数。
                score = min(1_000_000, 500_000 + cnt * 1000 + (cnt - other_max) * 100)
                selected.append((ctx, word, key.replace("'", " "), score, cnt, other_max, f"{cnt}:{other_max}"))

    if args.curated:
        by_pair = {(r[0], r[1]): r for r in selected}
        with open(args.curated, encoding="utf-8") as fh:
            for line in fh:
                line = line.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                cols = line.split("\t")
                if len(cols) < 5:
                    continue
                ctx, word, py, score, ratio = cols[0].strip(), cols[1].strip(), cols[2].strip(), int(cols[3]), cols[4].strip()
                if not ctx or not word or blocked(ctx) or blocked(word):
                    continue
                old = by_pair.get((ctx, word))
                if old is None or score > old[3]:
                    by_pair[(ctx, word)] = (ctx, word, py, score, 1, 0, ratio)
        selected = list(by_pair.values())

    selected.sort(key=lambda r: (-r[3], r[0], r[1]))
    # 同一 prev 最多 16 条（与 NWX1 上限一致），按分数截断，避免构建器再丢弃。
    per_prev = collections.Counter()
    final_rows = []
    for row in selected:
        if per_prev[row[0]] >= 16:
            continue
        per_prev[row[0]] += 1
        final_rows.append(row)

    with open(args.out, "w", encoding="utf-8") as fh:
        fh.write("# v0.9.191 上下文同音词表（由中文维基语料离线统计，工具生成，勿手改）\n")
        fh.write("# 列：前文后缀<TAB>下一词<TAB>全拼(空格分隔)<TAB>NWX1分值<TAB>计数:桶内其他词最大计数\n")
        for ctx, word, py, score, cnt, other_max, ratio in final_rows:
            fh.write(f"{ctx}\t{word}\t{py}\t{score}\t{ratio}\n")

    # 审计摘要：只输出统计与抽样，不堆全表
    top_sample = sorted(final_rows, key=lambda r: (-r[4], r[0]))[:80]
    with open(args.audit, "w", encoding="utf-8") as fh:
        fh.write("# 上下文同音词离线统计 v11 审计\n\n")
        fh.write(f"- 语料：`{Path(args.corpus).name}` 前 {args.max_han/1e6:.0f}M 汉字（{text_seen/1e6:.1f}M 字符文本），中文维基百科 dumps，CC BY-SA 4.0；经 OpenCC 转简体、剥离标记并做中性内容过滤；仅输出聚合计数与派生词对，不分发原文。\n")
        fh.write(f"- 同音桶：{len(buckets)} 个（2–4 字、桶内 2–{MAX_BUCKET_WORDS} 词、首词权重 ≥{MIN_BUCKET_TOP_WEIGHT}）；目标词 {len(targets)} 个。\n")
        fh.write(f"- 命中 pair：{len(pair_counts)}；满足「计数 ≥{MIN_CTX_COUNT} 且 ≥2× 桶内其他词」并入选：{len(final_rows)} 条，覆盖 {len(bucket_stats)} 个同音桶。\n")
        fh.write(f"- 单桶上限 {MAX_CTX_PER_BUCKET} 条，仅保留 3–4 字前文后缀；运行时只把候选池内已有词提到首位，不新增候选。\n\n")
        fh.write("## 抽样（按计数）\n\n| 前文 | 下一词 | 计数 | 桶内其他词最大 |\n|---|---|---:|---:|\n")
        for ctx, word, py, score, cnt, other_max, ratio in top_sample:
            fh.write(f"| {ctx} | {word} | {cnt} | {other_max} |\n")
    print(f"写出 {len(final_rows)} 条，覆盖 {len(bucket_stats)} 桶 → {args.out}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
