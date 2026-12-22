#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 1000 条确定性的词库质量评测集。"""

from __future__ import annotations

import argparse
import collections
import re
from pathlib import Path

from pypinyin import Style, lazy_pinyin

EvalCase = collections.namedtuple("EvalCase", "input_key expected category note")
HAN = re.compile(r"^[\u4e00-\u9fff]+$")


def load_seed(path: str) -> list[EvalCase]:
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


def build_cases(seed_path: str, benchmark_path: str, target: int = 1000) -> list[EvalCase]:
    cases = load_seed(seed_path)
    have = {(c.input_key, c.expected) for c in cases}
    with open(benchmark_path, encoding="utf-8") as fh:
        for line in fh:
            if len(cases) >= target:
                break
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            if not HAN.match(word) or not (2 <= len(word) <= 4):
                continue
            key = "'".join(lazy_pinyin(word, style=Style.NORMAL))
            if len(key.split("'")) != len(word):
                continue
            if (key, word) in have:
                continue
            have.add((key, word))
            cases.append(EvalCase(key, word, "benchmark", "common_words_benchmark"))
    if len(cases) < target:
        raise SystemExit(f"评测集不足 {target} 条：仅生成 {len(cases)} 条")
    return cases[:target]


def write_cases(cases: list[EvalCase], out: str) -> None:
    lines = [
        "# 米兰键盘词库质量评测集 v1（自动生成，勿手工改写；重新运行 build_lexicon_quality_eval.py 可复现）",
        "# 列：input_key<TAB>expected<TAB>category<TAB>note",
    ]
    for c in cases:
        lines.append(f"{c.input_key}\t{c.expected}\t{c.category}\t{c.note}")
    Path(out).write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--seed", required=True)
    ap.add_argument("--benchmark", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--target", type=int, default=1000)
    args = ap.parse_args()
    cases = build_cases(args.seed, args.benchmark, args.target)
    write_cases(cases, args.out)
    print(f"eval cases: {len(cases)} -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())