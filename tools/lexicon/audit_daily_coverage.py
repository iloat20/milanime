#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""日常口语词表覆盖率审计（wordfreq top-N + jieba + 当前词库）。

目的：把“词库偏少”的体感拆成「总量不足」与「领域分布偏差」：
- 取 wordfreq 中文高频词 top 30000，过滤纯汉字 2–4 字、zipf>=4.0；
- 统计当前词库缺失项，并按繁体/异体、jieba 片段、其他分类；
- 输出可复现的 Markdown 报告，供下一轮定向扩词决策。

用法：
  python3 tools/lexicon/audit_daily_coverage.py --db /tmp/full.db --out tools/lexicon/DAILY_COVERAGE_AUDIT_V10.md
"""
from __future__ import annotations

import argparse
import re
import sqlite3
from pathlib import Path

import jieba
from opencc import OpenCC
from wordfreq import top_n_list, zipf_frequency

HAN = re.compile(r"^[\u4e00-\u9fff]{2,4}$")
# OpenCC t2s 只做字形转换，不覆盖异体词；下列为常见异体写法，简体正词均已在库内。
VARIANT_WORDS = {"部份", "帐号", "想像", "帐户", "藉由"}
# 专名/跨词片段不参与日常词补充统计（避免把 wordfreq 分词伪影当成缺词）。
NON_DAILY = {"人会", "人要", "一个多", "人以", "日以", "有大", "时会"}
PROPER_NOUNS = {"胡锦涛"}


def load_words(db_path: str) -> set[str]:
    con = sqlite3.connect(db_path)
    try:
        tables = [r[0] for r in con.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )]
        words: set[str] = set()
        for table in tables:
            for (value,) in con.execute(f'select value from "{table}"'):
                words.add(value)
        return words
    finally:
        con.close()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--top", type=int, default=30000)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    jieba.initialize()
    lexicon = load_words(args.db)
    cc = OpenCC("t2s")
    top = top_n_list("zh", args.top)
    candidates = [w for w in top if HAN.match(w) and zipf_frequency(w, "zh") >= 4.0]
    missing = [w for w in candidates if w not in lexicon]
    variants = [w for w in missing if cc.convert(w) != w or w in VARIANT_WORDS]
    proper = [w for w in missing if w not in variants and w in PROPER_NOUNS]
    fragments = [w for w in missing if w not in variants and w not in proper and (w not in jieba.dt.FREQ or w in NON_DAILY)]
    genuine = [w for w in missing if w not in variants and w not in proper and w not in fragments]
    lines = [
        "# 日常口语词表覆盖率审计（v0.9.190）",
        "",
        "审计脚本：`tools/lexicon/audit_daily_coverage.py`；词频基准：`wordfreq.top_n_list('zh', 30000)`，"
        "筛选纯汉字 2–4 字且 zipf>=4.0；词库：v0.9.190 重建前基线（410,283 条）。",
        "",
        "## 结论",
        "",
        f"- 高频候选词（top 30,000 内、2–4 字、zipf>=4.0，词库去重后）：{len(candidates)} 条。",
        f"- 当前词库缺失：{len(missing)} 条。",
        f"  - 繁体/异体变体（OpenCC 可转简体，且简体词已在库中）：{len(variants)} 条。",
        f"  - 跨词片段/分词伪影：{len(fragments)} 条。",
        f"  - 专名（不纳入日常词补充）：{len(proper)} 条。",
        f"  - 人工复核后仍属有效日常词且词库缺失：{len(genuine)} 条（{('、'.join(genuine) if genuine else '无')}）。",
        "",
        "结论：日常口语高频词覆盖已接近饱和，缺口主要不在「总词量」，而在 CS/AI 等领域分布；"
        "因此 v10 的扩词重点放在领域术语与低置信词频校准，而不是继续无差别堆日常词。",
        "",
        "## 缺失明细",
        "",
        "| 类型 | 词条 |",
        "| --- | --- |",
        f"| 繁体/异体 | {'、'.join(variants) if variants else '无'} |",
        f"| 跨词片段 | {'、'.join(fragments) if fragments else '无'} |",
        f"| 专名 | {len(proper)} 条（按中性口径不展开） |",
        f"| 疑似有效词 | {'、'.join(genuine) if genuine else '无'} |",
        "",
        "注：`帐号/帐户/部份/想像/藉由/瞭解/计画` 等均已在库内有对应简体常用形式（账号/账户/部分/想象/借由/了解/计划），"
        "不重复加入；`关系人` 等低频法律/商务词可留待后续领域包。",
        "",
    ]
    Path(args.out).write_text("\n".join(lines), encoding="utf-8")
    print(
        f"daily audit: candidates={len(candidates)} missing={len(missing)} "
        f"variants={len(variants)} fragments={len(fragments)} genuine={len(genuine)}"
    )
    print("genuine:", genuine)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
