#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""统一词频校准：把本地权重与 wordfreq 映射到同一条 Zipf 参考尺度。

v1 参考曲线来自 v0.9.205 全库（`weight_prior_calibration_v1.tsv`）：按
`ln(1+weight)` 分箱后做 PAVA 保序回归，节点为 (ln(1+weight), zipf)。
本模块给每个节点加一个极小的严格递增偏移（不改变排序和数值量级），
从而可逆地做 `weight <-> reference zipf` 双向插值。
"""

from __future__ import annotations

import bisect
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Sequence

DEFAULT_REFERENCE_PATH = Path(__file__).with_name("lexicon") / "weight_prior_calibration_v1.tsv"
DEFAULT_CATEGORY_REFERENCE_PATH = Path(__file__).with_name("lexicon") / "project_category_reference_v2.tsv"
DEFAULT_WORD_FREQ_REFERENCE_PATH = Path(__file__).with_name("lexicon") / "wordfreq_reference_v2.tsv"

# 统一参考尺度上的证据精度（等价于权重，不是类别乘数）。
# wordfreq 已先经全局等渗曲线映射到参考尺度；非项目基础词更可信，精度 3。
WORD_FREQ_PRECISION = 0.001
# 非项目基础词：rime-frost 原始权重按计数证据处理，精度 = min(8, weight/1000)。
# 这样高计数常用词保持本地语料主导，低计数词（77/436）的弱精度不会压过人工
# 人工 override 下限约束或同音校准，同时仍能与 wordfreq 在同一参考尺度竞争。
BASE_PRECISION = 8.0
BASE_PRECISION_COUNT_SCALE = 1_000.0
# 项目词：类别先验来自基线分位数校准，精度 8；rime-frost 原始权重按词频计数
# 提供与计数成比例的弱精度（上限 2），低权噪声（如 62）不会把项目常用短语拉低。
PROJECT_BASE_PRECISION = 2.0
PROJECT_BASE_COUNT_SCALE = 100_000.0
PROJECT_PRIOR_PRECISION = 8.0
CALIBRATED_PRECISION = 1.0
CATEGORY_FALLBACK_PRECISION = 1.0
PIN_PRECISION = 1_000_000.0

# 项目 pin 的参考锚点：与 v0.9.205 的 PROJECT_WEIGHT_CAP 对齐。
PROJECT_PIN_WEIGHT = 400_000
PROJECT_WEIGHT_CAP = 400_000
# 类别先验不再作为乘数：仅在 wordfreq 缺失时用同类别实测 Zipf 均值作回退先验。
CATEGORY_MIN_SAMPLES = 5
GLOBAL_UNKNOWN_ZIPF = 2.5


@dataclass(frozen=True)
class ReferenceScale:
    log_weights: tuple[float, ...]
    zipfs: tuple[float, ...]

    @classmethod
    def load(cls, path: Path | str = DEFAULT_REFERENCE_PATH) -> "ReferenceScale":
        path = Path(path)
        xs: list[float] = []
        zs: list[float] = []
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#") or line.startswith("log1p_weight"):
                continue
            parts = line.split("\t")
            if len(parts) < 2:
                continue
            xs.append(float(parts[0]))
            zs.append(float(parts[1]))
        if len(xs) < 2:
            raise ValueError(f"参考曲线节点不足: {path}")
        # PAVA 的平台段（多个相邻节点相同 Zipf）在反向映射时会形成权重断崖；
        # 把每个平台按相邻非平台节点做线性插值，得到严格递增、连续可逆的参考曲线。
        smoothed = list(zs)
        i = 0
        n = len(zs)
        while i < n:
            j = i
            while j + 1 < n and abs(zs[j + 1] - zs[i]) < 1e-9:
                j += 1
            if j > i:
                if i > 0 and j + 1 < n:
                    x0, x1 = xs[i - 1], xs[j + 1]
                    z0, z1 = zs[i - 1], zs[j + 1]
                    for k in range(i, j + 1):
                        t = (xs[k] - x0) / (x1 - x0) if x1 > x0 else 0.0
                        smoothed[k] = z0 + t * (z1 - z0)
                elif j + 1 < n:
                    x0, x1 = xs[i], xs[j + 1]
                    z0, z1 = zs[i], zs[j + 1]
                    for k in range(i, j + 1):
                        t = (xs[k] - x0) / (x1 - x0) if x1 > x0 else 0.0
                        smoothed[k] = z0 + t * (z1 - z0)
                else:
                    x0, x1 = xs[i - 1], xs[i]
                    z0, z1 = smoothed[i - 1], zs[i]
                    slope = (z1 - z0) / (x1 - x0) if x1 > x0 else 1e-5
                    if slope <= 0:
                        slope = 1e-5
                    for k in range(i, j + 1):
                        smoothed[k] = z0 + slope * (xs[k] - x0)
            i = j + 1
        strict: list[float] = []
        for v in smoothed:
            if strict and v <= strict[-1]:
                v = strict[-1] + 1e-7
            strict.append(v)
        return cls(tuple(xs), tuple(strict))

    def weight_to_zipf(self, weight: float) -> float:
        x = math.log1p(max(0.0, float(weight)))
        xs, zs = self.log_weights, self.zipfs
        if x <= xs[0]:
            return zs[0]
        if x >= xs[-1]:
            return zs[-1]
        lo, hi = 0, len(xs) - 1
        while lo + 1 < hi:
            mid = (lo + hi) // 2
            if xs[mid] <= x:
                lo = mid
            else:
                hi = mid
        span = xs[hi] - xs[lo]
        t = 0.0 if span <= 0 else (x - xs[lo]) / span
        return zs[lo] + t * (zs[hi] - zs[lo])

    def zipf_to_weight(self, zipf: float) -> int:
        z = float(zipf)
        xs, zs = self.log_weights, self.zipfs
        if z <= zs[0]:
            return max(1, int(round(math.expm1(xs[0]))))
        if z >= zs[-1]:
            return max(1, int(round(math.expm1(xs[-1]))))
        lo, hi = 0, len(zs) - 1
        while lo + 1 < hi:
            mid = (lo + hi) // 2
            if zs[mid] <= z:
                lo = mid
            else:
                hi = mid
        span = zs[hi] - zs[lo]
        t = 0.0 if span <= 0 else (z - zs[lo]) / span
        x = xs[lo] + t * (xs[hi] - xs[lo])
        return max(1, int(round(math.expm1(x))))

    def weight_to_reference(self, weight: float) -> float:
        return self.weight_to_zipf(weight)

    def reference_to_weight(self, zipf: float) -> int:
        return self.zipf_to_weight(zipf)


_DEFAULT_SCALE: ReferenceScale | None = None


def default_scale() -> ReferenceScale:
    global _DEFAULT_SCALE
    if _DEFAULT_SCALE is None:
        _DEFAULT_SCALE = ReferenceScale.load()
    return _DEFAULT_SCALE


def pooled_reference(evidence: Sequence[tuple[float, float]]) -> float | None:
    """按证据精度加权平均参考 Zipf；空证据返回 None。"""
    total_w = 0.0
    total = 0.0
    for z, precision in evidence:
        if precision <= 0:
            continue
        total += float(z) * float(precision)
        total_w += float(precision)
    if total_w <= 0:
        return None
    return total / total_w


@dataclass(frozen=True)
class WordfreqReference:
    """全局 wordfreq Zipf -> 统一参考 Zipf 等渗校准曲线（v0.9.205 基线）。"""

    wf_zipfs: tuple[float, ...]
    ref_zipfs: tuple[float, ...]

    @classmethod
    def load(cls, path: Path | str = DEFAULT_WORD_FREQ_REFERENCE_PATH) -> "WordfreqReference":
        path = Path(path)
        xs: list[float] = []
        zs: list[float] = []
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#") or line.startswith("wf_zipf\t"):
                continue
            parts = line.split("\t")
            if len(parts) < 2:
                continue
            xs.append(float(parts[0]))
            zs.append(float(parts[1]))
        if len(xs) < 2:
            raise ValueError(f"wordfreq 参考曲线节点不足: {path}")
        return cls(tuple(xs), tuple(zs))

    def calibrate(self, raw_zipf: float) -> float | None:
        z = float(raw_zipf)
        if z <= 0:
            return None
        xs, zs = self.wf_zipfs, self.ref_zipfs
        if z <= xs[0]:
            return zs[0]
        if z >= xs[-1]:
            return zs[-1]
        lo, hi = 0, len(xs) - 1
        while lo + 1 < hi:
            mid = (lo + hi) // 2
            if xs[mid] <= z:
                lo = mid
            else:
                hi = mid
        span = xs[hi] - xs[lo]
        t = 0.0 if span <= 0 else (z - xs[lo]) / span
        return zs[lo] + t * (zs[hi] - zs[lo])


_WORDFREQ_REFERENCE: WordfreqReference | None = None


def default_wordfreq_reference() -> WordfreqReference:
    global _WORDFREQ_REFERENCE
    if _WORDFREQ_REFERENCE is None:
        _WORDFREQ_REFERENCE = WordfreqReference.load()
    return _WORDFREQ_REFERENCE


def length_bucket(word: str) -> str:
    """项目类别参考曲线的词长分层：2 / 3 / 4+ 字。"""
    n = len(word)
    return str(n) if n <= 3 else "4+"


@dataclass(frozen=True)
class CategoryReference:
    """项目类别 (类别, 词长分层) -> 参考 Zipf 等渗曲线（v0.9.205 基线校准）。"""

    curves: dict[tuple[str, str], tuple[tuple[float, float], ...]]

    @classmethod
    def load(cls, path: Path | str = DEFAULT_CATEGORY_REFERENCE_PATH) -> "CategoryReference":
        path = Path(path)
        raw: dict[tuple[str, str], list[tuple[float, float]]] = {}
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#") or line.startswith("category\t"):
                continue
            parts = line.split("\t")
            if len(parts) < 4:
                continue
            key = (parts[0], parts[1])
            raw.setdefault(key, []).append((float(parts[2]), float(parts[3])))
        curves: dict[tuple[str, str], tuple[tuple[float, float], ...]] = {}
        for key, pts in raw.items():
            # 保证节点严格单调；同 x 仅保留最后值
            cleaned: list[tuple[float, float]] = []
            for x, y in sorted(pts):
                if cleaned and x <= cleaned[-1][0]:
                    continue
                if cleaned and y < cleaned[-1][1]:
                    y = cleaned[-1][1]
                cleaned.append((x, y))
            curves[key] = tuple(cleaned)
        return cls(curves)

    def _curve(self, category: str, bucket: str = "*") -> tuple[tuple[float, float], ...] | None:
        return self.curves.get((category, bucket)) or self.curves.get((category, "*"))

    def has(self, category: str, bucket: str = "*") -> bool:
        return self._curve(category, bucket) is not None

    def quantile(self, category: str, q: float, bucket: str = "*") -> float | None:
        """曲线 y 值的分位数（仅用于同词重复的类别先验粗比较）。"""
        curve = self._curve(category, bucket)
        if not curve:
            return None
        ys = sorted(y for _x, y in curve)
        q = min(1.0, max(0.0, q))
        pos = q * (len(ys) - 1)
        lo = int(pos)
        hi = min(len(ys) - 1, lo + 1)
        t = pos - lo
        return ys[lo] * (1 - t) + ys[hi] * t

    def median(self, category: str, bucket: str = "*") -> float | None:
        return self.quantile(category, 0.5, bucket)

    def global_median(self) -> float:
        vals = [
            ys[len(ys) // 2]
            for (category, bucket), pts in self.curves.items()
            if bucket == "*" and (ys := sorted(y for _x, y in pts))
        ]
        if not vals:
            vals = [
                ys[len(ys) // 2]
                for pts in self.curves.values()
                if (ys := sorted(y for _x, y in pts))
            ]
        if not vals:
            return GLOBAL_UNKNOWN_ZIPF
        vals.sort()
        return vals[len(vals) // 2]

    def calibrate(
        self,
        category: str,
        raw_zipf: float,
        category_zipf_values: Sequence[float] = (),
        bucket: str = "*",
    ) -> float | None:
        """把 wordfreq Zipf 经类别+词长等渗曲线映射到参考 Zipf。"""
        curve = self._curve(category, bucket)
        if not curve:
            return None
        z = float(raw_zipf)
        if z <= 0:
            return curve[0][1]
        if z <= curve[0][0]:
            return curve[0][1]
        if z >= curve[-1][0]:
            return curve[-1][1]
        lo, hi = 0, len(curve) - 1
        while lo + 1 < hi:
            mid = (lo + hi) // 2
            if curve[mid][0] <= z:
                lo = mid
            else:
                hi = mid
        x0, y0 = curve[lo]
        x1, y1 = curve[hi]
        t = 0.0 if x1 <= x0 else (z - x0) / (x1 - x0)
        return y0 + t * (y1 - y0)
