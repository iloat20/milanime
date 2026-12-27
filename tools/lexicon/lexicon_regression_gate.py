#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""词库发布回归门禁：固定热词生存集 + 同音保护集 + zh_eval 指标 + 位移计数。

每次词库重建/上游同步后运行（rebuild-lexicon.sh 末尾自动执行），检查：
  1. 热词生存集：指定热词在对应全拼键的实际名次 <= 允许最差排名；
  2. 同音保护集：既有常用词（权重 >=200）仍为同键 Top1，挑战热词不得上位；
  3. zh_eval：Top1/Top5/Top8 命中率、noise@8、繁体率、生僻字率；
  4. 可选 --old-db：记录 Top1 位移数（总体 + 高权重 Top1 被改写数）。

用法：
  python3 tools/lexicon/lexicon_regression_gate.py \
      --db tools/lexicon/msime-pinyin.full.db.gz \
      --report docs/LEXICON_REGRESSION_2.4.25.md \
      --old-db /path/to/old-full.db.gz
"""
from __future__ import annotations

import argparse
import collections
import gzip
import json
import shutil
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import eval_lexicon_quality as evalq  # noqa: E402
import lexicon_diff_gate as diffgate  # noqa: E402

REG_DIR = ROOT / "tools/lexicon/regression"
SURVIVAL_PATH = REG_DIR / "hotword_survival.tsv"
PROTECT_PATH = REG_DIR / "homophone_protect.tsv"
DEFAULT_EVAL = ROOT / "eval/lexicon_quality_v1.tsv"
DEFAULT_LEVEL1 = ROOT / "tools/lexicon/level1_3500.tsv"
EXT_RANGE = evalq.EXT_RANGE


def load_survival(path: Path) -> list[tuple[str, str, int]]:
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        cols = line.split("\t")
        rows.append((cols[0].strip(), cols[1].strip(), int(cols[2]) if len(cols) > 2 and cols[2].strip() else 5))
    return rows


def load_protect(path: Path) -> list[tuple[str, str, str]]:
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        cols = line.split("\t")
        rows.append((cols[0].strip(), cols[1].strip(), cols[2].strip()))
    return rows


def materialize(db_path: Path) -> tuple[Path, Path | None]:
    if db_path.suffix == ".gz":
        tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        try:
            with gzip.open(db_path, "rb") as src:
                shutil.copyfileobj(src, tmp)
        finally:
            tmp.close()
        return Path(tmp.name), Path(tmp.name)
    return db_path, None


def ranked_rows(db: Path, keys: set[str]) -> dict[str, list[tuple[str, int]]]:
    raw = evalq._fetch_rows(str(db), keys)
    out: dict[str, list[tuple[str, int]]] = {}
    for key in keys:
        rows = sorted(raw.get(key, []), key=lambda r: (-int(r[2]), str(r[0])))
        out[key] = [(str(r[0]), int(r[2])) for r in rows]
    return out


def compute_rare_rate(ranked: dict[str, list[tuple[str, int]]], keys: set[str], level1: set[str]) -> tuple[float, int, int]:
    total = rare = 0
    for key in keys:
        for word, _weight in ranked.get(key, [])[:8]:
            total += 1
            if any((ch not in level1 and not ("\u4e00" <= ch <= "\u9fff")) or EXT_RANGE.search(word) for ch in word):
                rare += 1
            elif len(word) == 1 and word not in level1:
                rare += 1
            elif any(ch not in level1 for ch in word):
                rare += 1
    return (rare / total if total else 0.0), rare, total


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--eval", default=str(DEFAULT_EVAL))
    ap.add_argument("--level1", default=str(DEFAULT_LEVEL1))
    ap.add_argument("--survival", default=str(SURVIVAL_PATH))
    ap.add_argument("--protect", default=str(PROTECT_PATH))
    ap.add_argument("--old-db", default=None)
    ap.add_argument("--report", default=None)
    ap.add_argument("--min-top1", type=float, default=0.93)
    ap.add_argument("--min-top5", type=float, default=0.98)
    ap.add_argument("--max-noise8", type=float, default=0.05)
    ap.add_argument("--max-rare-rate", type=float, default=0.05)
    ap.add_argument("--max-top1-changed", type=int, default=120)
    ap.add_argument("--max-major-top1-changed", type=int, default=10)
    args = ap.parse_args()

    db_path = Path(args.db)
    db, temp = materialize(db_path)
    try:
        cases = evalq.load_eval(args.eval)
        level1 = evalq.load_level1_chars(args.level1)
        eval_result = evalq.evaluate(str(db), cases, args.level1)

        survival = load_survival(Path(args.survival))
        protect = load_protect(Path(args.protect))
        fixed_keys = {key for _w, key, _r in survival} | {key for _p, _c, key in protect}
        eval_keys = {c.input_key for c in cases}
        expected_keys = {evalq.canonical_key(c.expected) for c in cases if evalq.canonical_key(c.expected)}
        ranked = ranked_rows(db, fixed_keys | eval_keys | expected_keys)

        survival_rows = []
        survival_fail = []
        for word, key, max_rank in survival:
            words = [w for w, _wt in ranked.get(key, [])]
            rank = words.index(word) + 1 if word in words else None
            ok = rank is not None and rank <= max_rank
            survival_rows.append((word, key, rank, max_rank, ok))
            if not ok:
                survival_fail.append(f"热词 {word}（{key}）名次 {rank or '缺失'} > 允许 {max_rank}")

        protect_rows = []
        protect_fail = []
        for protected, challenger, key in protect:
            top = ranked.get(key, [])[:5]
            words = [w for w, _wt in top]
            p_rank = words.index(protected) + 1 if protected in words else None
            c_rank = words.index(challenger) + 1 if challenger in words else None
            ok = p_rank == 1 and (c_rank is None or c_rank > 1)
            protect_rows.append((protected, challenger, key, p_rank, c_rank, ok))
            if not ok:
                protect_fail.append(
                    f"同音保护失败 {key}：{protected}={p_rank or '缺失'}，{challenger}={c_rank or '缺失'}"
                )

        rare_rate, rare_n, rare_total = compute_rare_rate(ranked, eval_keys | expected_keys, level1)

        displacement = None
        displacement_fail = []
        if args.old_db:
            old = diffgate.load_rows(Path(args.old_db))
            new = diffgate.load_rows(db_path)
            st, _a, _r, _c, top1_changed, major = diffgate.compute_diff(old, new)
            displacement = {
                "old_rows": st.old_rows, "new_rows": st.new_rows,
                "top1_changed": st.top1_changed, "major_top1_changed": st.major_top1_changed,
                "keys": st.keys, "sample": top1_changed[:20],
            }
            if st.top1_changed > args.max_top1_changed:
                displacement_fail.append(f"Top1 位移 {st.top1_changed} > 上限 {args.max_top1_changed}")
            if st.major_top1_changed > args.max_major_top1_changed:
                displacement_fail.append(
                    f"高权重 Top1 位移 {st.major_top1_changed} > 上限 {args.max_major_top1_changed}"
                )

        failures: list[str] = []
        if eval_result["top1_rate"] < args.min_top1:
            failures.append(f"词库质量评测 Top1 {eval_result['top1_rate']:.4f} < {args.min_top1:.4f}")
        if eval_result["top5_rate"] < args.min_top5:
            failures.append(f"词库质量评测 Top5 {eval_result['top5_rate']:.4f} < {args.min_top5:.4f}")
        if eval_result["noise_at_8_rate"] > args.max_noise8:
            failures.append(f"noise@8 {eval_result['noise_at_8_rate']:.4f} > {args.max_noise8:.4f}")
        if rare_rate > args.max_rare_rate:
            failures.append(f"生僻字率 {rare_rate:.4f} > {args.max_rare_rate:.4f}")
        failures += survival_fail + protect_fail + displacement_fail

        lines = [
            "# 词库回归门禁报告",
            "",
            f"- 词库：`{db_path.name}`",
            f"- 结果：{'**FAIL**' if failures else '**PASS**'}",
            "",
            "## 指标",
            "",
            "| 指标 | 数值 |",
            "|---|---:|",
            f"| 词库质量评测用例数 | {eval_result['total']} |",
            f"| Top1 命中率 | {eval_result['top1_rate']:.4f}（{eval_result['top1']}/{eval_result['total']}） |",
            f"| Top5 命中率 | {eval_result['top5_rate']:.4f}（{eval_result['top5']}/{eval_result['total']}） |",
            f"| Top8 命中率 | {eval_result['top8_rate']:.4f}（{eval_result['top8']}/{eval_result['total']}） |",
            f"| noise@8 用例率 | {eval_result['noise_at_8_rate']:.4f}（{eval_result['noise_at_8_cases']} 条） |",
            f"| 繁体@8 用例率 | {eval_result['trad_at_8'] / max(1, eval_result['total']):.4f} |",
            f"| 生僻字率（Top8 槽位） | {rare_rate:.4f}（{rare_n}/{rare_total}） |",
        ]
        if displacement is not None:
            lines += [
                f"| Top1 位移数 | {displacement['top1_changed']} / {displacement['keys']} keys |",
                f"| 高权重 Top1 位移数 | {displacement['major_top1_changed']} |",
            ]
        lines += [
            "",
            "## 热词生存集",
            "",
            "| 词 | 键 | 实际名次 | 允许 | 结果 |",
            "|---|---|---:|---:|---|",
        ]
        for word, key, rank, max_rank, ok in survival_rows:
            lines.append(f"| {word} | {key} | {rank or '-'} | {max_rank} | {'PASS' if ok else 'FAIL'} |")
        lines += [
            "",
            "## 同音保护集",
            "",
            "| 受保护词 | 挑战热词 | 键 | 受保护名次 | 挑战名次 | 结果 |",
            "|---|---|---|---:|---:|---|",
        ]
        for protected, challenger, key, p_rank, c_rank, ok in protect_rows:
            lines.append(
                f"| {protected} | {challenger} | {key} | {p_rank or '-'} | {c_rank or '-'} | {'PASS' if ok else 'FAIL'} |"
            )
        if displacement is not None and displacement["sample"]:
            lines += ["", "## Top1 位移样例（前 20）", "", "| 键 | 旧 Top1 | 新 Top1 |", "|---|---|---|"]
            for key, (ow, ow_w), (nw, nw_w) in displacement["sample"]:
                lines.append(f"| {key} | {ow} ({ow_w}) | {nw} ({nw_w}) |")
        if failures:
            lines += ["", "## 失败项", ""] + [f"- {f}" for f in failures]
        lines.append("")

        if args.report:
            rp = Path(args.report)
            rp.parent.mkdir(parents=True, exist_ok=True)
            rp.write_text("\n".join(lines), encoding="utf-8")
        summary = {
            k: v for k, v in eval_result.items() if k != "misses_sample"
        }
        summary.update({
            "rare_char_rate": round(rare_rate, 4),
            "hotword_survival_pass": sum(1 for r in survival_rows if r[4]),
            "hotword_survival_total": len(survival_rows),
            "homophone_protect_pass": sum(1 for r in protect_rows if r[5]),
            "homophone_protect_total": len(protect_rows),
        })
        if displacement is not None:
            summary["top1_changed"] = displacement["top1_changed"]
            summary["major_top1_changed"] = displacement["major_top1_changed"]
        print("lexicon regression gate:", json.dumps(summary, ensure_ascii=False))
        if failures:
            print("FAIL:\n- " + "\n- ".join(failures))
            return 1
        print("lexicon regression gate PASS")
        return 0
    finally:
        if temp is not None:
            temp.unlink(missing_ok=True)


if __name__ == "__main__":
    raise SystemExit(main())
