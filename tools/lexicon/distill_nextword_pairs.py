#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从语料 bigram 上下文表离线蒸馏每前词 Top-K 下一词只读表（v0.9.279，NWX1 补充上下文）。

读取 context_bigram_v13/v14 与 context_homophones_long_v12，按 (前词, 下一词) 取最高语料分，
每前词保留 Top-K（默认 16）。输出列与 build_nextword_index.py --contexts 完全兼容；
分值落在 2,100,000 - rank*1000（高于词典基础搭配的 +2,000,000 优先级偏移、低于显式 pin），
不会盖过手写搭配/词典基础搭配（二者 +2,000,000 优先级）。
"""
from __future__ import annotations

import argparse
import collections
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_INPUTS = [
    "tools/lexicon/context_bigram_v13.tsv",
    "tools/lexicon/context_bigram_v14.tsv",
    "tools/lexicon/context_homophones_long_v12.tsv",
]
BASE_SCORE = 2_100_000
RANK_STEP = 1_000


def _is_han(text: str) -> bool:
    return bool(text) and all("\u4e00" <= ch <= "\u9fff" for ch in text)


def distill(paths: list[Path], top_k: int = 16) -> list[tuple[str, str, str, int]]:
    evidence: dict[str, dict[str, tuple[float, str, int]]] = collections.defaultdict(dict)
    for path in paths:
        if not path.is_file():
            continue
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) < 4:
                continue
            prev, nxt, pinyin = cols[0].strip(), cols[1].strip(), " ".join(cols[2].split()).strip()
            if not _is_han(prev) or not _is_han(nxt) or not (2 <= len(nxt) <= 4) or not pinyin:
                continue
            try:
                score = int(cols[3])
            except ValueError:
                continue
            count = score
            if len(cols) >= 5 and ":" in cols[4]:
                head = cols[4].split(":", 1)[0].strip()
                if head.isdigit():
                    count = int(head)
            quality = float(score) + math.log1p(max(0, count)) * 50_000.0
            old = evidence[prev].get(nxt)
            if old is None or quality > old[0]:
                evidence[prev][nxt] = (quality, pinyin, score)
    out: list[tuple[str, str, str, int]] = []
    for prev in sorted(evidence, key=lambda s: s.encode("utf-8")):
        ranked = sorted(evidence[prev].items(), key=lambda kv: (-kv[1][0], kv[0]))[:top_k]
        for rank, (nxt, (_quality, pinyin, _score)) in enumerate(ranked):
            out.append((prev, nxt, pinyin, BASE_SCORE - rank * RANK_STEP))
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--inputs", nargs="+", default=DEFAULT_INPUTS)
    ap.add_argument("--out", default="tools/lexicon/nextword_distilled_v15.tsv")
    ap.add_argument("--top", type=int, default=16)
    args = ap.parse_args()
    rows = distill([ROOT / p for p in args.inputs], args.top)
    out = ROOT / args.out
    lines = [
        "# v0.9.279 下一词搭配离线蒸馏表（每前词 Top-%d；工具生成勿手改）" % args.top,
        "# 列：前词<TAB>下一词<TAB>全拼(空格分隔)<TAB>NWX1分值",
    ]
    for prev, nxt, pinyin, score in rows:
        lines.append(f"{prev}\t{nxt}\t{pinyin}\t{score}")
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"distill_nextword_pairs: heads={len({r[0] for r in rows})} pairs={len(rows)} -> {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
