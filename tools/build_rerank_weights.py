#!/usr/bin/env python3
"""基于本地词典字频统计构建离线因果重排层权重（MRERANK1 int8）。

- 词表 VOCAB=1024：a-z 占 1..26；词典高频 960 个汉字映射到 32..991；
  其余汉字经稳定 hash 落入 992..1023。
- 嵌入 dim0 编码字频 log1p 统计值，dim1 恒定偏置；单层注意力取零 Q/K（均匀因果池化）、
  V/O 为单位阵，log-Z 头取负值 → log Z ≈ 字频先验分数（越低越优），保留因果 KV 复用结构。
- 同时导出 rust/src/common_chars_table.rs 供 Rust token_of 二分查表（训练/推理映射一致）。
用法：python3 tools/build_rerank_weights.py [dict_dir] [out_bin]
"""
import collections
import math
import sqlite3
import struct
import sys
from pathlib import Path

VOCAB, D_MODEL, LAYERS, HEADS, MAX_LEN = 1024, 32, 1, 2, 32
MAGIC = b"MRERANK1"
COMMON_N = 960
ROOT = Path(__file__).resolve().parents[1]
DICT_DIR = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "app/src/main/assets/dict"
OUT = Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / "app/src/main/assets/dict/msime-rerank.bin"
TABLE_RS = ROOT / "rust/src/common_chars_table.rs"


def main():
    conn = sqlite3.connect(DICT_DIR / "msime-pinyin.db")
    tables = [r[0] for r in conn.execute("select name from sqlite_master where type='table' and name like 'tbl_1_%'")]
    freq = collections.Counter()
    for t in tables:
        for val, w in conn.execute(f"select value, weight from {t}"):
            if not val:
                continue
            w = w or 0
            for ch in val:
                if ord(ch) > 127:
                    freq[ch] += w
    conn.close()
    ranked = [ch for ch, _ in freq.most_common(COMMON_N)]
    assert len(ranked) == COMMON_N, len(ranked)
    tok_of_char = {ch: 32 + i for i, ch in enumerate(ranked)}
    lf = {ch: math.log1p(v) for ch, v in freq.items()}
    tok_freq = [0.0] * VOCAB
    for ch, idx in tok_of_char.items():
        tok_freq[idx] = lf[ch]
    # 兜底 hash 桶：取落入该桶的其余汉字平均字频
    buckets = collections.defaultdict(list)
    base = 32 + COMMON_N
    width = VOCAB - base
    for ch, v in lf.items():
        if ch in tok_of_char:
            continue
        h = (ord(ch) * 2654435761) & 0xFFFFFFFF
        h ^= h >> 16
        buckets[base + (h % width)].append(v)
    for b, vals in buckets.items():
        tok_freq[b] = sum(vals) / len(vals)
    # a-z / 数字 / pad 字频记 0；dim1 恒为常数 C，避免 RMSNorm 只剩方向丢失幅度
    C = 10.0
    max_tf = max(tok_freq)
    scale_emb = max(max_tf / 127.0, 1e-6)
    emb = [[0.0] * D_MODEL for _ in range(VOCAB)]
    for t in range(VOCAB):
        if t == 0:
            continue
        emb[t][0] = tok_freq[t]
        emb[t][1] = C
    def q8(x, scale):
        v = int(round(x / scale))
        return max(-127, min(127, v))
    emb_q = [q8(emb[t][d], scale_emb) for t in range(VOCAB) for d in range(D_MODEL)]
    # 单层：Wq=Wk=0（均匀因果注意力），Wv=Wo=I
    scale_qkv = 1.0 / 127.0
    scale_o = 1.0 / 127.0
    Wq = [0] * (D_MODEL * D_MODEL)
    Wk = [0] * (D_MODEL * D_MODEL)
    Wv = [127 if i // D_MODEL == i % D_MODEL else 0 for i in range(D_MODEL * D_MODEL)]
    Wo = [127 if i // D_MODEL == i % D_MODEL else 0 for i in range(D_MODEL * D_MODEL)]
    scale_head = 1.0 / 127.0
    head = [-127] + [0] * (D_MODEL - 1)
    out = bytearray(MAGIC)
    out += struct.pack("<5I", VOCAB, D_MODEL, LAYERS, HEADS, MAX_LEN)
    out += struct.pack("<4f", scale_emb, scale_qkv, scale_o, scale_head)
    out += bytes((v & 0xFF) for v in emb_q)
    out += bytes((v & 0xFF) for v in Wq + Wk + Wv + Wo)
    out += bytes((v & 0xFF) for v in head)
    out += struct.pack("<f", 0.0)
    OUT.write_bytes(out)
    # 生成按 codepoint 排序的查表（token 仍为高频排名分配）
    pairs = sorted(((ord(ch), idx) for ch, idx in tok_of_char.items()))
    with TABLE_RS.open("w", encoding="utf-8") as f:
        f.write("// 由 tools/build_rerank_weights.py 生成：按 Unicode codepoint 排序，供 token_of 二分查表。\n")
        f.write("const COMMON_CHARS: &[(u32, u16)] = &[\n")
        for i in range(0, len(pairs), 8):
            f.write("    " + ", ".join(f"(0x{cp:04X}, {tok})" for cp, tok in pairs[i:i + 8]) + ",\n")
        f.write("];\n")
    print(f"wrote {OUT} ({len(out)} bytes) common_chars={len(pairs)} scale_emb={scale_emb:.5f}")


if __name__ == "__main__":
    main()
