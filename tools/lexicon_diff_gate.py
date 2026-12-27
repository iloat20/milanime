#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""词库重建 diff 评测门禁：比较新旧 full.db，产出可审计报告并拦截异常漂移。

用于 scripts/rebuild-lexicon.sh 与人工重建：
  python3 tools/lexicon_diff_gate.py --old-db old.db.gz --new-db new.db.gz \
      --report docs/LEXICON_DIFF_2.4.25.md

守卫（默认值可在 --max-* 覆盖；0 表示关闭单项）：
  - 删除词条数/比例上限（防止上游或脚本错误导致词库大面积丢失）
  - 新增词条数/比例上限（防止误收巨型表或重复膨胀）
  - 同键 Top1 变更数/比例上限（总体观察值）
  - 高权重 Top1 被更重型候选改写上限（旧 Top1 权重 >=200 且新 Top1 权重更高；
    拦截低置信热词抢占常用词首选；旧热词被保守降权后让位给原常用词不算回归）
  - 大幅降权词条数上限（权重下降 >50%；可传 --hotword-base 排除白霜热词，
    因为热词的保守封顶由 hotword 策略与回归门禁单独约束）
"""
from __future__ import annotations

import argparse
import gzip
import shutil
import sqlite3
import tempfile
from dataclasses import dataclass
from pathlib import Path

DEFAULT_MAJOR_TOP1_MIN_WEIGHT = 200
DEFAULT_MAX_MAJOR_TOP1_CHANGED = 10


@dataclass(frozen=True)
class DiffStats:
    old_rows: int
    new_rows: int
    added: int
    removed: int
    weight_changed: int
    top1_changed: int
    major_top1_changed: int
    keys: int
    weight_dropped_half: int


def _materialize(db_path: Path) -> tuple[Path, Path | None]:
    if db_path.suffix == ".gz":
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        try:
            with gzip.open(db_path, "rb") as src:
                shutil.copyfileobj(src, tmp)
        finally:
            tmp.close()
        return Path(tmp.name), Path(tmp.name)
    return db_path, None


def load_rows(db_path: Path) -> dict[tuple[str, str], int]:
    path, temp = _materialize(db_path)
    try:
        con = sqlite3.connect(path)
        try:
            tables = [
                r[0] for r in con.execute(
                    "select name from sqlite_master where type='table' and name like 'tbl_%' order by name"
                )
            ]
            rows: dict[tuple[str, str], int] = {}
            for table in tables:
                for key, value, weight in con.execute(f'select key, value, weight from "{table}"'):
                    k = (str(key), str(value))
                    w = int(weight or 0)
                    if w > rows.get(k, -1):
                        rows[k] = w
            return rows
        finally:
            con.close()
    finally:
        if temp is not None:
            temp.unlink(missing_ok=True)


def top1_by_key(rows: dict[tuple[str, str], int]) -> dict[str, tuple[str, int]]:
    top: dict[str, tuple[str, int]] = {}
    for (key, word), weight in rows.items():
        cur = top.get(key)
        if cur is None or (weight, cur[0]) > (cur[1], word):
            top[key] = (word, weight)
    return top


def load_hotword_keys(db_path: Path) -> set[tuple[str, str]]:
    """从含 `hotword_batches` 表的白霜基线库读取热词 (key, value) 集合。"""
    path, temp = _materialize(db_path)
    try:
        con = sqlite3.connect(path)
        try:
            tables = {
                r[0] for r in con.execute("select name from sqlite_master where type='table'")
            }
            if "hotword_batches" not in tables:
                return set()
            return {
                (str(key), str(value))
                for key, value in con.execute("select key, value from hotword_batches")
            }
        finally:
            con.close()
    finally:
        if temp is not None:
            temp.unlink(missing_ok=True)


def compute_diff(
    old: dict[tuple[str, str], int],
    new: dict[tuple[str, str], int],
    *,
    major_top1_min_weight: int = DEFAULT_MAJOR_TOP1_MIN_WEIGHT,
    ignore_dropped: set[tuple[str, str]] | None = None,
) -> tuple[DiffStats, list, list, list, list]:
    old_keys, new_keys = set(old), set(new)
    added = sorted(new_keys - old_keys, key=lambda k: (-new[k], k[0], k[1]))
    removed = sorted(old_keys - new_keys, key=lambda k: (-old[k], k[0], k[1]))
    changed = [
        (k, old[k], new[k]) for k in old_keys & new_keys if old[k] != new[k]
    ]
    changed.sort(key=lambda item: (-abs(item[2] - item[1]), -item[1], item[0]))
    old_top = top1_by_key(old)
    new_top = top1_by_key(new)
    top1_changed = []
    major_top1_changed = []
    for key in sorted(set(old_top) | set(new_top)):
        o = old_top.get(key)
        n = new_top.get(key)
        if o is None or n is None or o[0] == n[0]:
            continue
        item = (key, o, n)
        top1_changed.append(item)
        # 只有“新 Top1 比旧 Top1 更重”的抢占才算回归；旧热词降权后让位给原常用词是修复。
        if o[1] >= major_top1_min_weight and n[1] > o[1]:
            major_top1_changed.append(item)
    top1_changed.sort(key=lambda item: (item[0],))
    major_top1_changed.sort(key=lambda item: (-item[1][1], item[0]))
    ignored = ignore_dropped or set()
    dropped_half = [
        (k, o, n) for k, o, n in changed
        if o > 0 and n < o * 0.5 and k not in ignored
    ]
    stats = DiffStats(
        old_rows=len(old),
        new_rows=len(new),
        added=len(added),
        removed=len(removed),
        weight_changed=len(changed),
        top1_changed=len(top1_changed),
        major_top1_changed=len(major_top1_changed),
        keys=len(new_top),
        weight_dropped_half=len(dropped_half),
    )
    return stats, added, removed, changed, top1_changed, major_top1_changed


def evaluate_guards(
    stats: DiffStats,
    *,
    max_removed_abs: int = 500,
    max_removed_ratio: float = 0.002,
    max_added_abs: int = 30_000,
    max_added_ratio: float = 0.05,
    max_top1_changed_abs: int = 500,
    max_top1_changed_ratio: float = 0.002,
    max_major_top1_changed: int = DEFAULT_MAX_MAJOR_TOP1_CHANGED,
    max_weight_dropped_half: int = 200,
) -> list[str]:
    failures: list[str] = []
    old = max(1, stats.old_rows)
    keys = max(1, stats.keys)
    if max_removed_abs and stats.removed > max_removed_abs:
        failures.append(f"删除词条 {stats.removed} > 上限 {max_removed_abs}")
    if max_removed_ratio and stats.removed / old > max_removed_ratio:
        failures.append(f"删除比例 {stats.removed / old:.4%} > 上限 {max_removed_ratio:.4%}")
    if max_added_abs and stats.added > max_added_abs:
        failures.append(f"新增词条 {stats.added} > 上限 {max_added_abs}")
    if max_added_ratio and stats.added / old > max_added_ratio:
        failures.append(f"新增比例 {stats.added / old:.4%} > 上限 {max_added_ratio:.4%}")
    if max_top1_changed_abs and stats.top1_changed > max_top1_changed_abs:
        failures.append(f"同键 Top1 变更 {stats.top1_changed} > 上限 {max_top1_changed_abs}")
    if max_top1_changed_ratio and stats.top1_changed / keys > max_top1_changed_ratio:
        failures.append(
            f"同键 Top1 变更比例 {stats.top1_changed / keys:.4%} > 上限 {max_top1_changed_ratio:.4%}"
        )
    if max_major_top1_changed and stats.major_top1_changed > max_major_top1_changed:
        failures.append(
            f"高权重 Top1 变更 {stats.major_top1_changed} > 上限 {max_major_top1_changed}"
        )
    if max_weight_dropped_half and stats.weight_dropped_half > max_weight_dropped_half:
        failures.append(f"降权超过 50% 的词条 {stats.weight_dropped_half} > 上限 {max_weight_dropped_half}")
    return failures


def render_report(
    old_name: str,
    new_name: str,
    stats: DiffStats,
    added: list[tuple[tuple[str, str], int]],
    removed: list[tuple[tuple[str, str], int]],
    changed: list[tuple[tuple[str, str], int, int]],
    top1_changed: list,
    major_top1_changed: list,
    failures: list[str],
    *,
    major_top1_min_weight: int = DEFAULT_MAJOR_TOP1_MIN_WEIGHT,
) -> str:
    lines = [
        "# 词库 diff 评测报告",
        "",
        f"- 旧库：`{old_name}`（{stats.old_rows:,} 条）",
        f"- 新库：`{new_name}`（{stats.new_rows:,} 条）",
        f"- 净变化：{stats.new_rows - stats.old_rows:+,} 条；新增 {stats.added:,}，删除 {stats.removed:,}，权重变化 {stats.weight_changed:,}",
        f"- 同键 Top1 变更：{stats.top1_changed:,} / {stats.keys:,} keys（{stats.top1_changed / max(1, stats.keys):.4%}）",
        f"- 高权重 Top1 被更重候选改写（旧 Top1 权重 ≥{major_top1_min_weight}）：{stats.major_top1_changed:,}",
        f"- 降权 >50% 词条（已排除白霜热词重标定）：{stats.weight_dropped_half:,}",
        f"- 门禁结果：{'**FAIL**' if failures else '**PASS**'}",
        "",
    ]
    if failures:
        lines += ["## 门禁失败项", ""] + [f"- {f}" for f in failures] + [""]
    lines += ["## 高权重 Top1 变更（旧 Top1 权重 ≥" + str(major_top1_min_weight) + "）", ""]
    if major_top1_changed:
        lines += ["| 键 | 旧 Top1 | 新 Top1 |", "|---|---|---|"]
        for key, (ow, ow_w), (nw, nw_w) in major_top1_changed[:40]:
            lines.append(f"| {key} | {ow} ({ow_w}) | {nw} ({nw_w}) |")
    else:
        lines.append("无")
    lines += ["", "## 新增词条（按权重前 40）", ""]
    if added:
        lines += ["| 键 | 词 | 权重 |", "|---|---|---:|"]
        for (key, word), weight in added[:40]:
            lines.append(f"| {key} | {word} | {weight} |")
    else:
        lines.append("无")
    lines += ["", "## 删除词条（按旧权重前 40）", ""]
    if removed:
        lines += ["| 键 | 词 | 旧权重 |", "|---|---|---:|"]
        for (key, word), weight in removed[:40]:
            lines.append(f"| {key} | {word} | {weight} |")
    else:
        lines.append("无")
    lines += ["", "## 权重变化（绝对变化前 40）", ""]
    if changed:
        lines += ["| 键 | 词 | 旧权重 | 新权重 | 变化 |", "|---|---|---:|---:|---:|"]
        for (key, word), old_w, new_w in changed[:40]:
            lines.append(f"| {key} | {word} | {old_w} | {new_w} | {new_w - old_w:+} |")
    else:
        lines.append("无")
    lines += ["", "## 同键 Top1 变更（前 40）", ""]
    if top1_changed:
        lines += ["| 键 | 旧 Top1 | 新 Top1 |", "|---|---|---|"]
        for key, (ow, ow_w), (nw, nw_w) in top1_changed[:40]:
            lines.append(f"| {key} | {ow} ({ow_w}) | {nw} ({nw_w}) |")
    else:
        lines.append("无")
    lines.append("")
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--old-db", required=True)
    ap.add_argument("--new-db", required=True)
    ap.add_argument("--report", required=True)
    ap.add_argument("--max-removed-abs", type=int, default=500)
    ap.add_argument("--max-removed-ratio", type=float, default=0.002)
    ap.add_argument("--max-added-abs", type=int, default=30_000)
    ap.add_argument("--max-added-ratio", type=float, default=0.05)
    ap.add_argument("--max-top1-changed-abs", type=int, default=500)
    ap.add_argument("--max-top1-changed-ratio", type=float, default=0.002)
    ap.add_argument("--major-top1-min-weight", type=int, default=DEFAULT_MAJOR_TOP1_MIN_WEIGHT)
    ap.add_argument("--max-major-top1-changed", type=int, default=DEFAULT_MAX_MAJOR_TOP1_CHANGED)
    ap.add_argument("--max-weight-dropped-half", type=int, default=200)
    ap.add_argument("--hotword-base", default=None,
                    help="含 hotword_batches 的白霜基线库；其中热词的降权不计入 dropped50")
    args = ap.parse_args()

    old_path, new_path = Path(args.old_db), Path(args.new_db)
    old = load_rows(old_path)
    new = load_rows(new_path)
    ignore_dropped = load_hotword_keys(Path(args.hotword_base)) if args.hotword_base else None
    stats, added_keys, removed_keys, changed, top1_changed, major_top1_changed = compute_diff(
        old, new,
        major_top1_min_weight=args.major_top1_min_weight,
        ignore_dropped=ignore_dropped,
    )
    failures = evaluate_guards(
        stats,
        max_removed_abs=args.max_removed_abs,
        max_removed_ratio=args.max_removed_ratio,
        max_added_abs=args.max_added_abs,
        max_added_ratio=args.max_added_ratio,
        max_top1_changed_abs=args.max_top1_changed_abs,
        max_top1_changed_ratio=args.max_top1_changed_ratio,
        max_major_top1_changed=args.max_major_top1_changed,
        max_weight_dropped_half=args.max_weight_dropped_half,
    )
    added = [(k, new[k]) for k in added_keys]
    removed = [(k, old[k]) for k in removed_keys]
    report = render_report(
        old_path.name,
        new_path.name,
        stats,
        added,
        removed,
        changed,
        top1_changed,
        major_top1_changed,
        failures,
        major_top1_min_weight=args.major_top1_min_weight,
    )
    report_path = Path(args.report)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(report, encoding="utf-8")
    print(
        f"lexicon diff: old={stats.old_rows:,} new={stats.new_rows:,} "
        f"added={stats.added:,} removed={stats.removed:,} "
        f"weight_changed={stats.weight_changed:,} top1_changed={stats.top1_changed:,} "
        f"major_top1={stats.major_top1_changed:,} dropped50={stats.weight_dropped_half:,} -> {report_path}"
    )
    if failures:
        print("lexicon diff gate FAIL:\n- " + "\n- ".join(failures))
        return 1
    print("lexicon diff gate PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())