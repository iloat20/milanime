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

try:
    from unified_weights import PROJECT_PIN_WEIGHT, default_scale
except ImportError:  # pragma: no cover
    from tools.unified_weights import PROJECT_PIN_WEIGHT, default_scale

Row = collections.namedtuple("Row", "key jp value weight")
SourceRow = collections.namedtuple("SourceRow", "word pinyin category priority source_id")
TsvSource = collections.namedtuple("TsvSource", "id path license")
CalibratedSource = collections.namedtuple("CalibratedSource", "id path license")
CalibratedRow = collections.namedtuple("CalibratedRow", "word pinyin weight source_id")
WeightOverrideSource = collections.namedtuple("WeightOverrideSource", "id path license")
WeightOverrideRow = collections.namedtuple("WeightOverrideRow", "word pinyin weight source_id")
HotwordBatch = collections.namedtuple("HotwordBatch", "batch_date key word pinyin")
HotwordQwenSignal = collections.namedtuple("HotwordQwenSignal", "word nsrc raw_max raw_sum sources")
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


def load_source_lock(path: Path, root: Path | None = None) -> SourceLock:
    """读取 sources.lock.json；root 显式给出时按它解析相对路径（stage lock 可放任意临时目录）。"""
    path = Path(path).resolve()
    root = Path(root).resolve() if root is not None else path.parents[2]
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


def load_hotword_batches(path: Path) -> list[HotwordBatch]:
    """读取白霜基线内嵌的「新增：知乎热榜缺词」注释批次（若基线无此表返回空）。

    v0.9.216 起 hotword_batches 随 build_rime_frost_base.py 从 others.dict.yaml
    注释批次解析后写入基线库，清洗构建阶段直接消费，不再依赖外部日期 TSV。
    """
    path = Path(path)
    tempdir = None
    db_path = path
    if path.suffix == ".gz":
        tempdir = tempfile.TemporaryDirectory()
        db_path = Path(tempdir.name) / "base.db"
        with gzip.open(path, "rb") as src, open(db_path, "wb") as dst:
            while True:
                chunk = src.read(1 << 20)
                if not chunk:
                    break
                dst.write(chunk)
    try:
        con = sqlite3.connect(str(db_path))
        try:
            exists = con.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='hotword_batches'"
            ).fetchone()
            if not exists:
                return []
            return [
                HotwordBatch(str(b), str(k), str(w), str(py))
                for b, k, w, py in con.execute(
                    "SELECT batch_date, key, value, pinyin FROM hotword_batches "
                    "ORDER BY batch_date, key, value"
                )
            ]
        finally:
            con.close()
    finally:
        if tempdir is not None:
            tempdir.cleanup()


def _open_base_db(path: Path):
    """返回 (sqlite3 连接, 临时目录对象)；调用方负责关闭连接并清理临时目录。"""
    path = Path(path)
    tempdir = None
    db_path = path
    if path.suffix == ".gz":
        tempdir = tempfile.TemporaryDirectory()
        db_path = Path(tempdir.name) / "base.db"
        with gzip.open(path, "rb") as src, open(db_path, "wb") as dst:
            while True:
                chunk = src.read(1 << 20)
                if not chunk:
                    break
                dst.write(chunk)
    con = sqlite3.connect(str(db_path))
    return con, tempdir


def has_hotword_qwen_signals(path: Path) -> bool:
    con, tempdir = _open_base_db(Path(path))
    try:
        return con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='hotword_qwen_signals'"
        ).fetchone() is not None
    finally:
        con.close()
        if tempdir is not None:
            tempdir.cleanup()


def load_hotword_qwen_signals(path: Path) -> dict[str, HotwordQwenSignal] | None:
    """读取基线库 hotword_qwen_signals（Qwen 四路通用来源对热词的多源信号）。

    表不存在时返回 None（旧基线兼容）；存在时按词返回，缺失词由构建层按 0 信号处理。
    """
    con, tempdir = _open_base_db(Path(path))
    try:
        exists = con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='hotword_qwen_signals'"
        ).fetchone()
        if not exists:
            return None
        return {
            str(word): HotwordQwenSignal(str(word), int(nsrc), int(raw_max), int(raw_sum), str(sources))
            for word, nsrc, raw_max, raw_sum, sources in con.execute(
                "SELECT value, nsrc, raw_max, raw_sum, sources FROM hotword_qwen_signals"
            )
        }
    finally:
        con.close()
        if tempdir is not None:
            tempdir.cleanup()


def _split_pinyin(raw: str) -> str:
    raw = raw.strip()
    if not raw:
        return ""
    tokens = re.split(r"[\s']+", raw)
    return "'".join(strip_tone(t) for t in tokens if t)


PROJECT_WEIGHT_CAP = 400_000


def project_auto_weight(word: str, zipf: float, category: str, priority: str = "") -> int:
    """项目词权重（已废弃的独立口径）：统一校准构建不再用它算最终权重。

    仅保留给历史离线脚本做兼容：pin 使用统一参考锚点，其余按 wordfreq Zipf
    直接映射到同一参考尺度；不再应用类别乘数或长度/类别保底。
    运行时 `build_clean_lexicon.py` 走 `ReferenceScale` 证据池化。
    """
    if priority == "pin":
        return PROJECT_PIN_WEIGHT
    return min(PROJECT_WEIGHT_CAP, default_scale().zipf_to_weight(max(0.0, float(zipf))))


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
