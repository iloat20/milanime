#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
离线把 msime-pinyin.db 编译成一个只读、可 mmap、零拷贝的紧凑前缀索引（IDXM v1）。

用途
----
替代引擎热路径里每键走 SQLite 同步查询的全拼精确匹配、简拼(jp)匹配与首字母/前缀匹配。
本脚本完全离线、可复现；不改动原词典数据库与许可证。

索引格式（小端，便于 Rust 侧直接 mmap，热路径零拷贝）
------------------------------------------------------
Header（80 字节）:
  magic        4  b"IDXM"
  version      u32 = 1
  row_count    u32
  exact_count  u32
  jp_count     u32
  reserved     u32
  随后 6 个段表项，每项 (off u32, size u32)，顺序固定:
    key_blob, jp_blob, val_blob, exact_arr, jp_arr, rows_arr

字符串 blob：key 全拼 / jp 简拼 / value 汉字词，UTF-8 拼接。
行记录 row（固定 20 字节）:
  value_off u32, value_len u16, jp_off u32, jp_len u16, weight i32
精确索引 exact[]（按 key 字典序升序，便于二分）:
  key_off u32, key_len u16, row u32
简拼索引 jp[]（按 jp 字典序升序）:
  jp_off u32, jp_len u16, row u32

查询语义保持与 SQLite 原口径一致：
  * 精确全拼：key 完全相等，行按 weight 降序（同权重按 value 升序，稳定可复现）。
  * 简拼：jp 完全相等。
  * 首字母/前缀：Rust 侧在 exact/jp 有序数组上做前缀范围扫描；本脚本只保证数组有序。

注意：本脚本只覆盖内置 pinyin.db 行；用户自造词、个人调频、学习短语仍由引擎现有
内存/日志路径处理，索引缺失或加载失败时引擎必须自动回退旧 SQLite 后端（见 rust/PERF_HISTORY.md 与 BENCHMARK.md）。
"""

from __future__ import annotations

import argparse
import os
import random
import sqlite3
import struct
import sys
import time
from dataclasses import dataclass

MAGIC = b"IDXM"
VERSION = 1
HEADER_SIZE = 80
HEADER_FMT = struct.Struct("<4sIIIII")
SECTION_NAMES = ("key_blob", "jp_blob", "val_blob", "exact_arr", "jp_arr", "rows_arr")
# 行记录 22B：key_off u32, key_len u16, value_off u32, value_len u16, jp_off u32, jp_len u16, weight i32
ROW_STRUCT = struct.Struct("<IHIHIH i")
ENTRY_STRUCT = struct.Struct("<IHI")


@dataclass
class Row:
    key: str
    jp: str
    value: str
    weight: int


def _load_rows(db_path: str) -> list[Row]:
    con = sqlite3.connect(db_path)
    con.row_factory = sqlite3.Row
    tabs = [
        r[0]
        for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )
    ]
    rows: list[Row] = []
    for t in tabs:
        for k, j, v, w in con.execute(
            f'SELECT "key","jp","value","weight" FROM "{t}"'
        ):
            if not k or not v:
                continue
            rows.append(Row(k, j or "", v, int(w or 0)))
    con.close()
    return rows


def _pack_blob(blob: bytearray, text: str) -> tuple[int, int]:
    off = len(blob)
    data = text.encode("utf-8")
    blob.extend(data)
    return off, len(data)


def _encode(rows: list[Row]) -> dict:
    key_blob = bytearray()
    jp_blob = bytearray()
    val_blob = bytearray()
    row_records: list[bytes] = []
    exact_index: list[tuple[int, int, int]] = []
    jp_index: list[tuple[int, int, int]] = []

    for i, r in enumerate(rows):
        k_off, k_len = _pack_blob(key_blob, r.key)
        v_off, v_len = _pack_blob(val_blob, r.value)
        j_off, j_len = _pack_blob(jp_blob, r.jp)
        row_records.append(ROW_STRUCT.pack(k_off, k_len, v_off, v_len, j_off, j_len, r.weight))
        exact_index.append((k_off, k_len, i))
        if r.jp:
            jp_index.append((j_off, j_len, i))

    jp_index.sort(key=lambda x: rows[x[2]].jp)

    sections = {
        "key_blob": bytes(key_blob),
        "jp_blob": bytes(jp_blob),
        "val_blob": bytes(val_blob),
    }
    return {
        "rows": rows,
        "row_records": row_records,
        "exact_index": exact_index,
        "jp_index": jp_index,
        "sections": sections,
    }


def build(db_path: str, out_path: str) -> dict:
    t0 = time.time()
    rows = _load_rows(db_path)
    # 稳定排序：同 key 内 weight 降序，其次 value 升序，保证结果可复现。
    rows.sort(key=lambda r: (r.key, -r.weight, r.value))
    enc = _encode(rows)

    buf = bytearray(HEADER_SIZE)
    sec_off: dict[str, int] = {}
    sec_size: dict[str, int] = {}

    for name in SECTION_NAMES:
        if name in enc["sections"]:
            sec_off[name] = len(buf)
            payload = enc["sections"][name]
            sec_size[name] = len(payload)
            buf.extend(payload)

    # exact_arr
    sec_off["exact_arr"] = len(buf)
    for off, ln, row in enc["exact_index"]:
        buf.extend(ENTRY_STRUCT.pack(off, ln, row))
    sec_size["exact_arr"] = len(enc["exact_index"]) * ENTRY_STRUCT.size

    # jp_arr
    sec_off["jp_arr"] = len(buf)
    for off, ln, row in enc["jp_index"]:
        buf.extend(ENTRY_STRUCT.pack(off, ln, row))
    sec_size["jp_arr"] = len(enc["jp_index"]) * ENTRY_STRUCT.size

    # rows_arr
    sec_off["rows_arr"] = len(buf)
    for rec in enc["row_records"]:
        buf.extend(rec)
    sec_size["rows_arr"] = len(enc["row_records"]) * ROW_STRUCT.size

    HEADER_FMT.pack_into(
        buf, 0, MAGIC, VERSION, len(rows), len(enc["exact_index"]), len(enc["jp_index"]), 0
    )
    p = HEADER_FMT.size
    for name in SECTION_NAMES:
        struct.pack_into("<II", buf, p, sec_off[name], sec_size[name])
        p += 8

    with open(out_path, "wb") as f:
        f.write(buf)

    return {
        "rows": len(rows),
        "exact": len(enc["exact_index"]),
        "jp": len(enc["jp_index"]),
        "size_bytes": len(buf),
        "build_seconds": round(time.time() - t0, 3),
        "sections": {k: sec_size[k] for k in SECTION_NAMES},
    }


def _read_index(path: str) -> dict:
    raw = open(path, "rb").read()
    magic, version, n_rows, n_exact, n_jp, _ = HEADER_FMT.unpack_from(raw, 0)
    assert magic == MAGIC, "bad magic"
    assert version == VERSION
    sections = {}
    p = HEADER_FMT.size
    for name in SECTION_NAMES:
        off, size = struct.unpack_from("<II", raw, p)
        sections[name] = (off, size)
        p += 8
    return {"raw": raw, "n_rows": n_rows, "n_exact": n_exact, "n_jp": n_jp, "sections": sections}


def _slice(raw: bytes, sec: tuple[int, int]) -> bytes:
    off, size = sec
    return raw[off : off + size]


def _blob_at(blob: bytes, off: int, ln: int) -> str:
    return blob[off : off + ln].decode("utf-8")


def verify(db_path: str, idx_path: str, sample: int) -> dict:
    idx = _read_index(idx_path)
    raw = idx["raw"]
    sec = idx["sections"]
    key_blob = _slice(raw, sec["key_blob"])
    val_blob = _slice(raw, sec["val_blob"])
    jp_blob = _slice(raw, sec["jp_blob"])

    # 切片只拷贝一次；若放在列表推导里每次重复复制 7 MB 数组会退化为 O(n²)。
    exact_arr = _slice(raw, sec["exact_arr"])
    exact = [
        ENTRY_STRUCT.unpack_from(exact_arr, i * ENTRY_STRUCT.size)
        for i in range(idx["n_exact"])
    ]
    rows_arr = _slice(raw, sec["rows_arr"])

    def row_value(row: int) -> tuple[str, str, int]:
        k_off, k_ln, v_off, v_ln, j_off, j_ln, w = ROW_STRUCT.unpack_from(
            rows_arr, row * ROW_STRUCT.size
        )
        return (
            _blob_at(key_blob, k_off, k_ln),
            _blob_at(val_blob, v_off, v_ln),
            w,
        )

    # exact 段二分取给定 key 的所有行（同 key 在数组内相邻）。
    def exact_lookup(key: str) -> list[tuple[str, str, int]]:
        lo, hi = 0, len(exact)
        while lo < hi:
            mid = (lo + hi) // 2
            k = _blob_at(key_blob, exact[mid][0], exact[mid][1])
            if k < key:
                lo = mid + 1
            else:
                hi = mid
        out: list[tuple[str, str, int]] = []
        i = lo
        while i < len(exact):
            k = _blob_at(key_blob, exact[i][0], exact[i][1])
            if k != key:
                break
            out.append(row_value(exact[i][2]))
            i += 1
        return out

    # SQLite 侧基准。
    db_rows = _load_rows(db_path)
    by_key: dict[str, list[tuple[str, int]]] = {}
    for r in db_rows:
        by_key.setdefault(r.key, []).append((r.value, r.weight))
    for lst in by_key.values():
        lst.sort(key=lambda x: (-x[1], x[0]))

    random.seed(20260719)
    keys = random.sample(list(by_key.keys()), min(sample, len(by_key)))
    checked = 0
    mismatches = 0
    for k in keys:
        expected = [(v, w) for v, w in by_key[k]]
        got = [(v, w) for _k, v, w in exact_lookup(k)]
        got.sort(key=lambda x: (-x[1], x[0]))
        if got != expected:
            mismatches += 1
        checked += 1
    return {"checked": checked, "mismatches": mismatches}


def main() -> int:
    ap = argparse.ArgumentParser(description="Build compact IDXM prefix index from msime-pinyin.db")
    ap.add_argument("db", help="input msime-pinyin.db")
    ap.add_argument("out", help="output *.idx")
    ap.add_argument("--verify-sample", type=int, default=2000, help="agreement sample size")
    args = ap.parse_args()

    stats = build(args.db, args.out)
    db_size = os.path.getsize(args.db)
    print(
        f"rows={stats['rows']} exact={stats['exact']} jp={stats['jp']} "
        f"idx={stats['size_bytes']/1e6:.2f}MB db={db_size/1e6:.2f}MB "
        f"ratio={stats['size_bytes']/db_size:.2f} build={stats['build_seconds']}s"
    )
    for name, size in stats["sections"].items():
        print(f"  {name:10s} {size/1e6:6.2f}MB")
    if args.verify_sample > 0:
        v = verify(args.db, args.out, args.verify_sample)
        print(f"verify checked={v['checked']} mismatches={v['mismatches']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
