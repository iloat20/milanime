#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用 rime-qwen-freq v0.4.1 离线资产生成 v12 低置信既有词权重校准表。

本脚本不运行大模型，直接消费 rime-qwen-freq 已离线蒸馏的 Qwen3-14B-Base 词频：
1. 候选池：当前词库中同拼音键非首词、权重 <= 1000、纯汉字 2-4 字、一级字表内、
   简体规范、非敏感/碎片停用词的既有条目。
2. 多源共识过滤：zhwiki / zhwiktionary / moegirl / web_slang 至少两个来源共现且
   Qwen 原始权重 >= 1000，并叠加 wordfreq zipf 门槛：
   - 强共识：zipf >= 3.5；
   - 常用低频：当前权重 >= 200 且 zipf >= 3.0；
   - 单源强信号仅作窄补充：Qwen 原始权重 >= 5000、当前权重 >= 300、zipf >= 3.8。
3. 权重映射：沿用 build_clean_lexicon.py 的 log-log 映射公式与 zipf 封顶；
   只抬不降；同键首词保护（目标权重不超过同键首词的 90%），绝不改动同键 Top1。
4. 既有词抬权一律沿用词库原有拼音键（existing_pinyin），不另造异读键。

输出：
  - qwen_calibration_v12.tsv：既有词条抬权（weight_overrides）
  - qwen_calibration_v12_audit.md：可复现的统计摘要与示例

用法：
  python3 tools/lexicon/build_qwen_calibration_v12.py \
      --qwen-dir /tmp/qwen_assets --db /tmp/cur_full.db \
      --level1 tools/lexicon/level1_3500.tsv \
      --out-cal tools/lexicon/qwen_calibration_v12.tsv \
      --out-audit tools/lexicon/qwen_calibration_v12_audit.md
"""
from __future__ import annotations

import argparse
import sqlite3
import sys
from pathlib import Path as _Path

from opencc import OpenCC
from wordfreq import zipf_frequency

sys.path.insert(0, str(_Path(__file__).resolve().parent.parent))
from build_clean_lexicon import (  # noqa: E402
    PROJECT_WEIGHT_CAP,
    _project_pinyin_matches,
    project_auto_weight,
)
from lexicon_clean import load_level1  # noqa: E402
from build_qwen_calibration_v10 import (  # noqa: E402
    EXCLUDE_KEYWORDS,
    GENERAL_SOURCES,
    HAN,
    existing_pinyin,
    load_qwen_asset,
    local_weight,
)

MAX_CURRENT_WEIGHT = 1000
MIN_LIFT_RATIO = 1.15
MIN_LIFT_ABS = 10
TOP_PROTECT_RATIO = 0.9


def load_lexicon(db_path: str) -> tuple[dict[str, dict[str, int]], dict[str, list[str]], dict[str, int]]:
    """返回 keys[key][word]=weight、by_word[word]=[keys]、words[word]=max weight。"""
    con = sqlite3.connect(db_path)
    try:
        tables = [r[0] for r in con.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )]
        keys: dict[str, dict[str, int]] = {}
        by_word: dict[str, list[str]] = {}
        words: dict[str, int] = {}
        for table in tables:
            for key, value, weight in con.execute(
                f'select key, value, weight from "{table}"'
            ):
                weight = int(weight or 0)
                bucket = keys.setdefault(key, {})
                if value not in bucket or weight > bucket[value]:
                    bucket[value] = weight
                holding = by_word.setdefault(value, [])
                if key not in holding:
                    holding.append(key)
                words[value] = max(words.get(value, 0), weight)
        return keys, by_word, words
    finally:
        con.close()


def excluded(word: str) -> bool:
    return any(keyword in word for keyword in EXCLUDE_KEYWORDS)


def select_rule(nsrc: int, qwen_weight: int, current: int, zipf: float) -> str | None:
    if nsrc >= 2 and qwen_weight >= 1000 and zipf >= 3.5:
        return "consensus-strong"
    if nsrc >= 2 and qwen_weight >= 1000 and current >= 200 and zipf >= 3.0:
        return "consensus-common"
    if nsrc >= 1 and qwen_weight >= 5000 and current >= 300 and zipf >= 3.8:
        return "single-strong"
    return None


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--out-cal", required=True)
    ap.add_argument("--out-audit", required=True)
    args = ap.parse_args()

    level1 = set(load_level1(args.level1).keys())
    keys, by_word, words = load_lexicon(args.db)
    cc = OpenCC("t2s")
    general = {
        name: load_qwen_asset(f"{args.qwen_dir}/{name}.dict.yaml.gz")
        for name in GENERAL_SOURCES
    }

    # 统计候选池漏斗，便于审计每天/每版复现。
    bucket = {
        "total_entries": sum(len(b) for b in keys.values()),
        "non_top_low_confidence": sum(
            1
            for b in keys.values()
            for w in b.values()
            if w < max(b.values()) and w <= MAX_CURRENT_WEIGHT
        ),
        "basic_shape_pass": 0,
        "qwen_any": 0,
        "qwen_multi_ge_1000": 0,
        "selected": 0,
    }
    rows: list[tuple[str, str, int, str, int]] = []
    seen: set[str] = set()
    for word in sorted(words):
        holdings = by_word.get(word, [])
        if not holdings:
            continue
        best_key = existing_pinyin(holdings, keys)
        key = best_key.replace(" ", "'")
        if key not in keys or word not in keys[key]:
            continue
        bucket_weight = keys[key]
        current = bucket_weight[word]
        top_weight = max(bucket_weight.values())
        if current >= top_weight or current > MAX_CURRENT_WEIGHT:
            continue
        if not HAN.match(word) or not (2 <= len(word) <= 4):
            continue
        if any(ch not in level1 for ch in word) or cc.convert(word) != word or excluded(word):
            continue
        bucket["basic_shape_pass"] += 1
        present = [general[name].get(word, 0) for name in GENERAL_SOURCES]
        nsrc = sum(v > 0 for v in present)
        qwen_weight = max(present)
        if nsrc == 0 or qwen_weight < 300:
            continue
        bucket["qwen_any"] += 1
        if nsrc >= 2 and qwen_weight >= 1000:
            bucket["qwen_multi_ge_1000"] += 1
        z = float(zipf_frequency(word, "zh"))
        rule = select_rule(nsrc, qwen_weight, current, z)
        if rule is None:
            continue
        target = local_weight(qwen_weight, word)
        target = min(target, max(1, int(top_weight * TOP_PROTECT_RATIO)))
        target = max(1, min(target, int(PROJECT_WEIGHT_CAP)))
        if target < current * MIN_LIFT_RATIO or target < current + MIN_LIFT_ABS:
            continue
        if not _project_pinyin_matches(word, key):
            continue
        if word in seen:
            continue
        seen.add(word)
        rows.append((
            word,
            best_key,
            target,
            f"qwen-v12-{rule}(old={current};raw={qwen_weight};nsrc={nsrc};zipf={z:.2f};keytop={top_weight})",
            current,
        ))
        bucket["selected"] += 1

    rows.sort(key=lambda r: (-r[2], r[0]))
    _Path(args.out_cal).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out_cal, "w", encoding="utf-8") as fh:
        fh.write("# Qwen v12 低置信既有词权重校准表（weight_overrides，只抬权、不改同键首词；工具生成，勿手改）\n")
        fh.write("# 来源：https://github.com/mizorewww/rime-qwen-freq v0.4.1（MIT）；见 app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>目标权重<TAB>原因（consensus-strong / consensus-common / single-strong）\n")
        for word, pinyin, target, reason, _old in rows:
            fh.write(f"{word}\t{pinyin}\t{target}\t{reason}\n")

    rule_counts: dict[str, int] = {}
    for _w, _p, _t, reason, _o in rows:
        rule = reason.split("(", 1)[0].removeprefix("qwen-v12-")
        rule_counts[rule] = rule_counts.get(rule, 0) + 1

    lines = [
        "# Qwen v12 低置信既有词校准审计",
        "",
        "本文件由 `tools/lexicon/build_qwen_calibration_v12.py` 生成；不运行 14B 模型，"
        "直接消费 rime-qwen-freq v0.4.1 已离线蒸馏的 Qwen3-14B-Base 权重资产"
        "（zhwiki / zhwiktionary / moegirl / web_slang）。",
        "",
        "## 规则",
        "",
        "- 候选池：既有词、同拼音键非首词、当前权重 <= 1000、纯汉字 2-4 字、一级字表内、简体规范、非停用词。",
        "- `consensus-strong`：至少 2 个 Qwen 通用来源共现、原始权重 >= 1000、wordfreq zipf >= 3.5。",
        "- `consensus-common`：至少 2 个来源共现、原始权重 >= 1000、当前权重 >= 200、zipf >= 3.0。",
        "- `single-strong`：窄补充，Qwen 原始权重 >= 5000、当前权重 >= 300、zipf >= 3.8。",
        "- 映射：沿用 `build_clean_lexicon.py` 的 log-log 映射与 zipf 封顶；目标权重封顶到同键首词的 90%，"
        "只抬不降，不改同键 Top1；抬权落回词库原有拼音键。",
        f"- 最小抬幅：目标 >= 当前 * {MIN_LIFT_RATIO} 且 >= 当前 + {MIN_LIFT_ABS}。",
        "",
        "## 统计",
        "",
        f"- 当前词条总数：{bucket['total_entries']}（按 (拼音键, 词) 计）",
        f"- 低置信同键非首词（权重 <= {MAX_CURRENT_WEIGHT}）：{bucket['non_top_low_confidence']}（按 (拼音键, 词) 计）",
        f"- 去重后通过基础形状过滤的词形：{bucket['basic_shape_pass']}",
        f"- Qwen 任一来源命中（raw >= 300）：{bucket['qwen_any']}",
        f"- 多源共识强候选（>= 2 源且 raw >= 1000）：{bucket['qwen_multi_ge_1000']}",
        f"- 最终抬权条目：**{len(rows)}**（{', '.join(f'{k}: {v}' for k, v in sorted(rule_counts.items()))}）",
        "- 新增词条：0（仅校准既有词权重）",
        "",
        "## 抬权幅度前 40 条（旧权重 → 目标权重）",
        "",
        "| 词 | 旧权重 | 目标权重 | Qwen 原始权重 | 来源数 | zipf | 同键首词权重 | 规则 |",
        "|---|---:|---:|---:|---:|---:|---:|---|",
    ]
    for word, _pinyin, target, reason, old in rows[:40]:
        meta = reason.split("(", 1)[1].rstrip(")")
        fields = dict(item.split("=", 1) for item in meta.split(";"))
        rule = reason.split("(", 1)[0].removeprefix("qwen-v12-")
        lines.append(
            f"| {word} | {old} | {target} | {fields['raw']} | {fields['nsrc']} | "
            f"{fields['zipf']} | {fields['keytop']} | {rule} |"
        )
    lines += [
        "",
        "## 约束核验",
        "",
        "- 所有条目均为既有词、仅抬权；同键首词未纳入候选，且目标权重 <= 首词 90%，首词排序不受影响。",
        "- 所有条目沿用原词库拼音键；未新增词条，未触碰 `.gram` 或运行时推理路径。",
        "",
    ]
    _Path(args.out_audit).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out_audit, "w", encoding="utf-8") as fh:
        fh.write("\n".join(lines))

    print(
        f"v12 calibration: selected={len(rows)} "
        f"rules={rule_counts} pool={bucket} -> {args.out_cal}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())