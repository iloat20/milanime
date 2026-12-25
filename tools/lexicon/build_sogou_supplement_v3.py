#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从搜狗标准词库 scel 提取缺失词，生成 sogou_supplement_v3.tsv（增量扩展）。

合规口径：不导入搜狗权重、不整包导入。搜狗标准词库仅用于发现当前词库缺失词；
每条入选词必须同时在 jieba 中文词表、纯汉字 2–4 字、一级字表、拼音逐字校验通过，
并由 wordfreq 中文 zipf（>=3.20）下限映射为项目权重（10^(zipf-1)，clamp 300–120000）。

用法：
    python3 tools/lexicon/build_sogou_supplement_v3.py \
        --scel /tmp/sogou/11640.scel --db /tmp/full_188.db \
        --exclude tools/lexicon/rime_qwen_freq_v8.tsv tools/lexicon/rime_qwen_freq_v9.tsv tools/lexicon/rime_qwen_freq_v10.tsv tools/lexicon/rime_qwen_freq_v11.tsv tools/lexicon/sogou_supplement_v1.tsv tools/lexicon/sogou_supplement_v2.tsv \
        --limit 1500 --out tools/lexicon/sogou_supplement_v3.tsv
"""
from __future__ import annotations

import argparse
import re
import sqlite3
import struct
import sys
import unicodedata
from pathlib import Path as _Path

import jieba
from wordfreq import zipf_frequency

sys.path.insert(0, str(_Path(__file__).resolve().parent.parent))
from build_clean_lexicon import _project_pinyin_matches, _valid_key  # noqa: E402
from lexicon_clean import load_level1  # noqa: E402

HAN = re.compile(r"^[\u4e00-\u9fff]+$")
SENSITIVE_KEYWORDS = (
    "共产党", "主席", "总理", "书记", "政治局", "国务院", "人大", "政协",
    "革命", "战争", "军事", "军队", "宗教", "基督", "天主", "佛教",
    "伊斯兰", "穆斯林", "分裂", "恐怖", "暴力", "色情", "性交", "性爱",
    "赌博", "毒品", "吸毒", "枪支", "自杀",
)
EXCLUDE_WORDS = {"北京赛车", "中功"}


def parse_scel(path: str) -> dict[str, str]:
    """解析 .scel（搜狗细胞词库），返回 词 -> 首个通过拼音校验的拼音键。"""
    d = open(path, "rb").read()
    if d[:4] != b"\x40\x15\x00\x00" or d[4:8] != b"DCS\x01":
        raise ValueError("不是受支持的搜狗 scel（DCS v1）文件")
    dict_len = struct.unpack_from("<I", d, 0x120)[0]
    pos = 0x1540
    table_len = struct.unpack_from("<H", d, pos)[0]
    pos += 4
    py_table: dict[int, str] = {}
    for _ in range(table_len):
        idx, ln = struct.unpack_from("<HH", d, pos)
        pos += 4
        py_table[idx] = d[pos:pos + ln].decode("utf-16le")
        pos += ln
    out: dict[str, str] = {}
    for _ in range(dict_len):
        repeat, py_len = struct.unpack_from("<HH", d, pos)
        pos += 4
        idxs = struct.unpack_from("<" + "H" * (py_len // 2), d, pos)
        pos += py_len
        pinyin = "'".join(py_table[i] for i in idxs if i in py_table)
        for _ in range(repeat):
            word_len = struct.unpack_from("<H", d, pos)[0]
            pos += 2
            word = d[pos:pos + word_len].decode("utf-16le")
            pos += word_len
            ext_len = struct.unpack_from("<H", d, pos)[0]
            pos += 2 + ext_len
            if word not in out and pinyin:
                out[word] = pinyin
    return out


def load_lexicon_words(db_path: str) -> set[str]:
    con = sqlite3.connect(db_path)
    words: set[str] = set()
    try:
        tables = [r[0] for r in con.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )]
        for t in tables:
            for (v,) in con.execute(f'select value from "{t}"'):
                words.add(v)
    finally:
        con.close()
    return words


def load_exclude_words(paths: list[str]) -> set[str]:
    out: set[str] = set()
    for p in paths:
        with open(p, encoding="utf-8") as fh:
            for line in fh:
                if line.strip() and not line.startswith("#"):
                    out.add(line.split("\t", 1)[0].strip())
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--scel", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--exclude", nargs="*", default=[])
    ap.add_argument("--limit", type=int, default=1500)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    jieba.initialize()
    lexicon = load_lexicon_words(args.db)
    excluded = load_exclude_words(args.exclude)
    level1 = set(load_level1("tools/lexicon/level1_3500.tsv").keys())
    scel = parse_scel(args.scel)
    cands = []
    for word, key in scel.items():
        if word in lexicon or word in excluded or word in EXCLUDE_WORDS:
            continue
        if not HAN.match(word) or not (2 <= len(word) <= 4):
            continue
        if any(ch not in level1 for ch in word):
            continue
        if any(k in word for k in SENSITIVE_KEYWORDS):
            continue
        if not _valid_key(key, len(word), None) or not _project_pinyin_matches(word, key):
            continue
        if jieba.dt.FREQ.get(word, 0) <= 0:
            continue
        zipf = zipf_frequency(word, "zh")
        if zipf < 3.20:
            continue
        weight = max(300, min(120000, int(round(10 ** (zipf - 1)))))
        cands.append((zipf, jieba.dt.FREQ.get(word, 0), word, key, weight))
    cands.sort(key=lambda x: (-x[0], -x[1], x[2]))
    picked = cands[:args.limit]
    with open(args.out, "w", encoding="utf-8") as fh:
        fh.write("# 搜狗词库扩展 v3：仅用于“发现”当前库缺失词，不导入搜狗权重，也不整包导入。\n")
        fh.write("# 来源：搜狗标准词库 11640（2026-12-25 重新下载的 14,066,190 B 真实 scel；仅候选发现）+ wordfreq 中文 zipf + jieba 词表复核；\n")
        fh.write("# 仅收 jieba 词表存在、纯汉字 2–4 字、一级字表、拼音逐字校验通过的缺失词；词频下限按 wordfreq zipf 映射（10^(zipf-1)，clamp 300–120000）。\n")
        fh.write("# 列：词<TAB>全拼<TAB>权重下限<TAB>原因\n")
        for zipf, jf, word, key, weight in picked:
            fh.write(f"{word}\t{key}\t{weight}\t搜狗标准词库发现；wordfreq zipf={zipf:.2f}，jieba 词频={jf}，拼音逐字校验，非商业词库权重\n")
    print(f"sogou v2 rows={len(picked)} pool={len(cands)} cutoff_zipf={picked[-1][0]:.2f} min_weight={min(p[4] for p in picked)} max_weight={max(p[4] for p in picked)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
