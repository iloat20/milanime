#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 rime-frost 的 weight=0 知乎热榜缺词映射为项目校准表。

上游 `cn_dicts/others.dict.yaml` 的每日热词以 weight=0 记录；项目清洗层会过滤
weight<10 的词条，因此按 wordfreq（zh）经统一参考尺度映射为低/中档校准权重。
默认抽取所有「新增：知乎热榜缺词」块（可用 --since-date 限制起始日期），
每次上游更新后由 tools/update_upstream_lexicon.py 自动重跑，无需手改日期。

示例：
  python3 tools/extract_rime_frost_hotwords.py \
    --others-file /path/to/rime-frost/cn_dicts/others.dict.yaml \
    --source-commit bd804bd6bc95c02b3b3dcc6e2018725841f13992 \
    --out tools/lexicon/rime_frost_hotwords.tsv
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from unified_weights import ReferenceScale  # noqa: E402
from wordfreq import zipf_frequency  # noqa: E402

BLOCK_RE = re.compile(r"^#\s*(\d{4}-\d{2}-\d{2})\s*新增[:：]\s*知乎热榜缺词")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--others-file", required=True)
    ap.add_argument("--source-commit", default="unknown")
    ap.add_argument("--since-date", default="", help="只抽取该日期及之后的知乎热榜缺词块（YYYY-MM-DD）")
    ap.add_argument("--out", required=True)
    ap.add_argument("--max-weight", type=int, default=20000)
    args = ap.parse_args()

    lines = Path(args.others_file).read_text(encoding="utf-8").splitlines()
    rows: list[tuple[str, str]] = []
    seen: set[str] = set()
    active_date: str | None = None
    for line in lines:
        m = BLOCK_RE.match(line)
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
        if args.since_date and active_date < args.since_date:
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        word = parts[0].strip()
        pinyin = parts[1].strip()
        if len(word) <= 1 or not word or word in seen:
            continue
        if len(parts) >= 3 and parts[2].strip() and parts[2].strip() != "0":
            # 只接住上游标为 weight=0 的缺词；weight>0 的词已由 base 层正常进入
            continue
        if not pinyin:
            continue
        seen.add(word)
        rows.append((word, pinyin))

    header = [
        f"# 白霜词库知乎热榜缺词校准表（工具生成，勿手改）",
        f"# 来源：gaboolic/rime-frost commit {args.source_commit}（GPL-3.0）；上游 cn_dicts/others.dict.yaml 的 weight=0 知乎热榜缺词",
        "# 列：词<TAB>全拼(空格分隔)<TAB>校准权重<TAB>来源标签；权重由 wordfreq zh 经统一参考尺度映射",
        "# 上游 weight=0 词条本会被清洗管线 weight<10 低置信过滤丢弃，此表让最新白霜热词真正进入运行时词库。",
    ]
    scale = ReferenceScale.load()
    out = list(header)
    for word, pinyin in rows:
        z = zipf_frequency(word, "zh")
        weight = max(1, min(args.max_weight, scale.zipf_to_weight(z)))
        out.append(f"{word}\t{pinyin}\t{weight}\trime-frost-hot")
    Path(args.out).write_text("\n".join(out) + "\n", encoding="utf-8")
    print(f"hotwords={len(rows)} -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
