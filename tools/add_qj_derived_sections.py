#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""为已有青简 `.qj` 追加离线派生索引段（JPIX / NSIX / HANS），并可选更新 META version。

新建词库直接由 `build_qj_index.py` 生成这些段；本脚本用于在不重建词库正文的前提下
升级已发布的 `.qj` 资产。未识别的段会原样保留。
"""
from __future__ import annotations

import argparse
import struct
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from build_qj_index import (  # noqa: E402
    QJ_HEADER,
    QJ_KEY_INDEX,
    QJ_SECTION_ENTRY,
    QJ_SLOT,
    build_two_key_hash,
    pack_jp_key,
)

HEADER_SIZE = 32
TABLE_ENTRY = 24


def read_sections(data: bytes):
    magic, version, kind, count, reserved = QJ_HEADER.unpack_from(data, 0)
    if magic != b"QINGJIAN":
        raise SystemExit("不是有效 .qj 文件")
    sections: list[tuple[bytes, bytes]] = []
    for i in range(count):
        tag, _reserved, off, length = QJ_SECTION_ENTRY.unpack_from(data, HEADER_SIZE + i * TABLE_ENTRY)
        sections.append((tag, data[off:off + length]))
    return version, kind, reserved, sections


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("input_qj")
    ap.add_argument("output_qj")
    ap.add_argument("--set-version", default=None)
    args = ap.parse_args()
    src = Path(args.input_qj)
    data = src.read_bytes()
    version, kind, reserved, sections = read_sections(data)
    by_tag = {tag: payload for tag, payload in sections}
    meta = by_tag[b"META"].decode("utf-8")
    if args.set_version:
        lines = []
        replaced = False
        for line in meta.splitlines():
            if line.strip().startswith("version") and "=" in line and not replaced:
                lines.append(f'version = "{args.set_version}"')
                replaced = True
            else:
                lines.append(line)
        if not replaced:
            lines.append(f'version = "{args.set_version}"')
        meta = "\n".join(lines) + "\n"
    keys_blob = by_tag[b"KEYS"]
    indx = by_tag[b"INDX"]
    text = by_tag[b"TEXT"]
    slots = by_tag[b"SLOT"]
    key_count = len(indx) // QJ_KEY_INDEX.size
    sorted_keys: list[str] = []
    single_chars: set[int] = set()
    for i in range(key_count):
        key_start, first_slot, slot_count, key_len, _pad = QJ_KEY_INDEX.unpack_from(indx, i * QJ_KEY_INDEX.size)
        key = keys_blob[key_start:key_start + key_len].decode("utf-8")
        sorted_keys.append(key)
        if " " in key:
            continue
        for s in range(first_slot, first_slot + slot_count):
            text_start, _freq, text_len, _tones = QJ_SLOT.unpack_from(slots, s * QJ_SLOT.size)
            value = text[text_start:text_start + text_len].decode("utf-8")
            if len(value) == 1:
                single_chars.add(ord(value))
    key_count = len(sorted_keys)
    jp_order = sorted(range(key_count), key=lambda i: (pack_jp_key(sorted_keys[i]), i))
    norm_order = sorted(range(key_count), key=lambda i: (sorted_keys[i].replace(" ", "").encode("utf-8"), i))
    # 直接生成三段，避免依赖 grouped 内容（HANS 已从 SLOT/TEXT 读取）。
    def u32_blob(vals):
        return struct.pack(f"<{len(vals)}I", *vals) if vals else b""
    new_sections = [
        (b"META", meta.encode("utf-8")),
        (b"TEXT", text),
        (b"KEYS", keys_blob),
        (b"INDX", indx),
        (b"SLOT", slots),
        (b"JPIX", u32_blob(jp_order)),
        (b"NSIX", u32_blob(norm_order)),
        (b"HANS", u32_blob(sorted(single_chars))),
        (b"H2IX", build_two_key_hash(sorted_keys)),
    ]
    header_size = QJ_HEADER.size
    offset = header_size + len(new_sections) * QJ_SECTION_ENTRY.size
    table = bytearray()
    body = bytearray()
    for tag, payload in new_sections:
        if offset % 8:
            pad = 8 - (offset % 8)
            body.extend(b"\x00" * pad)
            offset += pad
        table.extend(QJ_SECTION_ENTRY.pack(tag, 0, offset, len(payload)))
        body.extend(payload)
        offset += len(payload)
    out = QJ_HEADER.pack(b"QINGJIAN", version, kind, len(new_sections), reserved) + bytes(table) + bytes(body)
    Path(args.output_qj).write_bytes(out)
    print(f"wrote {args.output_qj}: sections={len(new_sections)} bytes={len(out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
