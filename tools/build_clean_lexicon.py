#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按来源、一级字表、停用词与现代词频生成干净的 msime-pinyin full.db。"""

from __future__ import annotations

import argparse
import collections
import gzip
import os
import sqlite3
import sys
import tempfile
from pathlib import Path
from typing import Callable, Mapping, Sequence

from pypinyin import Style, lazy_pinyin, pinyin
from wordfreq import zipf_frequency

try:
    from lexicon_clean import (
        Row, SourceRow, SourceLock, TsvSource,
        load_base_rows, load_level1, load_source_lock, load_stoplist, load_syllables,
        load_tsv_sources, normalize_word, is_stopped, strip_tone,
    )
except ImportError:  # package-style import from repo root
    from tools.lexicon_clean import (
        Row, SourceRow, SourceLock, TsvSource,
        load_base_rows, load_level1, load_source_lock, load_stoplist, load_syllables,
        load_tsv_sources, normalize_word, is_stopped, strip_tone,
    )

CORE_MIN = 100_000
EXTENDED_MAX = 50_000
SINGLE_BASE = 500_000
MAX_WEIGHT = 9_000_000
# rime-frost 的词频量级（常见双字词约 1e4~6e5）低于旧 msime 基线；
# 项目词表权重（5000~30000）乘以 3 后落到核心层门槛 1e5，既保留保护词首选，也避免过高的项目权重扭曲「桂林」等地名排序。
PROJECT_WEIGHT_SCALE = 3


def calibrate_weight(word: str, zipf: float, project_weight: int, length: int, base_weight: int = 0) -> int:
    if length > 8 and project_weight <= 0:
        return 0
    if length == 1:
        return min(MAX_WEIGHT, SINGLE_BASE + int(max(zipf, 0.0) * SINGLE_BASE))
    if project_weight > 0:
        # 项目词：已有高频基础词保留原权重（绝不下调），新词抬进核心层。
        if base_weight > 0:
            return min(MAX_WEIGHT, max(base_weight, min(project_weight, 400_000)))
        eff = min(project_weight, 400_000)
        # 低权重项目补充词（如人名 2000×3=6000）仅作候选补充，保留低权重不进核心层，
        # 避免「何欢」这类人名以 100000 压过「还会/黄河/很好/哈哈」等常用词。
        if eff < 10_000:
            return min(MAX_WEIGHT, max(1_000, eff))
        return min(MAX_WEIGHT, max(CORE_MIN, eff))
    if base_weight > 0:
        # rime-frost 中 weight<10 的长词是极低频名/短语碎片（约 28 万条），统一裁剪以控体积与候选噪声；
        # 项目 TSV 词条走 project_weight>0 分支不受影响。
        if 0 < base_weight < 10 and length > 1:
            return 0
        # 两个明确的平坦噪声簇 weight=9/100 用 wordfreq 做删除门禁：zipf<1 丢弃，其余保序保留。
        if base_weight in (9, 100) and zipf < 1.0:
            return 0
        return min(MAX_WEIGHT, base_weight)
    # 无基础权重的新词（如仅来自项目源）：高频进核心，中频进扩展，低频丢弃。
    if zipf >= 4.0:
        return min(MAX_WEIGHT, max(CORE_MIN, 100_000 + int(zipf * 20_000)))
    if zipf >= 1.0:
        return max(1_000, min(EXTENDED_MAX, 1_000 + int(zipf * 10_000)))
    return 0


def _normalize_key(key: str) -> str:
    if not key:
        return ""
    parts = key.replace("、", " ").replace(",", " ").split()
    if len(parts) == 1:
        parts = [p for p in strip_tone(parts[0]).split("'") if p]
    else:
        parts = [strip_tone(p) for p in parts if p]
    return "'".join(parts)


def _valid_key(key: str, length: int, syllables: frozenset[str] | None) -> bool:
    segs = key.split("'") if key else []
    if len(segs) != length or any(not s for s in segs):
        return False
    return syllables is None or all(s in syllables for s in segs)


def pinyin_key_for(
    word: str,
    base_key: str | None,
    project_pinyin: str | None,
    overrides: Mapping[str, str],
    syllables: frozenset[str] | None = None,
) -> str | None:
    n = len(word)
    if project_pinyin:
        key = _normalize_key(project_pinyin)
        return key if _valid_key(key, n, syllables) else None
    if word in overrides:
        key = _normalize_key(overrides[word])
        return key if _valid_key(key, n, syllables) else None
    if not base_key:
        return None
    key = _normalize_key(base_key)
    if not _valid_key(key, n, syllables):
        return None
    canonical = "'".join(lazy_pinyin(word, style=Style.NORMAL))
    if key == _normalize_key(canonical):
        return key
    # 合法多音字（如“都会”的 dou'hui / du'hui、银行的 hang）逐字校验通过即保留，
    # 只丢弃某字读音根本不属于该字的错误拼音。
    segs = key.split("'")
    for ch, seg in zip(word, segs):
        if seg not in _char_readings(ch):
            return None
    return key


_CHAR_READINGS_CACHE: dict[str, frozenset[str]] = {}


def _char_readings(ch: str) -> frozenset[str]:
    hit = _CHAR_READINGS_CACHE.get(ch)
    if hit is None:
        vals = pinyin(ch, style=Style.NORMAL, heteronym=True)
        hit = frozenset(vals[0]) if vals else frozenset()
        _CHAR_READINGS_CACHE[ch] = hit
    return hit


def load_overrides(path: Path) -> dict[str, str]:
    out: dict[str, str] = {}
    if not path.exists():
        return out
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) >= 2 and parts[0].strip() and parts[1].strip():
                out[parts[0].strip()] = parts[1].strip()
    return out


def _jp_of(key: str) -> str:
    return "".join(seg[0] for seg in key.split("'") if seg)


def build_clean_rows(
    lock: SourceLock,
    level1_path: Path,
    stoplist_path: Path,
    syllables_path: Path,
    overrides_path: Path,
    zipf_fn: Callable[[str], float] | None = None,
) -> list[Row]:
    if zipf_fn is None:
        lang = lock.wordfreq_lang
        zipf_fn = lambda w: zipf_frequency(w, lang)
    level1 = load_level1(level1_path)
    stop_rules = load_stoplist(stoplist_path)
    syllables = load_syllables(syllables_path)
    overrides = load_overrides(overrides_path)

    base_rows = load_base_rows(lock.base_db)
    project_rows = load_tsv_sources(lock)
    project_by_word: dict[str, SourceRow] = {}
    for pr in project_rows:
        norm = normalize_word(pr.word)
        if not norm:
            continue
        old = project_by_word.get(norm)
        if old is None or pr.weight > old.weight:
            project_by_word[norm] = pr

    result: dict[tuple[str, str], int] = {}

    # 单字：严格按一级 3500 字及参考读音生成，参考读音按表内顺序。
    single_raw = collections.defaultdict(int)
    for br in base_rows:
        if len(br.value) != 1 or br.value not in level1:
            continue
        key = _normalize_key(br.key)
        if key in level1[br.value]:
            single_raw[(br.value, key)] = max(single_raw[(br.value, key)], br.weight)
    for ch, readings in level1.items():
        z = max(0.0, float(zipf_fn(ch)))
        fallback = 100_000 + int(z * 50_000)
        for reading in readings:
            raw_w = single_raw.get((ch, reading), 0)
            # 单字已严格收敛到一级字表，保留既有一级字频率以维持单字/词组排序稳定；
            # 缺失读音才用 wordfreq zipf 兜底。
            w = raw_w if raw_w > 0 else fallback
            result[(reading, ch)] = max(result.get((reading, ch), 0), w)

    # 多字：项目 TSV 优先并保护，其余基础库按词频与读音校验筛选。
    base_by_word: dict[str, list[Row]] = collections.defaultdict(list)
    for br in base_rows:
        if len(br.value) <= 1:
            continue
        norm = normalize_word(br.value)
        if not norm:
            continue
        base_by_word[norm].append(br)

    for word, prs in list(base_by_word.items()):
        if word in project_by_word:
            continue
        if is_stopped(word, stop_rules):
            continue
        if len(word) > 8:
            continue
        z = max(0.0, float(zipf_fn(word)))
        weighted_by_key: dict[str, int] = {}
        for br in prs:
            key = pinyin_key_for(word, br.key, None, overrides, syllables)
            if key:
                # rime-frost 中 weight=0 表示有词条但无统计排序，按最低有效权重 1 保留，
                # 不能走「缺失基础词」分支被 wordfreq 抬到核心层。
                weighted_by_key[key] = max(weighted_by_key.get(key, 0), max(1, br.weight))
        for key, base_w in weighted_by_key.items():
            w = calibrate_weight(word, z, 0, len(word), base_weight=base_w)
            if w == 0 and base_w >= 5000:
                w = 1_000
            if w == 0:
                continue
            result[(key, word)] = max(result.get((key, word), 0), w)

    for word, pr in project_by_word.items():
        if len(word) < 2:
            continue
        key = pinyin_key_for(word, None, pr.pinyin, overrides, syllables)
        if not key:
            continue
        z = max(0.0, float(zipf_fn(word)))
        base_best = max((r.weight for r in base_by_word.get(word, [])), default=0)
        w = calibrate_weight(
            word, z, pr.weight * PROJECT_WEIGHT_SCALE, len(word), base_weight=base_best
        )
        if w == 0:
            continue
        result[(key, word)] = max(result.get((key, word), 0), w)

    rows = [Row(key, _jp_of(key), word, weight) for (key, word), weight in result.items()]
    rows.sort(key=lambda r: (r.value, r.key))
    return rows


def guard_output_path(base_db: Path, out_db: Path) -> None:
    if Path(base_db).resolve() == Path(out_db).resolve():
        raise ValueError("输出路径不能等于基线源路径（禁止自吞重建）")


def _read_quick_parases(base_db: Path) -> list[tuple[str, str, int]]:
    tempdir = None
    db_path = Path(base_db)
    if db_path.suffix == ".gz":
        tempdir = tempfile.TemporaryDirectory()
        unpacked = Path(tempdir.name) / "base.db"
        with gzip.open(db_path, "rb") as src, open(unpacked, "wb") as dst:
            while True:
                chunk = src.read(1 << 20)
                if not chunk:
                    break
                dst.write(chunk)
        db_path = unpacked
    try:
        con = sqlite3.connect(str(db_path))
        try:
            return list(con.execute("SELECT key, value, weight FROM quick_parases"))
        finally:
            con.close()
    finally:
        if tempdir is not None:
            tempdir.cleanup()


def _table_for(key: str, value: str) -> tuple[str, str, str]:
    n = len(value)
    first = key[0] if key and "a" <= key[0] <= "z" else "x"
    if n == 1:
        suffix = f"1_{first}"
    elif n <= 7:
        suffix = f"{n}_{first}"
    else:
        suffix = f"others_{first}"
    return f"tbl_{suffix}", suffix, first


def write_full_db(
    rows: Sequence[Row],
    quick_parases: Sequence[tuple[str, str, int]],
    out_path: Path,
    data_revision: str,
) -> None:
    out_path = Path(out_path)
    if out_path.exists():
        out_path.unlink()
    con = sqlite3.connect(str(out_path))
    try:
        con.execute("CREATE TABLE metadata(name TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
        con.execute("""CREATE TABLE quick_parases (
                "key" TEXT NOT NULL,
                "value" TEXT NOT NULL,
                "weight" INTEGER NOT NULL DEFAULT 0,
                UNIQUE("key", "value")
            )""")
        con.executemany("INSERT INTO metadata VALUES (?,?)", [
            ("data_revision", data_revision), ("format_version", "1"),
        ])
        con.executemany("INSERT INTO quick_parases VALUES (?,?,?)", list(quick_parases))
        grouped: dict[str, list[Row]] = collections.defaultdict(list)
        suffixes: dict[str, tuple[str, str]] = {}
        for r in rows:
            table, suffix, first = _table_for(r.key, r.value)
            grouped[table].append(r)
            suffixes[table] = (suffix, first)
        for table in sorted(grouped):
            suffix, _first = suffixes[table]
            con.execute(
                f'CREATE TABLE "{table}" ("key" text, "jp" text, "value" text, "weight" integer default 0)'
            )
            con.execute(f'CREATE INDEX "idx_key_{suffix}" ON "{table}"(key)')
            con.execute(f'CREATE INDEX "idx_jp_{suffix}" ON "{table}"(jp)')
            con.executemany(
                f'INSERT INTO "{table}" VALUES (?,?,?,?)',
                sorted(grouped[table], key=lambda r: (r.key, r.value, -r.weight)),
            )
        con.commit()
        con.execute("VACUUM")
        con.execute("ANALYZE")
        check = con.execute("PRAGMA integrity_check").fetchone()[0]
        if check != "ok":
            raise RuntimeError(f"full.db integrity_check 失败：{check}")
    finally:
        con.close()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lock", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--stoplist", required=True)
    ap.add_argument("--syllables", required=True)
    ap.add_argument("--overrides", required=True)
    ap.add_argument("--out-db", required=True)
    ap.add_argument("--revision", default="2.2.0")
    args = ap.parse_args()
    lock = load_source_lock(Path(args.lock))
    out_db = Path(args.out_db)
    try:
        guard_output_path(lock.base_db, out_db)
    except ValueError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    rows = build_clean_rows(
        lock, Path(args.level1), Path(args.stoplist), Path(args.syllables),
        Path(args.overrides),
    )
    quick = _read_quick_parases(lock.base_db)
    write_full_db(rows, quick, out_db, args.revision)
    single = sum(1 for r in rows if len(r.value) == 1)
    print(f"clean full.db: {len(rows)} rows (single={single}, multi={len(rows)-single}) -> {out_db}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())