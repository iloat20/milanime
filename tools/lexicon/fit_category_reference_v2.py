#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 v0.9.205 基线全库拟合“项目类别 + 词长分层 -> 参考 Zipf”等渗曲线。

用途：替代旧的 `CATEGORY_PRIOR` 乘数与类别保底，也替代会受 pin/长度地板扭曲的
分位数映射。对每个 (category, bucket)（bucket = 2/3/4+，另存 `*` 总体回退），
把项目词在 v0.9.205 基线中的参考 Zipf 作为目标，对 wordfreq Zipf 做 0.01
分箱后的加权 PAVA 保序回归；输出单调分段曲线，运行时线性插值。
"""
from __future__ import annotations

import argparse
import collections
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from lexicon_clean import load_source_lock, load_tsv_sources, normalize_word  # noqa: E402
from unified_weights import default_scale, length_bucket  # noqa: E402
from wordfreq import zipf_frequency  # noqa: E402

WF_BIN = 0.01
MIN_CATEGORY_SAMPLES = 1


def pava(points: list[tuple[float, float, int]]) -> list[tuple[float, float]]:
    blocks: list[list[float]] = []
    for x, y, n in points:
        blocks.append([x, x, y, float(n)])
        while len(blocks) >= 2 and blocks[-2][2] > blocks[-1][2] + 1e-12:
            b = blocks.pop()
            a = blocks.pop()
            w = a[3] + b[3]
            blocks.append([a[0], b[1], (a[2] * a[3] + b[2] * b[3]) / w, w])
    return [((start + end) / 2.0, y) for start, end, y, _ in blocks]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True, help="v0.9.205 基线 full.db（解压后的 sqlite）")
    ap.add_argument("--lock", default=str(ROOT / "tools/lexicon/sources.lock.json"))
    ap.add_argument("--out", default=str(ROOT / "tools/lexicon/project_category_reference_v2.tsv"))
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

    lock = load_source_lock(Path(args.lock))
    rows = list(load_tsv_sources(lock))
    pinned_words = {normalize_word(r.word) for r in rows if r.priority == "pin"}
    samples: dict[tuple[str, str], list[tuple[float, float]]] = collections.defaultdict(list)
    seen: set[str] = set()
    for row in rows:
        word = normalize_word(row.word)
        if not word or word in seen or word in pinned_words:
            continue
        seen.add(word)
        w = weights.get(word, 0)
        z = float(zipf_frequency(word, "zh"))
        if w <= 0 or z <= 0:
            continue
        target = scale.weight_to_zipf(w)
        bucket = length_bucket(word)
        samples[(row.category, bucket)].append((z, target))
        samples[(row.category, "*")].append((z, target))

    lines = [
        "# v0.9.205 baseline (category, length bucket) -> reference Zipf isotonic calibration",
        "# columns: category, bucket (2/3/4+/*), wf_zipf, ref_zipf",
        "category\tbucket\twf_zipf\tref_zipf",
    ]
    kept = 0
    for (cat, bucket) in sorted(samples):
        pts = samples[(cat, bucket)]
        if len(pts) < MIN_CATEGORY_SAMPLES:
            continue
        binned: dict[int, list[float]] = collections.defaultdict(list)
        for z, y in pts:
            binned[round(z / WF_BIN)].append(y)
        nodes_in = [
            (b * WF_BIN, sum(v) / len(v), len(v))
            for b, v in sorted(binned.items())
        ]
        iso = pava(nodes_in)
        kept += 1
        lines.append(f"# {cat} {bucket} n={len(pts)}")
        for x, y in iso:
            lines.append(f"{cat}\t{bucket}\t{x:.3f}\t{y:.6f}")
    Path(args.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"category reference: {kept} category/bucket curves -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())