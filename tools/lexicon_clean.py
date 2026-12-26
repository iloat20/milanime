#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""词库清洗纯函数：源清单、规范化、一级字表、停用词、音节表。"""

from __future__ import annotations

import collections
import gzip
import hashlib
import json
import re
import sqlite3
import tempfile
import unicodedata
from pathlib import Path
from typing import Iterable, Sequence

try:
    from opencc import OpenCC
except Exception:  # pragma: no cover
    OpenCC = None

Row = collections.namedtuple("Row", "key jp value weight")
SourceRow = collections.namedtuple("SourceRow", "word pinyin category priority source_id")
TsvSource = collections.namedtuple("TsvSource", "id path license")
CalibratedSource = collections.namedtuple("CalibratedSource", "id path license")
CalibratedRow = collections.namedtuple("CalibratedRow", "word pinyin weight source_id")
WeightOverrideSource = collections.namedtuple("WeightOverrideSource", "id path license")
WeightOverrideRow = collections.namedtuple("WeightOverrideRow", "word pinyin weight source_id")
SourceLock = collections.namedtuple(
    "SourceLock", "base_db tsv_sources wordfreq_lang calibrated_sources override_sources", defaults=((), ())
)

HAN_BASIC = re.compile(r"^[\u4e00-\u9fff]+$")
_cc = None


def _opencc():
    global _cc
    if _cc is None:
        if OpenCC is None:
            raise RuntimeError("缺少 opencc-python-reimplemented，请先安装")
        _cc = OpenCC("t2s")
    return _cc


def _resolve(root: Path, raw: str) -> Path:
    p = Path(raw)
    return p if p.is_absolute() else root / p


def load_source_lock(path: Path) -> SourceLock:
    path = Path(path).resolve()
    root = path.parents[2]
    data = json.loads(path.read_text(encoding="utf-8"))
    base = data["base"]
    base_path = _resolve(root, base["path"])
    if not base_path.exists():
        raise ValueError(f"基线源不存在：{base_path}")
    actual = hashlib.sha256(base_path.read_bytes()).hexdigest()
    expected = base.get("sha256", "")
    if actual != expected:
        raise ValueError(f"基线源 sha256 不匹配：{actual} != {expected}")
    sources = []
    for item in data.get("tsv_sources", []):
        sp = _resolve(root, item["path"])
        if not sp.exists():
            raise ValueError(f"TSV 词源不存在：{sp}")
        sources.append(TsvSource(item["id"], sp, item.get("license", "")))
    calibrated = []
    for item in data.get("calibrated_sources", []):
        cp = _resolve(root, item["path"])
        if not cp.exists():
            raise ValueError(f"校准词源不存在：{cp}")
        calibrated.append(CalibratedSource(item["id"], cp, item.get("license", "")))
    overrides = []
    for item in data.get("weight_overrides", []):
        op = _resolve(root, item["path"])
        if not op.exists():
            raise ValueError(f"权重校准源不存在：{op}")
        overrides.append(WeightOverrideSource(item["id"], op, item.get("license", "")))
    return SourceLock(
        base_path, tuple(sources), data.get("wordfreq_lang", "zh"), tuple(calibrated), tuple(overrides)
    )


def load_calibrated_sources(lock: SourceLock) -> list[CalibratedRow]:
    """读取已对齐权重的补充词表：词<TAB>全拼(空格/撇号)<TAB>权重<TAB>来源标签。"""
    rows: list[CalibratedRow] = []
    for src in getattr(lock, "calibrated_sources", ()):
        with open(src.path, encoding="utf-8") as fh:
            for lineno, line in enumerate(fh, 1):
                line = line.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                if len(parts) < 4:
                    raise ValueError(f"校准词表列数不足（{src.path}:{lineno}）: {line!r}")
                word = parts[0].strip()
                pinyin = _split_pinyin(parts[1])
                try:
                    weight = int(parts[2].strip())
                except ValueError as exc:
                    raise ValueError(f"校准词表权重非法（{src.path}:{lineno}）: {line!r}") from exc
                tag = parts[3].strip()
                if not word or not pinyin or weight <= 0 or not tag:
                    raise ValueError(f"校准词表字段非法（{src.path}:{lineno}）: {line!r}")
                rows.append(CalibratedRow(word, pinyin, weight, f"{src.id}:{tag}"))
    return rows


def load_weight_overrides(lock: SourceLock) -> list[WeightOverrideRow]:
    """读取同音桶/词频校准表（只做权重下限）：词<TAB>全拼<TAB>权重<TAB>原因。"""
    rows: list[WeightOverrideRow] = []
    for src in getattr(lock, "override_sources", ()):
        with open(src.path, encoding="utf-8") as fh:
            for lineno, line in enumerate(fh, 1):
                line = line.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                if len(parts) < 4:
                    raise ValueError(f"权重校准表列数不足（{src.path}:{lineno}）: {line!r}")
                word = parts[0].strip()
                pinyin = _split_pinyin(parts[1])
                try:
                    weight = int(parts[2].strip())
                except ValueError as exc:
                    raise ValueError(f"权重校准表权重非法（{src.path}:{lineno}）: {line!r}") from exc
                reason = parts[3].strip()
                if not word or not pinyin or weight <= 0 or not reason:
                    raise ValueError(f"权重校准表字段非法（{src.path}:{lineno}）: {line!r}")
                rows.append(WeightOverrideRow(word, pinyin, weight, f"{src.id}:{reason}"))
    return rows


def load_level1(path: Path) -> dict[str, tuple[str, ...]]:
    out: dict[str, tuple[str, ...]] = {}
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            ch = parts[1].strip()
            if not ch:
                continue
            raw = parts[2].strip().replace("、", " ").replace(",", " ")
            readings = []
            for token in raw.split():
                t = strip_tone(token)
                if t and t not in readings:
                    readings.append(t)
            out[ch[0]] = tuple(readings)
    return out


def strip_tone(s: str) -> str:
    out = []
    for ch in s:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        d = unicodedata.normalize("NFD", ch)
        out.append("".join(x for x in d if unicodedata.category(x) != "Mn"))
    return "".join(out).strip().lower()


def load_stoplist(path: Path) -> tuple[re.Pattern[str], ...]:
    rules: list[re.Pattern[str]] = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if not parts[0]:
                continue
            rules.append(re.compile(parts[0]))
    return tuple(rules)


def is_stopped(word: str, rules: Sequence[re.Pattern[str]]) -> bool:
    return any(r.search(word) for r in rules)


def normalize_word(raw: str) -> str | None:
    if not raw:
        return None
    raw = raw.strip()
    if not raw or not HAN_BASIC.match(raw):
        return None
    # 繁体异体或 OpenCC 会改写的字形直接丢弃；只保留简体规范条目。
    if _opencc().convert(raw) != raw:
        return None
    return raw


def load_syllables(path: Path) -> frozenset[str]:
    with open(path, encoding="utf-8") as fh:
        return frozenset(line.strip() for line in fh if line.strip() and not line.startswith("#"))


def _iter_sqlite_rows(db_path: Path) -> Iterable[Row]:
    con = sqlite3.connect(str(db_path))
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%' ORDER BY name"
        )]
        for table in tables:
            q = '"' + table.replace('"', '""') + '"'
            for key, jp, value, weight in con.execute(
                f"SELECT key, jp, value, weight FROM {q}"
            ):
                yield Row(key or "", jp or "", value or "", int(weight or 0))
    finally:
        con.close()


def load_base_rows(path: Path) -> list[Row]:
    path = Path(path)
    if path.suffix == ".gz":
        with tempfile.TemporaryDirectory() as td:
            unpacked = Path(td) / "base.db"
            with gzip.open(path, "rb") as src, open(unpacked, "wb") as dst:
                while True:
                    chunk = src.read(1 << 20)
                    if not chunk:
                        break
                    dst.write(chunk)
            return list(_iter_sqlite_rows(unpacked))
    return list(_iter_sqlite_rows(path))


def _split_pinyin(raw: str) -> str:
    raw = raw.strip()
    if not raw:
        return ""
    tokens = re.split(r"[\s']+", raw)
    return "'".join(strip_tone(t) for t in tokens if t)


PROJECT_AUTO_BASE = 24_000
PROJECT_AUTO_ZIPF_ANCHOR = 4.0
PROJECT_AUTO_MIN = 1_000
PROJECT_AUTO_MAX = 400_000
PROJECT_PIN_WEIGHT = 400_000
PROJECT_LONG_PHRASE_MIN = 12_000
PROJECT_LONG_PHRASE_LEN = 4
PROJECT_LONG_PHRASE_STEP = 2_000
PROJECT_DAILY_PHRASE_MIN = 16_000
PROJECT_NETWORK_SLANG_MIN = 36_000
PROJECT_NETWORK_SLANG_SHORT_FLOOR = 12_000
PROJECT_LATEST_COMMON_MIN = 40_000
PROJECT_LATEST_COMMON_SHORT_FLOOR = 14_000
PROJECT_MODERN_HOT_MIN = 16_000
PROJECT_MODERN_HOT_SHORT_FLOOR = 8_000
PROJECT_COMMON_IDIOM_MIN = 12_000

# 类别语义先验：只做粗粒度的领域/用法倾斜，不替代词频。
# 同一类别内完全由 wordfreq zipf 决定相对顺序；新增词条无需再手写权重档位。
CATEGORY_PRIOR: dict[str, float] = {
    "人名": 0.6,
    "联想短语": 1.2,
    "成语": 4.0,
    "常用成语": 4.0,
    "常用短语": 1.0,
    "地名": 1.0,
    "品牌": 1.8,
    "科技流行": 1.8,
    "网络流行": 1.6,
    "最新常用": 2.0,
    "现代热词": 1.8,
    "金融经济": 1.8,
    "日常高频": 1.0,
    "日常常用": 1.5,
    "日常口语": 1.6,
    "生活常用": 1.5,
    "现代常用": 1.6,
    "数量单位": 1.5,
    "社交娱乐": 1.4,
    "自然天气": 1.2,
    "出行地点": 1.1,
    "医疗健康": 1.3,
    "个人财务": 1.5,
    "日常问候": 0.9,
    "日常地点": 0.8,
    "常用词": 1.4,
    "低优先补充": 0.15,
    "书面常用": 1.2,
    "技术常用": 1.2,
    "文化常用": 1.2,
    "政治常用": 1.0,
    "金融常用": 1.8,
    "股市交易": 1.5,
    "公司财报": 1.4,
    "交易盘口": 1.4,
    "基金理财": 1.6,
    "银行宏观": 1.6,
    "商品衍生品": 1.8,
    "常用公司": 3.5,
    "热门公司": 3.0,
}
DEFAULT_CATEGORY_PRIOR = 1.0


def project_auto_weight(word: str, zipf: float, category: str, priority: str = "") -> int:
    """项目词自动权重：external zipf 指数 + 类别先验；pin 仅作少量显式置顶。"""
    if priority == "pin":
        return PROJECT_PIN_WEIGHT
    z = min(8.0, max(0.0, float(zipf)))
    base = PROJECT_AUTO_BASE * (2.0 ** (z - PROJECT_AUTO_ZIPF_ANCHOR))
    prior = CATEGORY_PRIOR.get(category, DEFAULT_CATEGORY_PRIOR)
    weight = base * prior
    # 长句在 wordfreq 中常缺统计（zipf=0），按长度给短语类别一个温和下限，避免被压成噪声。
    if (
        category == "常用短语"
        and len(word) >= PROJECT_LONG_PHRASE_LEN
        and z < 0.5
    ):
        phrase_floor = (
            PROJECT_LONG_PHRASE_MIN
            + max(0, len(word) - PROJECT_LONG_PHRASE_LEN) * PROJECT_LONG_PHRASE_STEP
        )
        weight = max(weight, phrase_floor)
    # 精选日常口语句：无论 wordfreq 是否收录，4 字以上都保底到 16,000，
    # 避免「你吃饭了吗 / 天气怎么样」等短句权重只有 10~20 被单字/碎片切分压掉。
    if category == "日常口语" and len(word) >= PROJECT_LONG_PHRASE_LEN:
        weight = max(weight, PROJECT_DAILY_PHRASE_MIN)
    # 年度网络流行语 / 最新常用词在 wordfreq 中常无统计（zipf=0），按词长保底，
    # 让“夯爆了 / 数字员工 / 中国购物开箱 / 词元 / 短剧”等整词优先于逐字切分与低权同音词。
    # v0.9.197：用户反馈最新常用词数量少、权重低，整体上调：
    # 网络流行 3 字+ 18,000→36,000、2 字 2,000→12,000（下限而非封顶）；
    # 最新常用 3 字+ 40,000、2 字 14,000。
    if category == "网络流行":
        floor = PROJECT_NETWORK_SLANG_MIN if len(word) >= 3 else PROJECT_NETWORK_SLANG_SHORT_FLOOR
        weight = max(weight, floor)
    elif category == "最新常用":
        floor = PROJECT_LATEST_COMMON_MIN if len(word) >= 3 else PROJECT_LATEST_COMMON_SHORT_FLOOR
        weight = max(weight, floor)
    elif category == "现代热词":
        floor = PROJECT_MODERN_HOT_MIN if len(word) >= 3 else PROJECT_MODERN_HOT_SHORT_FLOOR
        weight = max(weight, floor)
    elif category == "常用成语":
        weight = max(weight, PROJECT_COMMON_IDIOM_MIN)
    return int(round(min(PROJECT_AUTO_MAX, max(PROJECT_AUTO_MIN, weight))))


def load_tsv_sources(lock: SourceLock) -> list[SourceRow]:
    """读取项目 TSV：词<TAB>全拼<TAB>类别<TAB>priority(可选，pin 或留空)。"""
    rows: list[SourceRow] = []
    for src in lock.tsv_sources:
        with open(src.path, encoding="utf-8") as fh:
            for lineno, line in enumerate(fh, 1):
                line = line.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                if len(parts) < 3:
                    raise ValueError(f"TSV 列数不足（{src.path}:{lineno}）: {line!r}")
                word = parts[0].strip()
                pinyin = _split_pinyin(parts[1])
                category = parts[2].strip()
                priority = parts[3].strip().lower() if len(parts) > 3 else ""
                if priority not in ("", "pin"):
                    raise ValueError(f"未知 priority {priority!r}（{src.path}:{lineno}）")
                if not word or not pinyin or not category:
                    raise ValueError(f"TSV 字段为空（{src.path}:{lineno}）")
                rows.append(SourceRow(word, pinyin, category, priority, src.id))
    return rows
