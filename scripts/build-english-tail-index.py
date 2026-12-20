#!/usr/bin/env python3
"""从 msime-english.db 生成紧凑只读英文长尾索引（按 3 字母桶 + 词长/字节/权重记录，供 Android mmap 前缀扫描）。
格式：magic 'MLT1' + u32 count + u32 bucketCount(17576) + (bucketCount+1)*u32 offsets（相对 dataStart）
      每项：u8 len + len ASCII 小写字节 + u32 weight(LE)。仅包含 3..24 字母 a-z 的唯一小写词。
用法：python3 scripts/build-english-tail-index.py <msime-english.db> <out.bin>
"""
import sqlite3, struct, sys

def main():
    src, out = sys.argv[1], sys.argv[2]
    con = sqlite3.connect(src)
    seen = {}
    for word, weight in con.execute("SELECT word, weight FROM english_words"):
        w = word.lower()
        if len(w) < 3 or len(w) > 24 or any(not ('a' <= c <= 'z') for c in w):
            continue
        wt = max(0, min(int(weight or 0), 0xFFFFFFFF))
        if wt > seen.get(w, -1): seen[w] = wt
    words = sorted(seen.items())
    buckets = 26 * 26 * 26
    # build data and offsets
    data = bytearray()
    offsets = [0] * (buckets + 1)
    cur_bucket = 0
    for bi in range(buckets):
        offsets[bi] = len(data)
        while cur_bucket < len(words) and ((ord(words[cur_bucket][0][0]) - 97) * 676 + (ord(words[cur_bucket][0][1]) - 97) * 26 + (ord(words[cur_bucket][0][2]) - 97)) == bi:
            w, wt = words[cur_bucket]
            data.append(len(w)); data.extend(w.encode('ascii')); data.extend(struct.pack('<I', wt))
            cur_bucket += 1
    offsets[buckets] = len(data)
    header = b"MLT1" + struct.pack('<II', len(words), buckets)
    with open(out, 'wb') as f:
        f.write(header)
        f.write(struct.pack('<%dI' % (buckets + 1), *offsets))
        f.write(data)
    print(f"words={len(words)} buckets={buckets} data={len(data)} file={12 + (buckets + 1) * 4 + len(data)} bytes")

if __name__ == '__main__':
    main()
