#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 gaboolic/rime-frost（白霜拼音）的 Rime 词库转换为米兰键盘不可变基线 SQLite。

输入为 rime-frost 源码树（按 rime_frost.dict.yaml 的 import_tables 顺序读取）：
  核心表：cn_dicts/8105、base、ext、others
  领域细胞词库：cn_dicts_cell/*（仅保留 weight > 0 的条目）
不并入：
  - cn_dicts/corrections（错音提示表，不是正常词条）
  - cn_dicts_cell/composite（约 62 万条低权重网络组合短语，体积会超过 APK 门禁）
  - cn_dicts_cell/luna（全部 weight=0）
  - cn_dicts/tencent（上游 rime_frost.dict.yaml 默认注释未启用）

同一 (word, 拼音) 重复时按 import 顺序先到先得，与 Rime「靠前词库权重生效」一致。
输出表结构、字段（key/jp/value/weight）及 quick_parases 与既有基线完全一致，
可直接交给 tools/build_clean_lexicon.py 做运行时清洗。
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import os
import re
import sqlite3
import sys
import tempfile
import unicodedata
from pathlib import Path

try:
    from tools.build_clean_lexicon import Row, write_full_db
    from tools.lexicon_clean import HotwordBatch, HotwordQwenSignal
except ImportError:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from tools.build_clean_lexicon import Row, write_full_db
    from tools.lexicon_clean import HotwordBatch, HotwordQwenSignal

HAN_BASIC = re.compile(r"^[\u4e00-\u9fff]+$")

CORE_FILES = (
    "cn_dicts/8105.dict.yaml",
    "cn_dicts/base.dict.yaml",
    "cn_dicts/ext.dict.yaml",
    "cn_dicts/others.dict.yaml",
)

# 与 rime_frost.dict.yaml 中细胞词库的声明顺序一致；刻意排除 composite 与 luna。
CELL_NAMES = (
    "medication",
    "industry_product",
    "exthot",
    "chess",
    "chess2",
    "animal",
    "game",
    "idiom",
    "sport",
    "media",
    "shulihua",
    "food",
    "inputmethod",
    "history",
    "place",
    "geography",
    "name2",
    "literature",
    "music",
    "computer",
    "name",
)


def strip_tone(raw: str) -> str:
    out: list[str] = []
    for ch in raw:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        decomposed = unicodedata.normalize("NFD", ch)
        out.append("".join(c for c in decomposed if unicodedata.category(c) != "Mn"))
    return "".join(out).strip().lower()


def normalize_pinyin(raw: str) -> str:
    return "'".join(strip_tone(tok) for tok in raw.split() if tok)


def parse_dict_file(path: Path) -> list[tuple[str, str, int]]:
    """读取 Rime 词典正文，返回 (canonical_key, word, weight)。"""
    lines = path.read_text(encoding="utf-8").splitlines()
    try:
        body_start = lines.index("...") + 1
    except ValueError:
        return []
    rows: list[tuple[str, str, int]] = []
    for line in lines[body_start:]:
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 2:
            continue
        word = cols[0].strip()
        raw_pinyin = cols[1].strip()
        if not word or not raw_pinyin or not HAN_BASIC.match(word):
            continue
        key = normalize_pinyin(raw_pinyin)
        if not key:
            continue
        weight = 0
        if len(cols) >= 3 and cols[2].strip():
            try:
                weight = int(cols[2].strip())
            except ValueError:
                weight = 0
        rows.append((key, word, weight))
    return rows


HOTWORD_BLOCK_RE = re.compile(r"^#\s*(\d{4}-\d{2}-\d{2})\s*新增[:：]\s*知乎热榜缺词")
# 与 Qwen v12 校准保持同一「多源共识」口径：zhwiki / zhwiktionary / moegirl / web_slang。
QWEN_GENERAL_SOURCES = ("zhwiki", "zhwiktionary", "moegirl", "web_slang")


def collect_hotword_qwen_signals(
    qwen_dir: Path, hotwords: list[HotwordBatch]
) -> list[HotwordQwenSignal]:
    """读取 Qwen 离线词频资产的 4 个通用来源，只保留当前白霜热词的信号。

    输出对每个热词都有一行（未命中来源记 0），保证基线内嵌表可审计、可做覆盖校验；
    行按词排序，来源按固定顺序拼接，确保不同机器重建出的指纹一致。
    """
    words = sorted({hb.word for hb in hotwords})
    wanted = set(words)
    per_source: list[dict[str, int]] = []
    for name in QWEN_GENERAL_SOURCES:
        asset = Path(qwen_dir) / f"{name}.dict.yaml.gz"
        if not asset.is_file():
            raise FileNotFoundError(f"缺少 Qwen 资产：{asset}")
        found: dict[str, int] = {}
        with gzip.open(asset, "rt", encoding="utf-8") as fh:
            started = False
            for line in fh:
                line = line.rstrip("\n")
                if line == "...":
                    started = True
                    continue
                if not started or not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                if len(parts) < 3 or parts[0] not in wanted:
                    continue
                try:
                    weight = int(float(parts[2]))
                except ValueError:
                    continue
                if weight > 0 and weight > found.get(parts[0], 0):
                    found[parts[0]] = weight
        per_source.append(found)
    out: list[HotwordQwenSignal] = []
    for word in words:
        vals = [src.get(word, 0) for src in per_source]
        nsrc = sum(v > 0 for v in vals)
        raw_max = max(vals) if vals else 0
        raw_sum = sum(vals)
        sources = ";".join(
            f"{name}={val}" for name, val in zip(QWEN_GENERAL_SOURCES, vals) if val > 0
        )
        out.append(HotwordQwenSignal(word, nsrc, raw_max, raw_sum, sources))
    return out


def parse_hotword_batches(path: Path) -> list[HotwordBatch]:
    """按注释批次解析 others.dict.yaml 中 weight=0 的「新增：知乎热榜缺词」。"""
    lines = path.read_text(encoding="utf-8").splitlines()
    try:
        body_start = lines.index("...") + 1
    except ValueError:
        return []
    out: list[HotwordBatch] = []
    seen: set[tuple[str, str]] = set()
    active_date: str | None = None
    for line in lines[body_start:]:
        m = HOTWORD_BLOCK_RE.match(line)
        if m:
            active_date = m.group(1)
            continue
        if line.startswith("#"):
            # 其它批次注释（腾讯词库清理/AIHOT 等）结束当前热词块
            if "新增" in line:
                active_date = None
            continue
        if active_date is None or not line.strip():
            continue
        cols = line.split("\t")
        if len(cols) < 2:
            continue
        word = cols[0].strip()
        raw_pinyin = cols[1].strip()
        if not word or not raw_pinyin or not HAN_BASIC.match(word):
            continue
        # 只接住上游标为 weight=0 的缺词；weight>0 的词已由 base 层正常进入
        if len(cols) >= 3 and cols[2].strip() and cols[2].strip() != "0":
            continue
        key = normalize_pinyin(raw_pinyin)
        if not key:
            continue
        pair = (key, word)
        if pair in seen:
            continue
        seen.add(pair)
        pinyin = " ".join(strip_tone(tok) for tok in raw_pinyin.split() if tok)
        out.append(HotwordBatch(active_date, key, word, pinyin))
    return out


def load_quick_parases(path: Path) -> list[tuple[str, str, int]]:
    rows: list[tuple[str, str, int]] = []
    if not path.exists():
        return rows
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 3:
            continue
        try:
            rows.append((cols[0].strip(), cols[1].strip(), int(cols[2].strip())))
        except ValueError:
            continue
    return rows


def collect_rows(source_dir: Path) -> list[Row]:
    ordered_sources: list[tuple[Path, bool]] = []
    for rel in CORE_FILES:
        p = source_dir / rel
        if not p.exists():
            raise FileNotFoundError(f"缺少 rime-frost 文件：{p}")
        ordered_sources.append((p, False))
    for name in CELL_NAMES:
        p = source_dir / "cn_dicts_cell" / f"{name}.dict.yaml"
        if p.exists():
            ordered_sources.append((p, True))

    seen: set[tuple[str, str]] = set()
    out: list[Row] = []
    for path, is_cell in ordered_sources:
        for key, word, weight in parse_dict_file(path):
            if is_cell and weight <= 0:
                continue
            pair = (key, word)
            if pair in seen:
                continue
            seen.add(pair)
            jp = "".join(seg[0] for seg in key.split("'") if seg)
            out.append(Row(key, jp, word, weight))
    out.sort(key=lambda r: (r.value, r.key))
    return out


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def write_gzip_deterministic(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + ".tmp")
    with open(src, "rb") as fin, open(tmp, "wb") as fout:
        with gzip.GzipFile(filename="", mode="wb", fileobj=fout, compresslevel=9, mtime=0) as gz:
            while True:
                chunk = fin.read(1 << 20)
                if not chunk:
                    break
                gz.write(chunk)
    os.replace(tmp, dst)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--source-dir", required=True, help="rime-frost 源码目录")
    ap.add_argument("--quick-parases", required=True, help="项目快捷短语 TSV")
    ap.add_argument("--out-db", required=True, help="输出 base-*.db.gz 路径")
    ap.add_argument("--source-commit", default="", help="上游 rime-frost commit")
    ap.add_argument("--revision", default="", help="写入 metadata 的基线标识")
    ap.add_argument("--qwen-dir", default=None, help="rime-qwen-freq 资产目录；提供时内嵌热词 Qwen 多源信号表")
    args = ap.parse_args()

    source_dir = Path(args.source_dir)
    out_gz = Path(args.out_db)
    rows = collect_rows(source_dir)
    hotword_batches = parse_hotword_batches(source_dir / "cn_dicts/others.dict.yaml")
    hotword_qwen_signals = None
    if args.qwen_dir:
        hotword_qwen_signals = collect_hotword_qwen_signals(Path(args.qwen_dir), hotword_batches)
    quick = load_quick_parases(Path(args.quick_parases))
    revision = args.revision or (f"rime-frost-{args.source_commit[:9]}" if args.source_commit else "rime-frost")

    with tempfile.TemporaryDirectory() as td:
        raw_db = Path(td) / "base.db"
        write_full_db(
            rows, quick, raw_db, revision, hotword_batches,
            hotword_qwen_signals=hotword_qwen_signals,
        )
        con = sqlite3.connect(str(raw_db))
        check = con.execute("PRAGMA integrity_check").fetchone()[0]
        con.close()
        if check != "ok":
            raise RuntimeError(f"base.db integrity_check 失败：{check}")
        write_gzip_deterministic(raw_db, out_gz)

    print(
        f"rime-frost base rows={len(rows)} hotwords={len(hotword_batches)} "
        f"hotword_qwen={len(hotword_qwen_signals) if hotword_qwen_signals is not None else 0} quick={len(quick)} "
        f"gz={out_gz.stat().st_size} sha256={sha256_file(out_gz)} -> {out_gz}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())