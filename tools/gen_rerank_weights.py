#!/usr/bin/env python3
"""生成 MiniIME 离线因果重排层的只读 int8 权重文件（固定种子，可复现）。

文件格式与 rust/src/rerank.rs 的 Weights::from_backing 一致：
magic "MRERANK1" + 5×u32(vocab,d_model,layers,heads,max_len) + 4×f32(scale)
+ emb[vocab*d_model] i8 + layers×4×[d_model*d_model] i8 + head[d_model] i8 + bias f32
"""
import random
import struct
from pathlib import Path

VOCAB, D_MODEL, LAYERS, HEADS, MAX_LEN = 64, 32, 1, 2, 32
MAGIC = b"MRERANK1"
SCALES = (0.02, 0.05, 0.05, 0.05)
TOTAL = 8 + 5 * 4 + 4 * 4 + VOCAB * D_MODEL + LAYERS * 4 * D_MODEL * D_MODEL + D_MODEL + 4


def main():
    rng = random.Random(20261218)
    out = bytearray(MAGIC)
    out += struct.pack("<5I", VOCAB, D_MODEL, LAYERS, HEADS, MAX_LEN)
    out += struct.pack("<4f", *SCALES)
    def i8_weights(n, amp):
        return bytes((rng.randint(-amp, amp) & 0xFF) for _ in range(n))
    out += i8_weights(VOCAB * D_MODEL, 20)
    out += i8_weights(LAYERS * 4 * D_MODEL * D_MODEL, 16)
    out += i8_weights(D_MODEL, 24)
    out += struct.pack("<f", 0.0)
    assert len(out) == TOTAL, (len(out), TOTAL)
    dst = Path(__file__).resolve().parents[1] / "app/src/main/assets/dict/msime-rerank.bin"
    dst.write_bytes(out)
    print(f"wrote {dst} ({len(out)} bytes)")


if __name__ == "__main__":
    main()
