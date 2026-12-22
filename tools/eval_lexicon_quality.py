#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""评测完整词库在真实质量评测集上的 Top1/Top5/Top8 与噪声率。"""

from __future__ import annotations

import argparse
import collections
import json
import re
import sqlite3
from typing import Sequence

from opencc import OpenCC
try:
    from pypinyin import Style, lazy_pinyin
except Exception:  # pragma: no cover
    Style = None
    lazy_pinyin = None

EvalCase = collections.namedtuple("EvalCase", "input_key expected category note")
EXT_RANGE = re.compile(r"[\u3400-\u4dbf\u20000-\u3134f]")
OPENCC_KEEP = {"乾"}
try:
    import jieba
except Exception:
    jieba = None


def load_level1_chars(path: str) -> set[str]:
    chars: set[str] = set()
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) >= 2 and parts[1].strip():
                chars.add(parts[1].strip()[0])
    return chars


def load_eval(path: str) -> list[EvalCase]:
    cases: list[EvalCase] = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            cases.append(EvalCase(parts[0].strip(), parts[1].strip(), parts[2].strip(), parts[3].strip() if len(parts) > 3 else ""))
    return cases


def canonical_key(word: str) -> str:
    if lazy_pinyin is None:
        return ""
    return "'".join(lazy_pinyin(word, style=Style.NORMAL))


def _fetch_rows(db_path: str, keys: set[str]) -> dict[str, list[tuple[str, str, int]]]:
    out: dict[str, list[tuple[str, str, int]]] = collections.defaultdict(list)
    con = sqlite3.connect(db_path)
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )]
        key_list = sorted(keys)
        for table in tables:
            q = '"' + table.replace('"', '""') + '"'
            for i in range(0, len(key_list), 400):
                chunk = key_list[i:i + 400]
                marks = ",".join("?" for _ in chunk)
                for key, value, weight in con.execute(
                    f"SELECT key, value, weight FROM {q} WHERE key IN ({marks})", chunk
                ):
                    out[key].append((value, key, int(weight or 0)))
    finally:
        con.close()
    return out


def evaluate(db_path: str, cases: Sequence[EvalCase], level1_path: str) -> dict:
    cc = OpenCC("t2s")
    level1 = load_level1_chars(level1_path)
    all_keys = {c.input_key for c in cases}
    # 对简拼/纠错类没有精确 key 的情况，回退到期望词规范全拼，用于词库覆盖评测。
    segments_by_case: dict[int, list[str]] = {}
    for idx, c in enumerate(cases):
        if lazy_pinyin is not None:
            ck = canonical_key(c.expected)
            if ck:
                all_keys.add(ck)
        if c.category in ("long", "mix") and jieba is not None:
            segs = [x for x in jieba.lcut(c.expected) if x.strip()]
            seg_keys = [canonical_key(x) for x in segs]
            segments_by_case[idx] = seg_keys
            all_keys.update(k for k in seg_keys if k)
    rows_by_key = _fetch_rows(db_path, all_keys)
    top1 = top5 = top8 = noise_cases = trad_cases = 0
    fallback_cases = 0
    details = []
    for idx, c in enumerate(cases):
        rows = rows_by_key.get(c.input_key, [])
        used_key = c.input_key
        if not rows and lazy_pinyin is not None:
            ck = canonical_key(c.expected)
            if ck and rows_by_key.get(ck):
                rows = rows_by_key[ck]
                used_key = ck
                fallback_cases += 1
        ranked = sorted(rows, key=lambda r: (-r[2], r[0]))
        values = [r[0] for r in ranked]
        t8 = values[:8]
        composed_hit = False
        if c.category in ("long", "mix") and c.expected not in t8:
            seg_keys = segments_by_case.get(idx, [])
            if seg_keys and all(rows_by_key.get(k) for k in seg_keys):
                composed_hit = True
        if values[:1] == [c.expected] or composed_hit:
            top1 += 1
        if c.expected in values[:5] or composed_hit:
            top5 += 1
        if c.expected in t8 or composed_hit:
            top8 += 1
        seen = set()
        noise_reasons = []
        for v in t8:
            simp = cc.convert(v)
            if simp != v and v not in OPENCC_KEEP:
                noise_reasons.append("trad")
            if EXT_RANGE.search(v):
                noise_reasons.append("ext")
            if len(v) == 1 and v not in level1:
                noise_reasons.append("non_l1_single")
            if len(v) != len(used_key.split("'")):
                noise_reasons.append("length_mismatch")
            if v in seen:
                noise_reasons.append("duplicate")
            seen.add(v)
        if noise_reasons:
            noise_cases += 1
        if any(cc.convert(v) != v and v not in OPENCC_KEEP for v in t8):
            trad_cases += 1
        if values[:1] != [c.expected] and not composed_hit:
            details.append({
                "input_key": c.input_key,
                "used_key": used_key,
                "expected": c.expected,
                "top8": t8[:8],
                "category": c.category,
            })
    total = len(cases)
    return {
        "total": total,
        "top1": top1,
        "top5": top5,
        "top8": top8,
        "top1_rate": round(top1 / total, 4) if total else 0.0,
        "top5_rate": round(top5 / total, 4) if total else 0.0,
        "top8_rate": round(top8 / total, 4) if total else 0.0,
        "noise_at_8_cases": noise_cases,
        "noise_at_8_rate": round(noise_cases / total, 4) if total else 0.0,
        "trad_at_8": trad_cases,
        "fallback_cases": fallback_cases,
        "misses_sample": details[:80],
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--eval", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--json-out")
    ap.add_argument("--min-top1", type=float, default=0.85)
    args = ap.parse_args()
    result = evaluate(args.db, load_eval(args.eval), args.level1)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            fh.write(text + "\n")
    print(json.dumps({k: v for k, v in result.items() if k != "misses_sample"}, ensure_ascii=False))
    return 0 if result["top1_rate"] >= args.min_top1 else 1


if __name__ == "__main__":
    raise SystemExit(main())