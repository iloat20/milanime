#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成物理误触评测集（v0.9.191）：邻键、换位、漏键、多打各 200 例。

只保留「原串不是合法完整拼音」的误触样本（与产品纠错触发门控一致），
期望词为对应同音桶的最高频词，来源为当前词库高权 2 字词。
用法：python3 tools/lexicon/gen_typo_physical_eval.py --db <full.db> --out eval/zh_typo_physical_v1.tsv
"""
from __future__ import annotations
import argparse, collections, random, sqlite3, sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from build_context_homophones import blocked

ROWS = (("qwertyuiop", 0.0), ("asdfghjkl", 0.5), ("zxcvbnm", 1.0))


def is_valid(raw: str, syllables: set[str]) -> bool:
    n = len(raw)
    if n == 0:
        return False
    dp = [False] * (n + 1)
    dp[0] = True
    for i in range(n):
        if not dp[i]:
            continue
        for L in range(1, 7):
            if i + L <= n and raw[i:i + L] in syllables:
                dp[i + L] = True
    return dp[n]


def key_pos(ch: str):
    for y, (row, off) in enumerate(ROWS):
        if ch in row:
            return off + row.index(ch), float(y)
    return None


def build_neighbors():
    out = {}
    for row, _ in ROWS:
        for ch in row:
            x, y = key_pos(ch)
            arr = []
            for row2, _ in ROWS:
                for ch2 in row2:
                    if ch2 == ch:
                        continue
                    nx, ny = key_pos(ch2)
                    if ((nx - x) ** 2 + (ny - y) ** 2) ** 0.5 <= 1.22:
                        arr.append(ch2)
            out[ch] = arr
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--per-type", type=int, default=200)
    args = ap.parse_args()
    syllables = {l.strip() for l in Path("tools/lexicon/syllables_413.txt").read_text(encoding="utf-8").splitlines() if l.strip()}
    nbr = build_neighbors()
    con = sqlite3.connect(args.db)
    buckets = collections.defaultdict(list)
    for (t,) in con.execute("select name from sqlite_master where type='table' and name like 'tbl_%'"):
        for k, v, w in con.execute(f'select key,value,weight from "{t}"'):
            if len(v) == 2 and all("\u4e00" <= ch <= "\u9fff" for ch in v):
                buckets[k].append((v, int(w or 0)))
    con.close()
    words = []
    for k, b in buckets.items():
        segs = k.split("'")
        if len(segs) != 2:
            continue
        w, wt = max(b, key=lambda x: x[1])
        if wt < 3000 or blocked(w):
            continue
        raw = "".join(segs)
        if not (4 <= len(raw) <= 12) or not is_valid(raw, syllables):
            continue
        words.append((wt, raw, w, k))
    words.sort(reverse=True)
    random.seed(191)
    samples = {t: [] for t in ("neighbor", "transpose", "deletion", "insertion")}
    used = {t: set() for t in samples}
    for wt, raw, word, key in words:
        n = len(raw)
        cands = collections.defaultdict(list)
        for i in range(n):
            # 邻键：替换一个键
            for ch in nbr.get(raw[i], []):
                typo = raw[:i] + ch + raw[i + 1:]
                if not is_valid(typo, syllables):
                    cands["neighbor"].append((typo, i, raw[i], ch))
            # 漏键：漏掉一个键
            if n >= 4:
                typo = raw[:i] + raw[i + 1:]
                if not is_valid(typo, syllables):
                    cands["deletion"].append((typo, i, raw[i], ""))
        for i in range(n - 1):
            if raw[i] != raw[i + 1]:
                typo = raw[:i] + raw[i + 1] + raw[i] + raw[i + 2:]
                if not is_valid(typo, syllables):
                    cands["transpose"].append((typo, i, raw[i] + raw[i + 1], ""))
        for i in range(n + 1):
            # 多打：在位置 i 插入相邻键（上一键或下一键的邻键，模拟连击/胖指）
            bases = []
            if i > 0:
                bases.extend(nbr.get(raw[i - 1], []))
            if i < n:
                bases.extend(nbr.get(raw[i], []))
            for ch in sorted(set(bases)):
                typo = raw[:i] + ch + raw[i:]
                if not is_valid(typo, syllables):
                    cands["insertion"].append((typo, i, ch, ""))
        for t in samples:
            if len(samples[t]) >= args.per_type:
                continue
            pool = [c for c in cands[t] if c[0] not in used[t]]
            if not pool:
                continue
            typo = random.choice(pool)[0]
            used[t].add(typo)
            samples[t].append((t, typo, word, key, wt))
    with open(args.out, "w", encoding="utf-8") as fh:
        fh.write("# v0.9.191 物理误触评测集（由高权 2 字词按 QWERTY 几何/换位/漏键/多打各 200 例生成）\n")
        fh.write("# 仅保留原串非合法完整拼音；列：类别<TAB>误触输入<TAB>期望词（| 分隔）\n")
        for t in ("neighbor", "transpose", "deletion", "insertion"):
            for cat, typo, word, key, wt in samples[t]:
                fh.write(f"{cat}\t{typo}\t{word}\n")
    print({k: len(v) for k, v in samples.items()}, "total", sum(len(v) for v in samples.values()))


if __name__ == "__main__":
    main()
