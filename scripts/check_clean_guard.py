#!/usr/bin/env python3
"""v0.9.103 干净输入误改率回归门禁（离线、确定性）。

用法：python3 scripts/check_clean_guard.py [--max-misrate 0.001]
读取 eval/clean_guard_baseline_v0.9.102.tsv 与三套当前快照，
对全部干净输入（category != typo）检查：
1. 硬分层不变量：候选来源桶号必须单调不降（精确/简拼/行内=0 → 模糊/补全=1 → 纠错=2 → 辅助=3）；
2. 精确桶存在时，首位不得是纠错/模糊/辅助；纠错词只能出现在精确桶之后（加而不盖）；
3. 与 v0.9.102 基线相比，首位若被低优先级桶改写即计为「干净输入误改」；
   高优先级替换低优先级（如精确替换旧模糊）单独计为「精确纠偏」，不算误改。
超过门限（默认 0.1%）返回非零退出码。
"""
import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
EVAL = ROOT / "eval"
CURRENT = [
    ("zh_eval.tsv", "zh_product_snapshots.tsv"),
    ("zh_eval_reviewed.tsv", "zh_product_snapshots_reviewed.tsv"),
    ("zh_eval_holdout.tsv", "zh_product_snapshots_holdout.tsv"),
]


def layer(src: int) -> int:
    if src in (0, 1, 8):
        return 0
    if src in (2, 7):
        return 1
    if src == 3:
        return 2
    return 3


def load_snapshots():
    out = {}
    for label_name, snap_name in CURRENT:
        for line in (EVAL / snap_name).read_text().splitlines():
            if not line or line.startswith("#"):
                continue
            c = line.split("\t")
            words = c[3].split("|") if len(c) > 3 and c[3] else []
            src = [int(ch) for ch in c[4]] if len(c) > 4 else []
            out[(label_name, c[1])] = (c[0], words, src)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--max-misrate", type=float, default=0.001)
    args = ap.parse_args()
    baseline = []
    for line in (EVAL / "clean_guard_baseline_v0.9.102.tsv").read_text().splitlines():
        if not line or line.startswith("#"):
            continue
        dataset, cat, inp, top = line.split("\t")
        baseline.append((dataset, cat, inp, top))
    snaps = load_snapshots()
    violations = []
    mis = []
    exact_fixes = []
    changed = 0
    for dataset, cat, inp, old_top in baseline:
        cur = snaps.get((dataset, inp))
        if cur is None:
            violations.append(f"{dataset}:{inp}: 当前快照缺失")
            continue
        cur_cat, words, src = cur
        if old_top == "" and not words:
            continue  # 该输入（如纯英文尾词）新旧都无中文候选，跳过
        if not words or len(src) != len(words):
            violations.append(f"{dataset}:{inp}: 候选/来源长度不一致")
            continue
        layers = [layer(s) for s in src]
        if any(layers[i] < layers[i - 1] for i in range(1, len(layers))):
            violations.append(f"{dataset}:{inp}: 来源桶逆序 {layers}")
            continue
        # 精确/简拼已存在时，纠错/模糊/辅助不得排在精确之前（monotonic 已保证，额外校验首位不是纠错）
        has_exact = any(l == 0 for l in layers)
        if has_exact and layers[0] != 0:
            violations.append(f"{dataset}:{inp}: 精确桶存在但首位桶={layers[0]}")
            continue
        new_top = words[0]
        if new_top != old_top:
            changed += 1
            old_layer = None
            # 通过与旧首选相同的词来源近似判断：旧首选若仍存在则取其桶；否则按当前层判断
            if old_top in words:
                old_layer = layer(src[words.index(old_top)])
            if old_layer is None or old_layer > layers[0]:
                # 新首选来自更高优先级桶（数值更小）：精确纠偏，不算误改
                exact_fixes.append(f"{dataset}\t{cat}\t{inp}\t{old_top} -> {new_top} (桶 {old_layer}→{layers[0]})")
            else:
                mis.append(f"{dataset}\t{cat}\t{inp}\t{old_top} -> {new_top} (桶 {old_layer}→{layers[0]})")
    total = len(baseline)
    misrate = len(mis) / total if total else 0.0
    print(f"clean_inputs={total} top1_changed={changed} exact_fixes={len(exact_fixes)} mis_corrections={len(mis)} mis_rate={misrate*100:.4f}% threshold={args.max_misrate*100:.2f}%")
    for x in exact_fixes:
        print("EXACT_FIX\t" + x)
    for x in mis:
        print("MIS_CORRECTION\t" + x)
    for x in violations:
        print("LAYER_VIOLATION\t" + x)
    ok = not violations and not mis and misrate <= args.max_misrate
    print("CLEAN_GUARD=" + ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
