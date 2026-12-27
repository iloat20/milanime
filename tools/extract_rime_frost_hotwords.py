#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 rime-frost 最新一批 weight=0 热词映射为项目校准表。

上游 `cn_dicts/others.dict.yaml` 的每日热词以 weight=0 记录；项目清洗层会过滤
weight<10 的词条，因此按 wordfreq（zh）经统一参考尺度映射为低/中档校准权重，
只补入指定日期批次的热词，不改变既有词频与排序。

示例：
  python3 tools/extract_rime_frost_hotwords.py \
    --others-file /path/to/rime-frost/cn_dicts/others.dict.yaml \
    --since "2026-12-22 新增" \
    --out tools/lexicon/rime_frost_hot_20261227.tsv
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from unified_weights import ReferenceScale  # noqa: E402
from wordfreq import zipf_frequency  # noqa: E402

HEADER = [
    "# 白霜词库 2026-12-22~12-27 新增热词校准表（工具生成，勿手改）",
    "# 来源：gaboolic/rime-frost commit bd804bd6bc95c02b3b3dcc6e2018725841f13992（GPL-3.0）；上游 cn_dicts/others.dict.yaml 新增的 weight=0 热词",
    "# 列：词<TAB>全拼(空格分隔)<TAB>校准权重<TAB>来源标签；权重由 wordfreq zh 经统一参考尺度映射，仅补入项目清洗层",
    "# 上游 weight=0 词条本会被清洗管线 weight<10 低置信过滤丢弃，此表让最新白霜热词真正进入运行时词库。",
]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--others-file", required=True)
    ap.add_argument("--since", default="2026-12-22 新增")
    ap.add_argument("--out", required=True)
    ap.add_argument("--max-weight", type=int, default=20000)
    args = ap.parse_args()

    lines = Path(args.others_file).read_text(encoding="utf-8").splitlines()
    start = next(i for i, line in enumerate(lines) if args.since in line)
    rows: list[tuple[str, str]] = []
    seen = set()
    for line in lines[start:]:
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        m = re.search(r"(\d+)\s*$", parts[1])
        if m:
            pinyin = parts[1][: m.start()].strip()
        elif len(parts) >= 3 and parts[2].strip().isdigit():
            pinyin = parts[1].strip()
        else:
            continue
        word = parts[0].strip()
        if len(word) <= 1 or word in seen:
            continue
        seen.add(word)
        rows.append((word, pinyin))

    scale = ReferenceScale.load()
    out = list(HEADER)
    for word, pinyin in rows:
        z = zipf_frequency(word, "zh")
        weight = max(1, min(args.max_weight, scale.zipf_to_weight(z)))
        out.append(f"{word}\t{pinyin}\t{weight}\trime-frost-hot")
    Path(args.out).write_text("\n".join(out) + "\n", encoding="utf-8")
    print(f"entries={len(rows)} -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
