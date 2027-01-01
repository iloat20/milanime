#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""多音字/专名读音自动发现（v0.9.279，离线审计，不自动改库）。

扫描 full.db 中所有词条：对含多音字（pypinyin heteronym 数量 > 1）的词，若当前词条读音
不是该字的默认读音、且该词尚未登记在 polyphone_overrides.tsv，则列为待人工复核候选。
输出 TSV（词<TAB>当前全拼<TAB>字<TAB>读作<TAB>默认读音）与 Markdown 报告。
"""
from __future__ import annotations

import argparse
import collections
import sqlite3
from pathlib import Path

try:
    from pypinyin import Style, pinyin
except Exception:  # pragma: no cover
    pinyin = None

ROOT = Path(__file__).resolve().parents[2]
MAX_ROWS = 4000


def heteronym_map(word: str) -> list[list[str]]:
    if pinyin is None:
        return []
    return [list(r) for r in pinyin(word, style=Style.NORMAL, heteronym=True)]


def find_candidates(rows: list[tuple[str, str, str]], override_words: set[str]) -> list[tuple[str, str, str, str, str]]:
    """rows: (key, value, weight)；key 用撇号分隔音节。返回 (词, 当前全拼, 字, 读作, 默认读音)。"""
    out = []
    for key, word, _weight in rows:
        if word in override_words or len(word) < 1 or len(word) > 8:
            continue
        syllables = [s for s in key.split("'") if s]
        if len(syllables) != len(word):
            continue
        readings = heteronym_map(word)
        if len(readings) != len(word):
            continue
        for ch, syl, options in zip(word, syllables, readings):
            if len(options) < 2 or syl not in options:
                continue
            default = options[0]
            if syl != default:
                out.append((word, key, ch, syl, default))
                break
        if len(out) >= MAX_ROWS:
            break
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--overrides", default="tools/lexicon/sources.lock.json")
    ap.add_argument("--out-tsv", default="docs/POLYPHONE_CANDIDATES.tsv")
    ap.add_argument("--report", default="docs/POLYPHONE_AUDIT.md")
    args = ap.parse_args()
    override_words = set()
    overrides_path = ROOT / "tools/lexicon/sources.lock.json"
    if overrides_path.is_file():
        import json
        lock = json.loads(overrides_path.read_text(encoding="utf-8"))
        for ov in lock.get("weight_overrides", []):
            p = ROOT / ov.get("path", "")
            if p.is_file():
                for line in p.read_text(encoding="utf-8").splitlines():
                    if line and not line.startswith("#"):
                        override_words.add(line.split("\t")[0].strip())
    con = sqlite3.connect(args.db)
    rows = []
    for (table,) in con.execute("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%'"):
        for key, word, weight in con.execute(f'SELECT key, value, weight FROM "{table}"'):
            if key and word and weight:
                rows.append((str(key), str(word), int(weight)))
    con.close()
    rows.sort(key=lambda r: (-r[2], r[1]))
    cands = find_candidates(rows, override_words)
    out_tsv = ROOT / args.out_tsv
    out_tsv.parent.mkdir(parents=True, exist_ok=True)
    lines = ["# 词<TAB>当前全拼<TAB>字<TAB>读作<TAB>默认读音"]
    for row in cands:
        lines.append("\t".join(row))
    out_tsv.write_text("\n".join(lines) + "\n", encoding="utf-8")
    by_char = collections.Counter(row[2] for row in cands)
    report = ROOT / args.report
    report_lines = [
        "# 多音字/专名读音待审清单（v0.9.279）",
        "",
        f"- 扫描词条：{len(rows)}；待审候选：{len(cands)}（最多 {MAX_ROWS} 条）",
        f"- 候选明细：`{out_tsv.relative_to(ROOT)}`",
        "- 说明：仅离线审计，不改词库/不联网；复核后按需加入 polyphone_overrides.tsv。",
        "",
        "## 高频字 TOP 20",
        "",
        "| 字 | 候选数 |",
        "|---|---:|",
    ]
    for ch, count in by_char.most_common(20):
        report_lines.append(f"| {ch} | {count} |")
    report.write_text("\n".join(report_lines) + "\n", encoding="utf-8")
    print(f"audit_polyphone_candidates: rows={len(rows)} candidates={len(cands)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
