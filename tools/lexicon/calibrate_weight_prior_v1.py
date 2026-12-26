#!/usr/bin/env python3
"""v0.9.205: 静态权重—wordfreq Zipf 校准审计与参考曲线。

不直接改词库权重：当前词条权重由 rime-frost 基础库、项目类别先验、Qwen 离线
校准等多源合并，直接替换会破坏既有首选评测。本脚本用公开的 wordfreq 中文
Zipf（wordfreq==3.1.1）作为外部参照，量化当前整数权重与词概率的对齐程度，
并生成单调参考曲线与审计报告，供后续词库重建与融合先验校准使用。

用法（仓库根目录）:
  python3 tools/lexicon/calibrate_weight_prior_v1.py
  python3 tools/lexicon/calibrate_weight_prior_v1.py --check
"""
from __future__ import annotations

import argparse
import gzip
import math
import shutil
import sqlite3
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DB = ROOT / "tools/lexicon/msime-pinyin.full.db.gz"
DEFAULT_TSV = ROOT / "tools/lexicon/weight_prior_calibration_v1.tsv"
DEFAULT_REPORT = ROOT / "tools/lexicon/WEIGHT_CALIBRATION_AUDIT_V1.md"
BIN_WIDTH = 0.5
MIN_COVERAGE = 0.90


def pava_isotonic(ys: list[float], weights: list[float]) -> list[float]:
    """保序回归：返回非递减拟合值，权重为每个点的样本数。"""
    if len(ys) != len(weights) or not ys:
        raise ValueError("ys/weights 长度不一致或为空")
    blocks: list[list[float]] = []  # [start, end, sum_w, sum_wy]
    for i, (y, w) in enumerate(zip(ys, weights)):
        if w <= 0:
            raise ValueError("权重必须为正")
        blocks.append([float(i), float(i + 1), float(w), float(w * y)])
        while len(blocks) >= 2 and blocks[-2][3] / blocks[-2][2] > blocks[-1][3] / blocks[-1][2]:
            right = blocks.pop()
            left = blocks.pop()
            blocks.append([left[0], right[1], left[2] + right[2], left[3] + right[3]])
    out = [0.0] * len(ys)
    for start, end, sw, swy in blocks:
        value = swy / sw
        for i in range(int(start), int(end)):
            out[i] = value
    return out


def fit_knots(points: list[tuple[float, float]], width: float = BIN_WIDTH):
    """按 log1p(weight) 等宽分箱，输出 (mean_x, isotonic_zipf, n) 单调节点。"""
    bins: dict[int, list[tuple[float, float]]] = {}
    for x, y in points:
        bins.setdefault(math.floor(x / width), []).append((x, y))
    xs: list[float] = []
    ys: list[float] = []
    ws: list[float] = []
    for b in sorted(bins):
        arr = bins[b]
        xs.append(sum(p[0] for p in arr) / len(arr))
        ys.append(sum(p[1] for p in arr) / len(arr))
        ws.append(float(len(arr)))
    iso = pava_isotonic(ys, ws)
    return list(zip(xs, iso, ws))


def interpolate_knots(knots, weight: float) -> float:
    x = math.log1p(max(0.0, weight))
    xs = [k[0] for k in knots]
    if x <= xs[0]:
        return knots[0][1]
    if x >= xs[-1]:
        return knots[-1][1]
    for i in range(len(knots) - 1):
        if xs[i] <= x <= xs[i + 1]:
            t = (x - xs[i]) / (xs[i + 1] - xs[i])
            return knots[i][1] + t * (knots[i + 1][1] - knots[i][1])
    return knots[-1][1]


def _rank(values: list[float]) -> list[float]:
    order = sorted(range(len(values)), key=lambda i: values[i])
    ranks = [0.0] * len(values)
    i = 0
    while i < len(order):
        j = i + 1
        while j < len(order) and values[order[j]] == values[order[i]]:
            j += 1
        avg = (i + j - 1) / 2.0 + 1.0
        for k in range(i, j):
            ranks[order[k]] = avg
        i = j
    return ranks


def spearman(xs: list[float], ys: list[float]) -> float:
    """无第三方依赖的 Spearman 秩相关（平均秩处理并列）。"""
    if len(xs) != len(ys) or len(xs) < 2:
        return 0.0
    rx, ry = _rank(xs), _rank(ys)
    mx = sum(rx) / len(rx)
    my = sum(ry) / len(ry)
    num = sum((a - mx) * (b - my) for a, b in zip(rx, ry))
    den = math.sqrt(sum((a - mx) ** 2 for a in rx) * sum((b - my) ** 2 for b in ry))
    return num / den if den else 0.0


def load_weight_rows(db_gz: Path) -> dict[str, int]:
    with tempfile.TemporaryDirectory(prefix="milanime-cal-") as td:
        db_path = Path(td) / "full.db"
        with gzip.open(db_gz, "rb") as src, open(db_path, "wb") as dst:
            shutil.copyfileobj(src, dst)
        con = sqlite3.connect(db_path)
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%'"
        )]
        best: dict[str, int] = {}
        for table in tables:
            for word, weight in con.execute(f'SELECT value, weight FROM "{table}" WHERE weight > 0'):
                if not word or len(word) > 12:
                    continue
                if weight > best.get(word, 0):
                    best[word] = int(weight)
        con.close()
    return best


def collect_points(rows: dict[str, int]):
    from wordfreq import zipf_frequency

    points: list[tuple[float, float]] = []
    unpriced: list[tuple[str, int, float]] = []
    for word, weight in rows.items():
        zipf = zipf_frequency(word, "zh")
        if zipf <= 0:
            unpriced.append((word, weight, zipf))
            continue
        points.append((math.log1p(weight), float(zipf), weight, word))  # type: ignore[arg-type]
    return points, unpriced


def run(db_gz: Path, out_tsv: Path, report: Path):
    rows = load_weight_rows(db_gz)
    points, unpriced = collect_points(rows)
    if not rows:
        raise RuntimeError("词库为空")
    coverage = len(points) / len(rows)
    if coverage < MIN_COVERAGE:
        raise RuntimeError(f"wordfreq 覆盖率过低: {coverage:.3%}")
    xy = [(p[0], p[1]) for p in points]
    knots = fit_knots(xy)
    # 整体拟合误差：用节点插值对照所有有 wordfreq 统计的词。
    errs = [abs(interpolate_knots(knots, p[2]) - p[1]) for p in points]
    mean_abs = sum(errs) / len(errs)
    xs = [p[0] for p in points]
    ys = [p[1] for p in points]
    rho = spearman(xs, ys)
    out_tsv.parent.mkdir(parents=True, exist_ok=True)
    with out_tsv.open("w", encoding="utf-8") as f:
        f.write("# v0.9.205 weight -> wordfreq(zh) Zipf monotone calibration reference\n")
        f.write("# x=ln(1+weight) bin center (width 0.5) after PAVA isotonic regression; not auto-applied to runtime weights\n")
        f.write("log1p_weight\tcalibrated_zipf\tbin_entries\n")
        for x, y, n in knots:
            f.write(f"{x:.6f}\t{y:.6f}\t{int(n)}\n")
    from wordfreq import zipf_frequency
    hi = sorted(points, key=lambda p: p[2], reverse=True)[:12]
    report.parent.mkdir(parents=True, exist_ok=True)
    with report.open("w", encoding="utf-8") as f:
        f.write("# 静态权重校准审计 v1（v0.9.205）\n\n")
        f.write("参照数据：`wordfreq==3.1.1` 中文 Zipf（`zipf_frequency(word, 'zh')`）。\n")
        f.write("当前词库权重是 rime-frost 基础权重、项目类别先验、Qwen 离线校准等多源合并值；")
        f.write("本审计只做外部参照测量与单调参考曲线，不直接覆盖已通过评测的静态排序。\n\n")
        f.write("## 汇总\n\n")
        f.write(f"- 词库唯一词形：**{len(rows):,}**；wordfreq 有统计：**{len(points):,}**（覆盖率 **{coverage:.2%}**）。\n")
        f.write(f"- `ln(1+weight)` 与 Zipf 的 Spearman 秩相关：**{rho:.4f}**。\n")
        f.write(f"- 单调 PAVA 参考曲线的平均绝对 Zipf 残差：**{mean_abs:.4f}** Zipf（约 {mean_abs * math.log(10):.3f} nat）。\n")
        f.write(f"- 分箱数：**{len(knots)}**（`ln(1+weight)` 等宽 0.5，尾箱按保序回归合并）。\n\n")
        f.write("## 高频锚点（参考曲线预测 vs wordfreq）\n\n")
        f.write("| 词 | 当前权重 | 预测 Zipf | 实际 Zipf |\n|---|---:|---:|---:|\n")
        for _, _, weight, word in hi:
            f.write(f"| {word} | {weight:,} | {interpolate_knots(knots, weight):.2f} | {zipf_frequency(word, 'zh'):.2f} |\n")
        f.write("\n## 结论\n\n")
        f.write("- 当前权重与外部 Zipf 方向一致但噪声较大，不能把单个词频源的 Zipf 直接当作权威真值覆盖众包/领域权重。\n")
        f.write("- 运行时统一打分继续使用 `ln(1+weight)` 作为 Laplace 平滑对数先验；新增用户证据采用 Dirichlet–多项贝叶斯因子，")
        f.write("上下文采用同量纲对数证据，避免对用户累计再取 log10。\n")
        f.write("- 后续重建词库时可用该参考曲线做新词/低置信词的先验校准门禁，而不是全局重排已评测的静态首选。\n")
    return {
        "unique": len(rows),
        "covered": len(points),
        "coverage": coverage,
        "spearman": rho,
        "mean_abs_zipf": mean_abs,
        "knots": len(knots),
        "unpriced": len(unpriced),
    }


def check_outputs(tsv: Path, report: Path):
    assert tsv.exists() and report.exists(), "校准审计产物缺失"
    ys: list[float] = []
    for line in tsv.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#") or line.startswith("log1p_weight"):
            continue
        parts = line.split("\t")
        assert len(parts) == 3
        ys.append(float(parts[1]))
    assert len(ys) >= 10, "校准节点过少"
    assert all(b >= a - 1e-12 for a, b in zip(ys, ys[1:])), "校准曲线必须单调非降"
    return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", type=Path, default=DEFAULT_DB)
    ap.add_argument("--out", type=Path, default=DEFAULT_TSV)
    ap.add_argument("--report", type=Path, default=DEFAULT_REPORT)
    ap.add_argument("--check", action="store_true", help="只校验已生成产物")
    args = ap.parse_args()
    if args.check:
        check_outputs(args.out, args.report)
        print("weight calibration audit: OK")
        return
    stats = run(args.db, args.out, args.report)
    check_outputs(args.out, args.report)
    print("weight calibration audit: OK", stats)


if __name__ == "__main__":
    main()