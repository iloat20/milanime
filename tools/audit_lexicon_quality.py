#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""审计米兰键盘完整词库（msime-pinyin full.db）的质量指标。"""

from __future__ import annotations

import argparse
import collections
import json
import os
import re
import sqlite3
import sys

try:
    from opencc import OpenCC
except Exception:  # pragma: no cover
    OpenCC = None

HAN_BASIC = re.compile(r"^[\u4e00-\u9fff]+$")
EXT_RANGE = re.compile(r"[\u3400-\u4dbf\u20000-\u3134f]")
# OpenCC t2s 在单字上把一级规范字“乾”误映射为“干”，保留该字。
OPENCC_KEEP = {"乾"}


Row = collections.namedtuple("Row", "table key jp value weight")


def _converter():
    if OpenCC is None:
        raise RuntimeError("缺少 opencc-python-reimplemented，请先安装")
    return OpenCC("t2s")


def load_level1_chars(path: str) -> set[str]:
    chars: set[str] = set()
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) >= 2:
                token = parts[1].strip()
                if token:
                    chars.add(token[0])
    return chars


def iter_rows(db_path: str):
    con = sqlite3.connect(db_path)
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )]
        for table in tables:
            q = '"' + table.replace('"', '""') + '"'
            for key, jp, value, weight in con.execute(
                f"SELECT key, jp, value, weight FROM {q}"
            ):
                yield Row(table, key or "", jp or "", value or "", int(weight or 0))
    finally:
        con.close()


def audit(db_path: str, level1_path: str) -> dict:
    cc = _converter()
    level1 = load_level1_chars(level1_path)
    rows = list(iter_rows(db_path))
    total = len(rows)
    contains_traditional = 0
    non_basic_han = 0
    ext_entries = 0
    weight_flat_9 = weight_flat_100 = weight_zero = 0
    groups: dict[str, set[str]] = collections.defaultdict(set)
    single_by_key: dict[str, list[Row]] = collections.defaultdict(list)
    single_chars: set[str] = set()
    single_entries = 0

    for r in rows:
        simp = cc.convert(r.value)
        if simp != r.value and r.value not in OPENCC_KEEP:
            contains_traditional += 1
        if simp:
            groups[simp].add(r.value)
        if not HAN_BASIC.match(r.value):
            non_basic_han += 1
        if EXT_RANGE.search(r.value):
            ext_entries += 1
        if r.weight == 9:
            weight_flat_9 += 1
        elif r.weight == 100:
            weight_flat_100 += 1
        elif r.weight == 0:
            weight_zero += 1
        if len(r.value) == 1 and r.table.startswith("tbl_1_"):
            single_entries += 1
            single_chars.add(r.value)
            single_by_key[r.key].append(r)

    trad_groups = sum(1 for variants in groups.values() if len(variants) > 1 and any(
        cc.convert(v) != v and v not in OPENCC_KEEP for v in variants
    ))
    single_outside = sum(1 for ch in single_chars if ch not in level1)
    keys_with_trad = 0
    keys_with_non_l1 = 0
    for key, items in single_by_key.items():
        top = sorted(items, key=lambda r: (-r.weight, r.value))[:8]
        if any(cc.convert(r.value) != r.value and r.value not in OPENCC_KEEP for r in top):
            keys_with_trad += 1
        if any(r.value not in level1 for r in top):
            keys_with_non_l1 += 1

    return {
        "total": total,
        "contains_traditional": contains_traditional,
        "trad_simp_duplicate_groups": trad_groups,
        "single_entries": single_entries,
        "single_unique_chars": len(single_chars),
        "single_outside_level1": single_outside,
        "single_keys": len(single_by_key),
        "single_keys_with_trad_top8": keys_with_trad,
        "single_keys_with_non_l1_top8": keys_with_non_l1,
        "non_basic_han_entries": non_basic_han,
        "ext_entries": ext_entries,
        "weight_flat_9": weight_flat_9,
        "weight_flat_100": weight_flat_100,
        "weight_zero": weight_zero,
    }


def render_markdown(report: dict, db_path: str, before: dict | None = None) -> str:
    lines = [
        "# 词库质量审计报告",
        "",
        f"- 审计库：`{os.path.basename(db_path)}`",
        f"- 总词条：{report['total']:,}",
        f"- 含繁体条目：{report['contains_traditional']:,}",
        f"- 繁简重复组：{report['trad_simp_duplicate_groups']:,}",
        f"- 单字条目：{report['single_entries']:,}（不同汉字 {report['single_unique_chars']:,}，一级表外 {report['single_outside_level1']:,}）",
        f"- 单字音节键：{report['single_keys']:,}；top8 含繁体键 {report['single_keys_with_trad_top8']:,}；top8 含非一级字键 {report['single_keys_with_non_l1_top8']:,}",
        f"- 含非基本区/扩充区字符条目：{report['non_basic_han_entries']:,}（含扩充区 {report['ext_entries']:,}）",
        f"- 平坦权重簇：weight=9 {report['weight_flat_9']:,}；weight=100 {report['weight_flat_100']:,}；weight=0 {report['weight_zero']:,}",
        "",
    ]
    if before:
        lines += [
            "## 前后对照",
            "",
            "| 指标 | 重建前 | 重建后 |",
            "| --- | ---: | ---: |",
        ]
        for k in report:
            lines.append(f"| {k} | {before.get(k, 0):,} | {report[k]:,} |")
        lines.append("")
    lines += [
        "## 目标",
        "",
        "- 运行时含繁体 0、繁简重复组 0、扩展区垃圾 0；单字严格收敛到一级 3500 字 + 审定多音字。",
        "- 多字词按 wordfreq zipf 校准核心/扩展权重带，保留合法一级字表外专名与项目词。",
        "- 评测门禁见 Task 5：Top1 ≥95%、Top8 ≥99.5%、noise@8 <2%。",
        "",
    ]
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--md-out")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--before-json")
    args = ap.parse_args()
    report = audit(args.db, args.level1)
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True))
    else:
        print(json.dumps(report, ensure_ascii=False))
    if args.md_out:
        before = None
        if args.before_json and os.path.exists(args.before_json):
            with open(args.before_json, encoding="utf-8") as fh:
                before = json.load(fh)
        with open(args.md_out, "w", encoding="utf-8") as fh:
            fh.write(render_markdown(report, args.db, before))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())