#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按 |score| 保留 MSNG v1 表的前 N 比例条目，保持键有序与原分数位不变。

用法:
  python3 tools/prune_ngram_tables.py <fraction> <bigram.bin> <trigram.bin>

原始完整表可从 git 历史恢复：
  git show 6024c2b:app/src/main/assets/dict/msime-bigram.bin > ...
  git show 6024c2b:app/src/main/assets/dict/msime-trigram.bin > ...
"""

from __future__ import annotations

import math
import os
import struct
import sys


def prune(path: str, fraction: float) -> tuple[int, int, int]:
    raw = open(path, "rb").read()
    magic, version, count, reserved = struct.unpack_from("<4sIII", raw, 0)
    if magic != b"MSNG" or version != 1:
        raise SystemExit(f"{path}: 不是 MSNG v1")
    expected = 16 + count * 12
    if len(raw) != expected:
        raise SystemExit(f"{path}: 长度 {len(raw)} != {expected}")
    target = max(1, min(count, int(round(count * fraction))))
    keys = [raw[16 + i * 8 : 16 + (i + 1) * 8] for i in range(count)]
    value_bytes = [raw[16 + count * 8 + i * 4 : 16 + count * 8 + (i + 1) * 4] for i in range(count)]
    values = [struct.unpack("<f", b)[0] for b in value_bytes]
    if not all(math.isfinite(v) for v in values):
        raise SystemExit(f"{path}: 存在非有限分数")
    # 稳定的确定性选择：|score| 降序，同分按键下标升序；随后恢复键顺序。
    chosen = sorted(range(count), key=lambda i: (-abs(values[i]), i))[:target]
    chosen.sort()
    out = bytearray(struct.pack("<4sIII", magic, version, target, reserved))
    for i in chosen:
        out += keys[i]
    for i in chosen:
        out += value_bytes[i]
    # 校验键严格递增，避免破坏引擎二分查找前提。
    for a, b in zip(chosen, chosen[1:]):
        if struct.unpack("<Q", keys[a])[0] > struct.unpack("<Q", keys[b])[0]:
            raise SystemExit(f"{path}: 输出键未排序")
    with open(path, "wb") as f:
        f.write(out)
    return count, target, len(out)


def main() -> int:
    if len(sys.argv) != 4:
        print("用法: prune_ngram_tables.py <fraction> <bigram.bin> <trigram.bin>", file=sys.stderr)
        return 2
    frac = float(sys.argv[1])
    if not (0 < frac <= 1):
        raise SystemExit("fraction 必须在 (0, 1]")
    for path in sys.argv[2:]:
        before, after, size = prune(path, frac)
        print(f"{os.path.basename(path)}: {before} -> {after} entries, {size} bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
