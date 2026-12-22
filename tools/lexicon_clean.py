#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""词库清洗纯函数：源清单、规范化、一级字表、停用词、音节表。"""

from __future__ import annotations

import collections
import gzip
import hashlib
import json
import re
import sqlite3
import tempfile
import unicodedata
from pathlib import Path
from typing import Iterable, Sequence

try:
    from opencc import OpenCC
except Exception:  # pragma: no cover
    OpenCC = None

Row = collections.namedtuple("Row", "key jp value weight")
SourceRow = collections.namedtuple("SourceRow", "word pinyin weight category source_id")
TsvSource = collections.namedtuple("TsvSource", "id path license")
SourceLock = collections.namedtuple("SourceLock", "base_db tsv_sources wordfreq_lang")

HAN_BASIC = re.compile(r"^[\u4e00-\u9fff]+$")
_cc = None


def _opencc():
    global _cc
    if _cc is None:
        if OpenCC is None:
            raise RuntimeError("缺少 opencc-python-reimplemented，请先安装")
        _cc = OpenCC("t2s")
    return _cc


def _resolve(root: Path, raw: str) -> Path:
    p = Path(raw)
    return p if p.is_absolute() else root / p


def load_source_lock(path: Path) -> SourceLock:
    path = Path(path).resolve()
    root = path.parents[2]
    data = json.loads(path.read_text(encoding="utf-8"))
    base = data["base"]
    base_path = _resolve(root, base["path"])
    if not base_path.exists():
        raise ValueError(f"基线源不存在：{base_path}")
    actual = hashlib.sha256(base_path.read_bytes()).hexdigest()
    expected = base.get("sha256", "")
    if actual != expected:
        raise ValueError(f"基线源 sha256 不匹配：{actual} != {expected}")
    sources = []
    for item in data.get("tsv_sources", []):
        sp = _resolve(root, item["path"])
        if not sp.exists():
            raise ValueError(f"TSV 词源不存在：{sp}")
        sources.append(TsvSource(item["id"], sp, item.get("license", "")))
    return SourceLock(base_path, tuple(sources), data.get("wordfreq_lang", "zh"))


def load_level1(path: Path) -> dict[str, tuple[str, ...]]:
    out: dict[str, tuple[str, ...]] = {}
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            ch = parts[1].strip()
            if not ch:
                continue
            raw = parts[2].strip().replace("、", " ").replace(",", " ")
            readings = []
            for token in raw.split():
                t = strip_tone(token)
                if t and t not in readings:
                    readings.append(t)
            out[ch[0]] = tuple(readings)
    return out


def strip_tone(s: str) -> str:
    out = []
    for ch in s:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        d = unicodedata.normalize("NFD", ch)
        out.append("".join(x for x in d if unicodedata.category(x) != "Mn"))
    return "".join(out).strip().lower()


def load_stoplist(path: Path) -> tuple[re.Pattern[str], ...]:
    rules: list[re.Pattern[str]] = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if not parts[0]:
                continue
            rules.append(re.compile(parts[0]))
    return tuple(rules)


def is_stopped(word: str, rules: Sequence[re.Pattern[str]]) -> bool:
    return any(r.search(word) for r in rules)


def normalize_word(raw: str) -> str | None:
    if not raw:
        return None
    raw = raw.strip()
    if not raw or not HAN_BASIC.match(raw):
        return None
    # 繁体异体或 OpenCC 会改写的字形直接丢弃；只保留简体规范条目。
    if _opencc().convert(raw) != raw:
        return None
    return raw


def load_syllables(path: Path) -> frozenset[str]:
    with open(path, encoding="utf-8") as fh:
        return frozenset(line.strip() for line in fh if line.strip() and not line.startswith("#"))


def _iter_sqlite_rows(db_path: Path) -> Iterable[Row]:
    con = sqlite3.connect(str(db_path))
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )]
        for table in tables:
            q = '"' + table.replace('"', '""') + '"'
            for key, jp, value, weight in con.execute(
                f"SELECT key, jp, value, weight FROM {q}"
            ):
                yield Row(key or "", jp or "", value or "", int(weight or 0))
    finally:
        con.close()


def load_base_rows(path: Path) -> list[Row]:
    path = Path(path)
    if path.suffix == ".gz":
        with tempfile.TemporaryDirectory() as td:
            unpacked = Path(td) / "base.db"
            with gzip.open(path, "rb") as src, open(unpacked, "wb") as dst:
                while True:
                    chunk = src.read(1 << 20)
                    if not chunk:
                        break
                    dst.write(chunk)
            return list(_iter_sqlite_rows(unpacked))
    return list(_iter_sqlite_rows(path))


def _split_pinyin(raw: str) -> str:
    raw = raw.strip()
    if not raw:
        return ""
    tokens = re.split(r"[\s']+", raw)
    return "'".join(strip_tone(t) for t in tokens if t)


def load_tsv_sources(lock: SourceLock) -> list[SourceRow]:
    rows: list[SourceRow] = []
    for src in lock.tsv_sources:
        with open(src.path, encoding="utf-8") as fh:
            for line in fh:
                line = line.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                if len(parts) < 3:
                    continue
                word = parts[0].strip()
                pinyin = _split_pinyin(parts[1])
                weight_raw = parts[2].strip()
                if not word or not pinyin:
                    continue
                try:
                    weight = int(weight_raw)
                except ValueError:
                    continue
                category = parts[3].strip() if len(parts) > 3 else ""
                rows.append(SourceRow(word, pinyin, weight, category, src.id))
    return rows