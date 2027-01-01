#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 IDXM v1 运行词典转换为青简 `.qj` Dictionary（version 1）只读零拷贝词库。

容器布局与 https://github.com/qingjian-team/qingjian 的 `qingjian-format` /
`qingjian-dictionary` 一致（小端）：
  Header 32B: magic "QINGJIAN"(8), version u16=1, kind u16=1(Dictionary),
              section_count u32, reserved[16]（byte0 为 flags，本脚本写 0）
  SectionEntry 24B: tag[4], reserved u32, offset u64, length u64（正文 8 字节对齐）
  Sections:
    META  TOML 元数据
    TEXT  词文本 UTF-8 arena
    KEYS  空格分隔规范音节键 arena（严格按字节升序，同键词共用）
    INDX  KeyIndex 16B: key_start u32, first_slot u32, slot_count u32,
          key_len u16, reserved u16
    SLOT  Slot 12B: text_start u32, frequency u32, text_len u16, tones u16
          同键内按 frequency 降序、文本升序，稳定可复现。
    JPIX  可选派生索引：键下标 u32 数组，按「音节首字母压缩码」升序（简拼精确直查）
    NSIX  可选派生索引：键下标 u32 数组，按「去空格规范拼音」升序（统一纠错解码）
    HANS  可选派生索引：词库出现的单字 Unicode 码点 u32 数组，升序去重（单字存在性判断）
    H2IX  可选派生索引（v0.9.279）：2 音节高频键开放寻址哈希段。
          payload = bucket_count u32 + bucket_count × u32（entry_idx+1，0 为空槽）；
          键哈希用 FNV-1a 64（UTF-8 空格音节键）与 Rust qj_index::two_key_hash 一致，线性探测。
本脚本只做离线转换与校验，不改动许可证与词源；旧 IDXM 仅作为输入，不再随 APK 发布。
"""

from __future__ import annotations

import argparse
import json
import math
import struct
import sys
from collections import defaultdict

IDXM_MAGIC = b"IDXM"
IDXM_SECTION_NAMES = ("key_blob", "jp_blob", "val_blob", "exact_arr", "jp_arr", "rows_arr")
IDXM_ENTRY = struct.Struct("<IHI")
IDXM_ROW = struct.Struct("<IHIHIH i")

QJ_MAGIC = b"QINGJIAN"
QJ_VERSION = 1
QJ_KIND_DICTIONARY = 1
QJ_HEADER = struct.Struct("<8sHHI16s")
QJ_SECTION_ENTRY = struct.Struct("<4sIQ Q")
QJ_KEY_INDEX = struct.Struct("<IIIHH")
QJ_SLOT = struct.Struct("<IIHH")
# v0.9.207：slot.frequency 存定点对数概率 q = round(1000 * ln(1 + raw_weight))。
# header reserved[0] bit0 标记编码，读取端据此拒绝旧 raw 词库；版本号与 Rust 阈值表同步。
QJ_FLAG_LOG_WEIGHT = 0x01
LOG_WEIGHT_SCALE = 1000
WEIGHT_ENCODING = "log1p_milli_v1"


def encode_log_weight(raw_weight: int) -> int:
    raw = max(0, int(raw_weight))
    return int(math.floor(math.log1p(raw) * LOG_WEIGHT_SCALE + 0.5))


def read_idxm(path: str):
    with open(path, "rb") as f:
        data = f.read()
    if len(data) < 80 or data[:4] != IDXM_MAGIC:
        raise SystemExit(f"不是有效 IDXM v1 文件: {path}")
    magic, version, row_count, exact_count, _jp_count, _reserved = struct.unpack_from("<4sIIIII", data, 0)
    if version != 1:
        raise SystemExit(f"不支持的 IDXM 版本: {version}")
    sections = {}
    for i, name in enumerate(IDXM_SECTION_NAMES):
        off, size = struct.unpack_from("<II", data, 24 + i * 8)
        if off + size > len(data):
            raise SystemExit(f"IDXM 段 {name} 越界")
        sections[name] = (off, size)
    key_blob = data[sections["key_blob"][0]:sections["key_blob"][0] + sections["key_blob"][1]]
    val_blob = data[sections["val_blob"][0]:sections["val_blob"][0] + sections["val_blob"][1]]
    rows_off = sections["rows_arr"][0]
    exact_off = sections["exact_arr"][0]
    rows = []
    for i in range(exact_count):
        key_off, key_len, row_idx = IDXM_ENTRY.unpack_from(data, exact_off + i * IDXM_ENTRY.size)
        if row_idx >= row_count:
            raise SystemExit(f"IDXM 行下标越界: {row_idx}")
        # 行记录布局：key_off,u16 key_len,value_off,u16 value_len,jp_off,u16 jp_len,i32 weight
        _koff, _klen, voff, vlen, _jpoff, _jplen, weight = IDXM_ROW.unpack_from(
            data, rows_off + row_idx * IDXM_ROW.size
        )
        key = key_blob[key_off:key_off + key_len].decode("utf-8")
        value = val_blob[voff:voff + vlen].decode("utf-8")
        if not key or not value:
            continue
        rows.append((key, value, max(0, int(weight))))
    return rows


def toml_string(text: str) -> str:
    # JSON 字符串与 TOML basic string 在常见元数据字符上兼容；ensure_ascii=False 保留中文。
    return json.dumps(text, ensure_ascii=False)


def pack_jp_key(space_key: str) -> int:
    """与 Rust qj_index::pack_jp_code 完全一致：每个音节首字母 5 bit，最多 12 个音节，左对齐。"""
    packed = 0
    pos = 0
    for syllable in space_key.split(" "):
        if not syllable:
            continue
        byte = ord(syllable[0])
        value = byte - 96 if 97 <= byte <= 122 else 0
        packed |= value << (55 - 5 * pos)
        pos += 1
        if pos >= 12:
            break
    return packed


def derived_sections(sorted_keys: list[str], grouped: dict[str, list[tuple[str, int]]]) -> list[tuple[bytes, bytes]]:
    key_count = len(sorted_keys)
    jp_order = sorted(range(key_count), key=lambda i: (pack_jp_key(sorted_keys[i]), i))
    norm_order = sorted(
        range(key_count),
        key=lambda i: (sorted_keys[i].replace(" ", "").encode("utf-8"), i),
    )
    single_chars = {
        ord(value)
        for space_key, entries in grouped.items()
        if " " not in space_key
        for value, _weight in entries
        if len(value) == 1
    }
    def u32_blob(values) -> bytes:
        return struct.pack(f"<{len(values)}I", *values) if values else b""
    return [
        (b"JPIX", u32_blob(jp_order)),
        (b"NSIX", u32_blob(norm_order)),
        (b"HANS", u32_blob(sorted(single_chars))),
        (b"H2IX", build_two_key_hash(sorted_keys)),
    ]


FNV_OFFSET_64 = 0xCBF29CE484222325
FNV_PRIME_64 = 0x100000001B3


def two_key_hash(key: bytes) -> int:
    h = FNV_OFFSET_64
    for b in key:
        h ^= b
        h = (h * FNV_PRIME_64) & 0xFFFFFFFFFFFFFFFF
    return h


def build_two_key_hash(sorted_keys: list[str]) -> bytes:
    """v0.9.279：恰好 2 个音节的键做开放寻址哈希直查段，替代每次二分。"""
    entries = [i for i, k in enumerate(sorted_keys) if k.count(" ") == 1]
    if not entries:
        return struct.pack("<I", 0)
    buckets = 1
    while buckets < max(2, len(entries) * 3 // 2):
        buckets <<= 1
    mask = buckets - 1
    table = [0] * buckets
    for idx in entries:
        slot = two_key_hash(sorted_keys[idx].encode("utf-8")) & mask
        while table[slot] != 0:
            slot = (slot + 1) & mask
        table[slot] = idx + 1
    return struct.pack(f"<I{buckets}I", buckets, *table)


def build_qj(rows, out_path: str, meta: dict) -> dict:
    # 1) 规范键：把 IDXM 的 `'` 分隔改成 `.qj` 的空格分隔音节键。
    grouped: dict[str, list[tuple[str, int]]] = defaultdict(list)
    for key, value, weight in rows:
        space_key = key.replace("'", " ").strip()
        if not space_key:
            continue
        grouped[space_key].append((value, encode_log_weight(weight)))

    # 2) 键严格升序；同键内词频降序 + 文本升序，保证跨平台可复现。
    sorted_keys = sorted(grouped.keys(), key=lambda s: s.encode("utf-8"))
    text_blob = bytearray()
    keys_blob = bytearray()
    indx = bytearray()
    slot = bytearray()

    # 文本去重可缩小体积，且 `.qj` 允许 slot 指向同一 text arena 区间。
    text_offsets: dict[str, tuple[int, int]] = {}
    first_slot = 0
    for space_key in sorted_keys:
        key_bytes = space_key.encode("utf-8")
        key_start = len(keys_blob)
        keys_blob.extend(key_bytes)
        entries = sorted(grouped[space_key], key=lambda item: (-item[1], item[0]))
        for value, weight in entries:
            cached = text_offsets.get(value)
            if cached is None:
                value_bytes = value.encode("utf-8")
                if len(value_bytes) > 0xFFFF:
                    continue
                text_start = len(text_blob)
                text_blob.extend(value_bytes)
                cached = (text_start, len(value_bytes))
                text_offsets[value] = cached
            text_start, text_len = cached
            if len(text_blob) > 0xFFFFFFFF or len(keys_blob) > 0xFFFFFFFF:
                raise SystemExit("词库超过 `.qj` u32 arena 上限")
            slot.extend(QJ_SLOT.pack(text_start, min(weight, 0xFFFFFFFF), text_len, 0))
        slot_count = len(slot) // QJ_SLOT.size - first_slot
        if slot_count == 0:
            # 理论上不会发生；防御空键，避免 INDX 指向无效范围。
            keys_blob = keys_blob[:key_start]
            continue
        if len(key_bytes) > 0xFFFF:
            raise SystemExit("单键超过 u16 长度上限")
        indx.extend(QJ_KEY_INDEX.pack(
            key_start, first_slot, slot_count, len(key_bytes), 0
        ))
        first_slot += slot_count

    meta = dict(meta)
    meta["entries"] = int(first_slot)
    meta.setdefault("generator", "milanime tools/build_qj_index.py")
    meta["weight_encoding"] = WEIGHT_ENCODING
    meta["weight_scale"] = str(LOG_WEIGHT_SCALE)
    # `entries` 在 qingjian Metadata 中是 u64，必须写成 TOML 整数而不是字符串。
    meta_toml = "".join(
        f"{k} = {v}\n" if k == "entries" else f"{k} = {toml_string(str(v))}\n"
        for k, v in meta.items()
    )
    sections = [
        (b"META", meta_toml.encode("utf-8")),
        (b"TEXT", bytes(text_blob)),
        (b"KEYS", bytes(keys_blob)),
        (b"INDX", bytes(indx)),
        (b"SLOT", bytes(slot)),
    ]
    sections.extend(derived_sections(sorted_keys, grouped))
    header_size = QJ_HEADER.size
    table_size = len(sections) * QJ_SECTION_ENTRY.size
    offset = header_size + table_size
    table = bytearray()
    body = bytearray()
    for tag, payload in sections:
        if offset % 8:
            pad = 8 - (offset % 8)
            body.extend(b"\x00" * pad)
            offset += pad
        table.extend(QJ_SECTION_ENTRY.pack(tag, 0, offset, len(payload)))
        body.extend(payload)
        offset += len(payload)
    reserved = bytes([QJ_FLAG_LOG_WEIGHT]) + b"\x00" * 15
    header = QJ_HEADER.pack(
        QJ_MAGIC, QJ_VERSION, QJ_KIND_DICTIONARY, len(sections), reserved
    )
    with open(out_path, "wb") as f:
        f.write(header)
        f.write(table)
        f.write(body)
    return {
        "keys": len(sorted_keys),
        "entries": first_slot,
        "text_bytes": len(text_blob),
        "keys_bytes": len(keys_blob),
        "indx_bytes": len(indx),
        "slot_bytes": len(slot),
        "jpix_bytes": len(sections[5][1]),
        "nsix_bytes": len(sections[6][1]),
        "hans_bytes": len(sections[7][1]),
        "h2ix_bytes": len(sections[8][1]),
        "file_bytes": offset,
    }


def main() -> int:
    ap = argparse.ArgumentParser(description="Convert IDXM v1 pinyin index to qingjian .qj dictionary")
    ap.add_argument("input_idxm")
    ap.add_argument("output_qj")
    ap.add_argument("--name", default="milanime-pinyin (rime-frost)")
    ap.add_argument("--license", default="GPL-3.0-or-later")
    ap.add_argument("--attribution", default="白霜拼音 rime-frost (gaboolic/rime-frost, commit bd804bd)")
    ap.add_argument("--source", default="tools/lexicon/msime-pinyin.full.db.gz")
    ap.add_argument("--version", default="2.3.0")
    args = ap.parse_args()
    rows = read_idxm(args.input_idxm)
    meta = {
        "name": args.name,
        "license": args.license,
        "attribution": args.attribution,
        "source": args.source,
        "version": args.version,
        "description": "milanime offline pinyin dictionary in qingjian .qj Dictionary v1 layout",
    }
    stats = build_qj(rows, args.output_qj, meta)
    print("qj built:", json.dumps(stats, ensure_ascii=False, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())