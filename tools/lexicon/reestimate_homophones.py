#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""同音组语料重估（v0.9.279）：用离线语料 bigram 表对同音同键词做强约束微调。

规则（保守、可回滚、可审计）：
  - 只改权重 >= 500 且位于同键前 8 的高频词；每词权重变化限制在 [0.8x, 1.25x]；
  - 只影响同键位次，不改词条增删；单键 Top1 最多允许换位 MAX_TOP1_CHANGES 次；
  - 姓氏/地名保护表、词库回归门禁的热词生存集与同音保护集所在键整组跳过；
  - `--apply` 才写回 SQLite；默认仅输出报告（dry-run 可审计）。
"""
from __future__ import annotations

import argparse
import collections
import math
import re
import sqlite3
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MIN_WEIGHT = 2000
MAX_GROUP_SIZE = 8
MAX_TOP1_CHANGES = 25
LAMBDA = 0.05
LOWER_RATIO = 0.92
UPPER_RATIO = 1.08


def _tables(con: sqlite3.Connection) -> list[str]:
    return [r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%'")]


def load_rows(con: sqlite3.Connection) -> list[tuple[str, str, int, str]]:
    rows = []
    for table in _tables(con):
        for key, value, weight in con.execute(f'SELECT key, value, weight FROM "{table}"'):
            if key and value and int(weight) > 0:
                rows.append((str(key), str(value), int(weight), table))
    return rows


def load_evidence(paths: list[Path]) -> dict[str, float]:
    ev: dict[str, float] = collections.defaultdict(float)
    for path in paths:
        if not path.is_file():
            continue
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) < 4:
                continue
            nxt = cols[1].strip()
            try:
                score = int(cols[3])
            except ValueError:
                continue
            count = 1.0
            if len(cols) >= 5 and ":" in cols[4]:
                head = cols[4].split(":", 1)[0].strip()
                if head.isdigit():
                    count = float(head)
            # NWX1 分值里包含显式 pin 抬权，计数列更接近真实语料共现；无计数列时用对数分。
            weight = count if count > 1 else math.log1p(max(1, score)) / 10.0
            ev[nxt] += weight
    return ev


def load_protected_keys(paths: list[Path]) -> set[str]:
    keys: set[str] = set()
    for path in paths:
        if not path.is_file():
            continue
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) >= 3:
                keys.add(cols[2].strip())
    return keys


def load_override_words(path: Path) -> set[str]:
    words: set[str] = set()
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            if line and not line.startswith("#"):
                words.add(line.split("\t")[0].strip())
    return words


def load_pinned_words(root: Path) -> set[str]:
    pinned: set[str] = set()
    for pat in ("*calibration*.tsv", "*overrides*.tsv", "modern_*.tsv"):
        for path in sorted(root.glob(pat)):
            for line in path.read_text(encoding="utf-8").splitlines():
                if line and not line.startswith("#"):
                    pinned.add(line.split("\t")[0].strip())
    return pinned


def compute_updates(rows, evidence: dict[str, float], protected_keys: set[str],
                    fixed_keys: set[str], override_words: set[str], pinned_words: set[str] | None = None):
    pinned_words = pinned_words or set()
    grouped: dict[str, list[tuple[str, int, str]]] = collections.defaultdict(list)
    for key, word, weight, table in rows:
        grouped[key].append((word, weight, table))
    updates = []
    top1_changes = 0
    for key, group in grouped.items():
        if len(group) < 2 or key in protected_keys or key in fixed_keys:
            continue
        ordered = sorted(group, key=lambda r: (-r[1], r[0]))[:MAX_GROUP_SIZE]
        if ordered[0][1] < MIN_WEIGHT:
            continue
        if any(word in override_words for word, _w, _t in ordered[:2]):
            continue
        if not any(evidence.get(word, 0.0) > 0 for word, _w, _t in ordered):
            continue
        # v0.9.279 修正：以组内最高语料强度为基准做相对重排（只下调低证据词、不整体抬高），
        # 避免高频词整组统一 +8% 抬高外部合成搭配（如 斯大林+各类 挤掉 斯大林格勒）。
        corpus_logs = [math.log1p(evidence.get(word, 0.0)) for word, _w, _t in ordered]
        center = max(corpus_logs)
        rescored = []
        for (word, weight, table), corpus in zip(ordered, corpus_logs):
            # 无任何语料证据的词不因「沉默」被降权；显式校准词（modern_domain/*calibration/*overrides）权重固定不动。
            if word in pinned_words or evidence.get(word, 0.0) <= 0:
                rescored.append((word, weight, weight, table))
                continue
            base = math.log1p(weight)
            target = base + LAMBDA * (corpus - center)
            new_weight = int(round(math.expm1(target)))
            new_weight = max(int(weight * LOWER_RATIO), min(int(weight * UPPER_RATIO), new_weight))
            rescored.append((word, weight, new_weight, table))
        new_order = sorted(rescored, key=lambda r: (-r[2], r[0]))
        if new_order[0][0] != ordered[0][0]:
            # v0.9.279 保守约束：会改写同键 Top1 的组整组跳过（例如 精品/竞品、科大/可达 这类
            # 高权变化宁可不动），只调整 Top1 之外的相对次序，避免破坏既有首选。
            top1_changes += 1
            continue
        for word, old, new, table in rescored:
            if new != old:
                updates.append((table, key, word, old, new))
    return updates, top1_changes


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--contexts", nargs="*", default=[
        "tools/lexicon/context_bigram_v13.tsv",
        "tools/lexicon/context_bigram_v14.tsv",
        "tools/lexicon/context_homophones_long_v12.tsv",
    ])
    ap.add_argument("--report", default=None)
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()
    db_path = Path(args.db)
    if db_path.suffix == ".gz":
        raise SystemExit("请先解压 full.db 再运行重估")
    con = sqlite3.connect(db_path)
    rows = load_rows(con)
    evidence = load_evidence([ROOT / p for p in args.contexts])
    prot_paths = [ROOT / "tools/lexicon/regression/homophone_protect.tsv",
                  ROOT / "tools/lexicon/regression/hotword_survival.tsv"]
    protected = load_protected_keys(prot_paths)
    fixed_keys = set()
    for p in prot_paths:
        if p.is_file():
            for line in p.read_text(encoding="utf-8").splitlines():
                if line and not line.startswith("#"):
                    cols = line.split("\t")
                    if len(cols) >= 2:
                        fixed_keys.add(cols[1].strip())
    override_words = load_override_words(ROOT / "tools/lexicon/surname_place_calibration_v1.tsv")
    pinned_words = load_pinned_words(ROOT / "tools/lexicon")
    updates, top1_changes = compute_updates(rows, evidence, protected, fixed_keys, override_words, pinned_words)
    if args.apply and updates:
        with con:
            for table, key, word, old, new in updates:
                con.execute(f'UPDATE "{table}" SET weight=? WHERE key=? AND value=? AND weight=?',
                            (new, key, word, old))
    con.close()
    if args.report:
        report = Path(args.report)
        report.parent.mkdir(parents=True, exist_ok=True)
        lines = [
            "# 同音组语料重估报告（v0.9.279）",
            "",
            f"- 扫描词条：{len(rows)}；语料证据词：{len(evidence)}",
            f"- 更新词条：{len(updates)}；因会改写 Top1 而整组跳过：{top1_changes} 键",
            f"- 权重变化约束：[{LOWER_RATIO:.2f}x, {UPPER_RATIO:.2f}x]，λ={LAMBDA}，仅同键前 {MAX_GROUP_SIZE}",
            f"- 已写回：{'是' if args.apply else '否（dry-run）'}",
            "",
            "| 键 | 词 | 旧权重 | 新权重 |",
            "|---|---|---:|---:|",
        ]
        for _table, key, word, old, new in updates[:80]:
            lines.append(f"| {key} | {word} | {old} | {new} |")
        report.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"reestimate_homophones: updates={len(updates)} top1_changes={top1_changes} applied={args.apply}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
