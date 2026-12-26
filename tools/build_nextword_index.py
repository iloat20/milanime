#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从完整拼音词典离线构建下一词搭配索引（NWX1）。

用法:
  python3 tools/build_nextword_index.py <full.db> <out.bin> [--collocations <tsv>]

格式（小端）:
  Header 64B: magic b"NWX1", version u32=1, entry_count u32, prev_count u32,
              reserved u32, pad u32, 5 个 (off u32, size u32) 段表:
              prev_blob, next_blob, pinyin_blob, entries, prev_index
  Entry 22B: prev_off u32, prev_len u16, next_off u32, next_len u16,
             pinyin_off u32, pinyin_len u16, score i32
  PrevIndex 10B: prev_off u32, prev_len u16, start u32
"""
from __future__ import annotations

import argparse
import collections
import os
import sqlite3
import struct
import sys
from pathlib import Path
from typing import NamedTuple

MAGIC = b"NWX1"
VERSION = 1
HEADER_SIZE = 64
ENTRY_SIZE = 22
PREV_ENTRY_SIZE = 10
TOP_PER_PREV = 192
# rime-frost 的长词词频量级低于旧 msime 基线（4~8 字词常见 10~500），
# 门槛从 500 调整为 50，既保留足够搭配覆盖，又由 TOP_PER_PREV 限制每前词候选数。
MIN_SCORE = 50
# v0.9.194：合并上下文表时，保留既有词库搭配与手写搭配的排序优先级（加分高于上下文表上限 1,000,000），
# 避免低阈值语料表（如 count=1 的 654,500 分）把「会议→纪要/记录」等既有联想挤出旧 16 条窗口。
BASE_PRIORITY_BOOST = 2_000_000
# 手写搭配表只用 pin 表示少量明确置顶；普通搭配分由右词在完整词库中的权重自动给出。
PINNED_SCORE = 400_000
# 「补充搭配」用于已有联想的前词：以最低有效分追加，保持原有搭配顺序不被打乱。
SUPPLEMENT_SCORE = 50
RIGHT_MIN_LEN = 2
RIGHT_MAX_LEN = 4
BAD_START = set("的了着过地得之型式性化")
BAD_END = set("的了着过地得之里们型式性化")

HEADER_STRUCT = struct.Struct("<4sIIIII")
SECTION_STRUCT = struct.Struct("<II")
ENTRY_STRUCT = struct.Struct("<IHIHIH i")
PREV_STRUCT = struct.Struct("<IHI")


class Entry(NamedTuple):
    prev: str
    next: str
    pinyin: str
    score: int


def _is_han(text: str) -> bool:
    return bool(text) and all("\u4e00" <= ch <= "\u9fff" for ch in text)


def _pairs_ok(prev: str, nxt: str) -> bool:
    if not _is_han(prev) or len(prev) < 2:
        return False
    if not _is_han(nxt) or not (RIGHT_MIN_LEN <= len(nxt) <= RIGHT_MAX_LEN):
        return False
    if nxt[0] in BAD_START or nxt[-1] in BAD_END:
        return False
    return True


def _load_rows(db_path: str) -> list[tuple[str, str, int]]:
    con = sqlite3.connect(db_path)
    tables = [
        r[0]
        for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )
    ]
    rows: list[tuple[str, str, int]] = []
    for table in tables:
        for key, value, weight in con.execute(
            f'SELECT "key", "value", "weight" FROM "{table}"'
        ):
            if not key or not value:
                continue
            rows.append((str(key), str(value), int(weight or 0)))
    con.close()
    return rows


def _normalize_pinyin(raw: str) -> str:
    return "'".join(part for part in raw.replace("'", " ").split() if part)


def build_entries(db_path: str, collocations_path: str | None, contexts_path: str | list[str] | None = None) -> list[Entry]:
    rows = _load_rows(db_path)
    row_weights: dict[str, int] = {}
    for _, value, weight in rows:
        if weight > row_weights.get(value, 0):
            row_weights[value] = weight
    words = set(row_weights)
    best: dict[tuple[str, str], Entry] = {}

    for key, value, weight in rows:
        length = len(value)
        if not (4 <= length <= 8) or not _is_han(value):
            continue
        segments = key.split("'")
        if len(segments) != length:
            continue
        for k in range(2, length - 1):
            prev, nxt = value[:k], value[k:]
            if not _pairs_ok(prev, nxt):
                continue
            if prev not in words or nxt not in words:
                continue
            pinyin = "'".join(segments[k:])
            if not pinyin:
                continue
            pair = (prev, nxt)
            old = best.get(pair)
            if old is None or weight > old.score:
                best[pair] = Entry(prev, nxt, pinyin, weight)

    if collocations_path:
        manual: dict[tuple[str, str], Entry] = {}
        for lineno, line in enumerate(Path(collocations_path).read_text(encoding="utf-8").splitlines(), 1):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) < 4:
                raise ValueError(f"搭配表列数不足（{collocations_path}:{lineno}）: {line!r}")
            prev = cols[0].strip()
            nxt = cols[1].strip()
            raw_pinyin = cols[2].strip()
            category = cols[3].strip()
            priority = cols[4].strip().lower() if len(cols) > 4 else ""
            if priority not in ("", "pin"):
                raise ValueError(f"未知 priority {priority!r}（{collocations_path}:{lineno}）")
            if not category:
                raise ValueError(f"搭配表类别为空（{collocations_path}:{lineno}）")
            if not _pairs_ok(prev, nxt):
                continue
            pinyin = _normalize_pinyin(raw_pinyin)
            if not pinyin:
                continue
            if priority == "pin":
                score = PINNED_SCORE
            elif category == "补充搭配":
                score = SUPPLEMENT_SCORE
            else:
                score = max(MIN_SCORE, row_weights.get(nxt, 0))
            pair = (prev, nxt)
            old = manual.get(pair)
            if old is None or priority == "pin" or score > old.score:
                manual[pair] = Entry(prev, nxt, pinyin, score)
        # 手写搭配覆盖词典自动切出的同一搭配；普通项按右词权重定分，pin 仅用于少量置顶。
        best.update(manual)

    # 先固化「无上下文表」的既有搭配集：合并上下文表后仍保持这些条目的相对顺序与优先权。
    base_entries = dict(best)

    # v0.9.191：语料统计的上下文同音词表（前文后缀 -> 同音候选词），与手写搭配同样并入 NWX1；
    # 运行时只用于在已有候选池内重排，不新增候选。分值由离线构建器计算（高置信上下文优先）。
    context_paths: list[str] = []
    if isinstance(contexts_path, str):
        context_paths = [contexts_path]
    elif contexts_path:
        context_paths = list(contexts_path)
    for ctx_path in context_paths:
        context_added = 0
        with open(ctx_path, encoding="utf-8") as fh:
            for lineno, line in enumerate(fh, 1):
                line = line.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                cols = line.split("\t")
                if len(cols) < 4:
                    raise ValueError(f"上下文表列数不足（{ctx_path}:{lineno}）: {line!r}")
                prev = cols[0].strip()
                nxt = cols[1].strip()
                pinyin = _normalize_pinyin(cols[2].strip())
                try:
                    score = int(cols[3])
                except ValueError as exc:
                    raise ValueError(f"上下文表分值非法（{ctx_path}:{lineno}）: {line!r}") from exc
                # 上下文表条目来自语料统计，目标词可能是「过渡/地域/之后」等以虚词素开头的合法词；
                # v0.9.195：允许单字前词（的/和/少/兼 等，由高置信 v14 表提供）进入 NWX1，
                # 仍限制前词与目标词为纯汉字、目标词 2–4 字。
                if not pinyin or not _is_han(prev) or len(prev) < 1 or not _is_han(nxt) or not (RIGHT_MIN_LEN <= len(nxt) <= RIGHT_MAX_LEN):
                    continue
                pair = (prev, nxt)
                old = best.get(pair)
                if old is None or score > old.score:
                    best[pair] = Entry(prev, nxt, pinyin, score)
                    context_added += 1
        print(f"contexts merged from {ctx_path}: {context_added}")

    # 既有词库/手写搭配保持最高优先级；上下文表只在原有排序之后补充长尾证据。
    if context_paths:
        for pair, e in base_entries.items():
            best[pair] = Entry(e.prev, e.next, e.pinyin, e.score + BASE_PRIORITY_BOOST)

    grouped: dict[str, list[Entry]] = collections.defaultdict(list)
    for entry in best.values():
        grouped[entry.prev].append(entry)

    result: list[Entry] = []
    for prev in sorted(grouped, key=lambda s: s.encode("utf-8")):
        items = [
            e for e in sorted(grouped[prev], key=lambda e: (-e.score, e.next))
            if e.score >= MIN_SCORE
        ][:TOP_PER_PREV]
        result.extend(items)
    return result


def write_index(entries: list[Entry], out_path: str) -> None:
    ordered = sorted(entries, key=lambda e: (e.prev.encode("utf-8"), -e.score, e.next))
    prev_blob = bytearray()
    next_blob = bytearray()
    pinyin_blob = bytearray()
    pools: dict[int, dict[str, tuple[int, int]]] = {
        id(prev_blob): {}, id(next_blob): {}, id(pinyin_blob): {},
    }

    def put(blob: bytearray, text: str) -> tuple[int, int]:
        pool = pools[id(blob)]
        hit = pool.get(text)
        if hit is not None:
            return hit
        off = len(blob)
        data = text.encode("utf-8")
        blob.extend(data)
        pool[text] = (off, len(data))
        return off, len(data)

    entry_records = bytearray()
    prev_index = bytearray()
    prev_counts: list[tuple[str, int, int]] = []
    i = 0
    while i < len(ordered):
        prev = ordered[i].prev
        start = i
        j = i
        while j < len(ordered) and ordered[j].prev == prev:
            e = ordered[j]
            po, pl = put(prev_blob, e.prev)
            no, nl = put(next_blob, e.next)
            yo, yl = put(pinyin_blob, e.pinyin)
            entry_records.extend(ENTRY_STRUCT.pack(po, pl, no, nl, yo, yl, e.score))
            j += 1
        prev_counts.append((prev, start, j - start))
        i = j

    for prev, start, _ in prev_counts:
        po, pl = put(prev_blob, prev)
        prev_index.extend(PREV_STRUCT.pack(po, pl, start))

    sections = [
        bytes(prev_blob),
        bytes(next_blob),
        bytes(pinyin_blob),
        bytes(entry_records),
        bytes(prev_index),
    ]
    offset = HEADER_SIZE
    table = bytearray()
    for section in sections:
        table.extend(SECTION_STRUCT.pack(offset, len(section)))
        offset += len(section)

    header = HEADER_STRUCT.pack(
        MAGIC, VERSION, len(ordered), len(prev_counts), 0, 0
    ) + bytes(table)
    assert len(header) == HEADER_SIZE
    out = Path(out_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix(out.suffix + ".tmp")
    tmp.write_bytes(header + b"".join(sections))
    os.replace(tmp, out)


def _read_sections(data: bytes) -> tuple[int, int, list[tuple[int, int]]]:
    if len(data) < HEADER_SIZE or data[:4] != MAGIC:
        raise ValueError("bad NWX1 header")
    magic, version, entry_count, prev_count, _, _ = HEADER_STRUCT.unpack_from(data, 0)
    if magic != MAGIC or version != VERSION:
        raise ValueError("unsupported NWX1 version")
    sections = []
    p = 24
    for _ in range(5):
        off, size = SECTION_STRUCT.unpack_from(data, p)
        if off + size > len(data):
            raise ValueError("section out of bounds")
        sections.append((off, size))
        p += SECTION_STRUCT.size
    return entry_count, prev_count, sections


def lookup(path: str, prev_word: str) -> list[tuple[str, str, int]]:
    data = Path(path).read_bytes()
    entry_count, prev_count, sections = _read_sections(data)
    prev_base = sections[0][0]
    next_base = sections[1][0]
    pinyin_base = sections[2][0]
    entries_base = sections[3][0]
    index_base = sections[4][0]
    if sections[3][1] != entry_count * ENTRY_SIZE or sections[4][1] != prev_count * PREV_ENTRY_SIZE:
        raise ValueError("bad section sizes")

    target = prev_word.encode("utf-8")
    lo, hi = 0, prev_count
    found = None
    while lo < hi:
        mid = (lo + hi) // 2
        po, pl, start = PREV_STRUCT.unpack_from(data, index_base + mid * PREV_ENTRY_SIZE)
        key = data[prev_base + po: prev_base + po + pl]
        if key == target:
            if mid + 1 < prev_count:
                _, _, end = PREV_STRUCT.unpack_from(
                    data, index_base + (mid + 1) * PREV_ENTRY_SIZE
                )
            else:
                end = entry_count
            found = (start, end)
            break
        if key < target:
            lo = mid + 1
        else:
            hi = mid
    if found is None:
        return []

    result = []
    for i in range(found[0], found[1]):
        po, pl, no, nl, yo, yl, score = ENTRY_STRUCT.unpack_from(
            data, entries_base + i * ENTRY_SIZE
        )
        result.append((
            data[next_base + no: next_base + no + nl].decode("utf-8"),
            data[pinyin_base + yo: pinyin_base + yo + yl].decode("utf-8"),
            score,
        ))
    return result


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("db")
    ap.add_argument("out")
    ap.add_argument("--collocations", default=None)
    ap.add_argument("--contexts", action="append", default=[])
    args = ap.parse_args(argv)
    entries = build_entries(args.db, args.collocations, args.contexts)
    write_index(entries, args.out)
    prev_count = len({e.prev for e in entries})
    print(f"NWX1 entries={len(entries)} prev={prev_count} bytes={Path(args.out).stat().st_size}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))