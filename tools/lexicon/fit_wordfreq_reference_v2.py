#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 v0.9.205 基线全库拟合全局 wordfreq Zipf -> 统一参考 Zipf 的等渗曲线。

瓶颈：wordfreq 的中文网络语料与本地 rime-frost/项目词库的词频量纲不同，直接把
wordfreq zipf 当参考 Zipf 会把「你会/人去/社会」等词抬到不合理的量级。这里用
v0.9.205 基线 full.db 中每个多字词的 (wordfreq zipf, 参考 Zipf) 样本，按 0.05
分箱后做加权 PAVA，得到单调、可复现的全局校准曲线；项目类别校准在此基础上由
`fit_category_reference_v2.py` 单独拟合类别分位数。
"""
from __future__ import annotations

import argparse
import collections
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from unified_weights import default_scale  # noqa: E402
from wordfreq import zipf_frequency  # noqa: E402

BIN_WIDTH = 0.05
MAX_WF_ZIPF = 8.0


def pava(points: list[tuple[float, float, int]]) -> list[tuple[float, float]]:
    """加权保序回归；points 已按 x 升序，返回 (x, fitted_y)。"""
    blocks: list[list[float]] = []
    for x, y, n in points:
        blocks.append([x, x, y, float(n)])
        while len(blocks) >= 2 and blocks[-2][2] > blocks[-1][2] + 1e-12:
            b = blocks.pop()
            a = blocks.pop()
            w = a[3] + b[3]
            blocks.append([a[0], b[1], (a[2] * a[3] + b[2] * b[3]) / w, w])
    out: list[tuple[float, float]] = []
    for start, end, y, _w in blocks:
        out.append(((start + end) / 2.0, y))
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True, help="v0.9.205 基线 full.db（解压后的 sqlite）")
    ap.add_argument("--out", default=str(ROOT / "tools/lexicon/wordfreq_reference_v2.tsv"))
    args = ap.parse_args()

    scale = default_scale()
    con = sqlite3.connect(args.db)
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )]
        weights: dict[str, int] = {}
        for table in tables:
            q = '"' + table.replace('"', '""') + '"'
            for _key, value, weight in con.execute(f'SELECT key, value, weight FROM {q}'):
                if len(value) >= 2:
                    weights[value] = max(weights.get(value, 0), int(weight or 0))
    finally:
        con.close()

    bins: dict[int, list[float]] = collections.defaultdict(list)
    for word, weight in weights.items():
        z = float(zipf_frequency(word, "zh"))
        if z <= 0:
            continue
        b = min(int(MAX_WF_ZIPF / BIN_WIDTH), round(z / BIN_WIDTH))
        bins[b].append(scale.weight_to_zipf(weight))
    points: list[tuple[float, float, int]] = []
    for b in sorted(bins):
        vals = bins[b]
        points.append((b * BIN_WIDTH, sum(vals) / len(vals), len(vals)))
    iso = pava(points)

    lines = [
        "# v0.9.205 baseline global wordfreq Zipf -> reference Zipf (0.05-bin weighted PAVA)",
        "wf_zipf\tref_zipf",
    ]
    for x, y in iso:
        lines.append(f"{x:.3f}\t{y:.6f}")
    Path(args.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"wordfreq reference: {len(points)} bins, {len(iso)} nodes -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())