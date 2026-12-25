#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按来源、一级字表、停用词与现代词频生成干净的 msime-pinyin full.db。"""

from __future__ import annotations

import argparse
import collections
import gzip
import math
import os
import sqlite3
import sys
import tempfile
from pathlib import Path
from typing import Callable, Mapping, Sequence

from pypinyin import Style, lazy_pinyin, pinyin
from wordfreq import zipf_frequency

try:
    from lexicon_clean import (
        Row, SourceRow, SourceLock, TsvSource, CalibratedSource, CalibratedRow,
        WeightOverrideSource, WeightOverrideRow,
        load_base_rows, load_calibrated_sources, load_level1, load_source_lock, load_stoplist, load_syllables,
        load_tsv_sources, load_weight_overrides, normalize_word, is_stopped, strip_tone, project_auto_weight,
    )
except ImportError:  # package-style import from repo root
    from tools.lexicon_clean import (
        Row, SourceRow, SourceLock, TsvSource, CalibratedSource, CalibratedRow,
        WeightOverrideSource, WeightOverrideRow,
        load_base_rows, load_calibrated_sources, load_level1, load_source_lock, load_stoplist, load_syllables,
        load_tsv_sources, load_weight_overrides, normalize_word, is_stopped, strip_tone, project_auto_weight,
    )

CORE_MIN = 100_000
EXTENDED_MAX = 50_000
SINGLE_BASE = 500_000
MAX_WEIGHT = 9_000_000
PROJECT_WEIGHT_CAP = 400_000

# 项目词与基础库同词但读音不同（多音字）时，仅保留基础库中达到最低有效权重的
# 另一个读音，避免像「美的 mei'de」这样的常用读音被品牌词条覆盖；低权噪声读音
# （如错误变体）则随项目词覆盖一起剔除。
SECONDARY_READING_MIN_BASE = 1_000
SECONDARY_READING_DIFF_INITIAL_MIN = 2_000


def calibrate_weight(word: str, zipf: float, project_weight: int, length: int, base_weight: int = 0,
                     pinned: bool = False) -> int:
    if length > 8 and project_weight <= 0:
        return 0
    if length == 1:
        return min(MAX_WEIGHT, SINGLE_BASE + int(max(zipf, 0.0) * SINGLE_BASE))
    if project_weight > 0:
        # 项目词：调用方已按 wordfreq zipf + 类别先验计算自动权重，或标记少量 pin。
        # 使用单调映射并限制上限，不再用 CORE_MIN 兜底：不会因基础库是否收录而跳档，
        # 低先验补充词（人名/联想短语）也不会被抬到核心层压过常用词。
        eff = min(max(project_weight, 1_000), PROJECT_WEIGHT_CAP)
        if base_weight > 0:
            # pin 必须真正压过基础库中同词的高权条目（如「就是」662839），
            # 否则项目置顶会被 max(base_weight, eff) 静默吞掉。
            if pinned:
                return min(MAX_WEIGHT, max(eff, base_weight + 1))
            return min(MAX_WEIGHT, max(base_weight, eff))
        return min(MAX_WEIGHT, eff)
    if base_weight > 0:
        # rime-frost 中 weight<10 的长词是极低频名/短语碎片（约 28 万条），统一裁剪以控体积与候选噪声；
        # 项目 TSV 词条走 project_weight>0 分支不受影响。
        if 0 < base_weight < 10 and length > 1:
            return 0
        # 两个明确的平坦噪声簇 weight=9/100 用 wordfreq 做删除门禁：zipf<1 丢弃，其余保序保留。
        if base_weight in (9, 100) and zipf < 1.0:
            return 0
        return min(MAX_WEIGHT, base_weight)
    # 无基础权重的新词（如仅来自项目源）：高频进核心，中频进扩展，低频丢弃。
    if zipf >= 4.0:
        return min(MAX_WEIGHT, max(CORE_MIN, 100_000 + int(zipf * 20_000)))
    if zipf >= 1.0:
        return max(1_000, min(EXTENDED_MAX, 1_000 + int(zipf * 10_000)))
    return 0


def _normalize_key(key: str) -> str:
    if not key:
        return ""
    parts = key.replace("、", " ").replace(",", " ").split()
    if len(parts) == 1:
        parts = [p for p in strip_tone(parts[0]).split("'") if p]
    else:
        parts = [strip_tone(p) for p in parts if p]
    return "'".join(parts)


def _valid_key(key: str, length: int, syllables: frozenset[str] | None) -> bool:
    segs = key.split("'") if key else []
    if len(segs) != length or any(not s for s in segs):
        return False
    return syllables is None or all(s in syllables for s in segs)


def pinyin_key_for(
    word: str,
    base_key: str | None,
    project_pinyin: str | None,
    overrides: Mapping[str, str],
    syllables: frozenset[str] | None = None,
) -> str | None:
    n = len(word)
    if project_pinyin:
        key = _normalize_key(project_pinyin)
        return key if _valid_key(key, n, syllables) else None
    if word in overrides:
        key = _normalize_key(overrides[word])
        return key if _valid_key(key, n, syllables) else None
    if not base_key:
        return None
    key = _normalize_key(base_key)
    if not _valid_key(key, n, syllables):
        return None
    canonical = "'".join(lazy_pinyin(word, style=Style.NORMAL))
    if key == _normalize_key(canonical):
        return key
    # 合法多音字（如“都会”的 dou'hui / du'hui、银行的 hang）逐字校验通过即保留，
    # 只丢弃某字读音根本不属于该字的错误拼音。
    segs = key.split("'")
    for ch, seg in zip(word, segs):
        if seg not in _char_readings(ch):
            return None
    return key


_CHAR_READINGS_CACHE: dict[str, frozenset[str]] = {}


def _char_readings(ch: str) -> frozenset[str]:
    hit = _CHAR_READINGS_CACHE.get(ch)
    if hit is None:
        vals = pinyin(ch, style=Style.NORMAL, heteronym=True)
        hit = frozenset(vals[0]) if vals else frozenset()
        _CHAR_READINGS_CACHE[ch] = hit
    return hit


def _is_han_char(ch: str) -> bool:
    return "\u4e00" <= ch <= "\u9fff"


def _project_pinyin_matches(word: str, key: str) -> bool:
    """项目 TSV 拼音逐字校验：汉字读音必须属于该字，非汉字（如 A股 的 A）跳过。"""
    segs = key.split("'")
    if len(segs) != len(word):
        return False
    for ch, seg in zip(word, segs):
        if _is_han_char(ch) and seg not in _char_readings(ch):
            return False
    return True


def load_overrides(path: Path) -> dict[str, str]:
    out: dict[str, str] = {}
    if not path.exists():
        return out
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) >= 2 and parts[0].strip() and parts[1].strip():
                out[parts[0].strip()] = parts[1].strip()
    return out


def _jp_of(key: str) -> str:
    return "".join(seg[0] for seg in key.split("'") if seg)


def build_clean_rows(
    lock: SourceLock,
    level1_path: Path,
    stoplist_path: Path,
    syllables_path: Path,
    overrides_path: Path,
    zipf_fn: Callable[[str], float] | None = None,
    stats: dict[str, int] | None = None,
) -> list[Row]:
    def bump(name: str, delta: int = 1) -> None:
        if stats is not None:
            stats[name] = stats.get(name, 0) + delta

    if zipf_fn is None:
        lang = lock.wordfreq_lang
        zipf_fn = lambda w: zipf_frequency(w, lang)
    level1 = load_level1(level1_path)
    stop_rules = load_stoplist(stoplist_path)
    syllables = load_syllables(syllables_path)
    overrides = load_overrides(overrides_path)

    base_rows = load_base_rows(lock.base_db)
    project_rows = load_tsv_sources(lock)
    project_by_word: dict[str, SourceRow] = {}
    project_han_rows = 0
    zipf_cache: dict[str, float] = {}

    def _project_rank(word: str, row: SourceRow) -> tuple[bool, int]:
        if word not in zipf_cache:
            zipf_cache[word] = float(zipf_fn(word))
        return (
            row.priority == "pin",
            project_auto_weight(word, zipf_cache[word], row.category, row.priority),
        )

    for pr in project_rows:
        if any(not _is_han_char(ch) for ch in pr.word):
            bump("project_non_han_skipped")
            continue
        norm = normalize_word(pr.word)
        if not norm:
            bump("project_invalid_skipped")
            continue
        project_han_rows += 1
        old = project_by_word.get(norm)
        # 同词重复时按「pin 优先 + 实际自动权重更高者优先」合并，不再依赖源文件顺序；
        # 否则 common 的「品牌 / 日常高频」会先到先得，吞掉 finance 的「热门公司 / 银行宏观」先验。
        if old is None or _project_rank(norm, pr) > _project_rank(norm, old):
            project_by_word[norm] = pr
    bump("project_rows_input", len(project_rows))
    bump("project_rows_unique", len(project_by_word))
    bump("project_duplicates_collapsed", project_han_rows - len(project_by_word))

    # 仅当项目词拼音本身合法时才屏蔽基础库同名同键条目；若项目拼音写错，基础库词条必须保底留下。
    project_key_by_word: dict[str, str] = {}
    for word, pr in project_by_word.items():
        key = pinyin_key_for(word, None, pr.pinyin, overrides, syllables)
        if key and _project_pinyin_matches(word, key):
            project_key_by_word[word] = key

    result: dict[tuple[str, str], int] = {}

    # 单字：严格按一级 3500 字及参考读音生成，参考读音按表内顺序。
    single_raw = collections.defaultdict(int)
    for br in base_rows:
        if len(br.value) != 1 or br.value not in level1:
            continue
        key = _normalize_key(br.key)
        if key in level1[br.value]:
            single_raw[(br.value, key)] = max(single_raw[(br.value, key)], br.weight)
    for ch, readings in level1.items():
        z = max(0.0, float(zipf_fn(ch)))
        fallback = 100_000 + int(z * 50_000)
        for reading in readings:
            raw_w = single_raw.get((ch, reading), 0)
            # 单字已严格收敛到一级字表，保留既有一级字频率以维持单字/词组排序稳定；
            # 缺失读音才用 wordfreq zipf 兜底。
            w = raw_w if raw_w > 0 else fallback
            result[(reading, ch)] = max(result.get((reading, ch), 0), w)

    # 多字：项目 TSV 优先并保护，其余基础库按词频与读音校验筛选。
    base_by_word: dict[str, list[Row]] = collections.defaultdict(list)
    for br in base_rows:
        if len(br.value) <= 1:
            continue
        norm = normalize_word(br.value)
        if not norm:
            continue
        base_by_word[norm].append(br)

    for word, prs in list(base_by_word.items()):
        if is_stopped(word, stop_rules):
            continue
        if len(word) > 8:
            continue
        z = max(0.0, float(zipf_fn(word)))
        project_key = project_key_by_word.get(word)
        weighted_by_key: dict[str, int] = {}
        for br in prs:
            key = pinyin_key_for(word, br.key, None, overrides, syllables)
            if key:
                # 项目词同键条目由项目权重接管；不同键的多音字读音则只在基础权重足够时保留，
                # 避免低权错误变体回灌，同时保留「美的 mei'de」这类常用读音。
                if project_key is not None:
                    if key == project_key:
                        continue
                    # 首音节不同往往是另一个词/错误读音（如「重仓 zhong'cang」），
                    # 需要更高基础权重才保留；首音节相同的多音字（美的/回调）放宽到 1000。
                    min_base = (
                        SECONDARY_READING_MIN_BASE
                        if key.split("'", 1)[0] == project_key.split("'", 1)[0]
                        else SECONDARY_READING_DIFF_INITIAL_MIN
                    )
                    if max(1, br.weight) < min_base:
                        continue
                # rime-frost 中 weight=0 表示有词条但无统计排序，按最低有效权重 1 标记，
                # 不能走「缺失基础词」分支被 wordfreq 抬到核心层；后续校准会丢弃该低权条目。
                weighted_by_key[key] = max(weighted_by_key.get(key, 0), max(1, br.weight))
        for key, base_w in weighted_by_key.items():
            w = calibrate_weight(word, z, 0, len(word), base_weight=base_w)
            if w == 0:
                continue
            result[(key, word)] = max(result.get((key, word), 0), w)

    for word, pr in project_by_word.items():
        if len(word) < 2:
            bump("project_short_skipped")
            continue
        key = pinyin_key_for(word, None, pr.pinyin, overrides, syllables)
        if not key:
            bump("project_rejected_pinyin")
            continue
        if not _project_pinyin_matches(word, key):
            bump("project_rejected_pinyin")
            continue
        z = max(0.0, float(zipf_fn(word)))
        # 只继承同一读音的基础权重，避免多音词把另一读音的高权错误地算到当前词条上。
        base_best = 0
        for br in base_by_word.get(word, []):
            if pinyin_key_for(word, br.key, None, overrides, syllables) == key:
                base_best = max(base_best, br.weight)
        auto_weight = project_auto_weight(word, z, pr.category, pr.priority)
        w = calibrate_weight(
            word, z, auto_weight, len(word), base_weight=base_best,
            pinned=(pr.priority == "pin"),
        )
        if w == 0:
            continue
        bump("project_rows_kept")
        result[(key, word)] = max(result.get((key, word), 0), w)

    # 校准补充词表：只填补当前词库完全缺失的词，绝不覆盖既有词条与权重。
    # 外部权重先按公开词库同现样本拟合的 log-log 曲线映射回本地尺度，再用 wordfreq zipf
    # 封顶；非人工白名单的通用补充词若同键已有词，则权重压到同键首词的 80%，只做召回候选，
    # 绝不让专名/低频词凭外部尺度抢走既有常用词首选（如 原宿 不压过 元素）。
    # qwen-curated 是人工审定术语（验证集/知识图谱），允许正常竞争；qwen-bulk 是流行语与
    # 百科共现词，按召回补充处理，同键已有首词时同样压到 80%。
    existing_words = {word for (_key, word) in result}
    key_top_weight: dict[str, int] = {}
    key_min_weight: dict[str, int] = {}
    for (key, _word), weight in result.items():
        key_top_weight[key] = max(key_top_weight.get(key, 0), weight)
        prev_min = key_min_weight.get(key)
        key_min_weight[key] = weight if prev_min is None else min(prev_min, weight)
    for cr in load_calibrated_sources(lock):
        bump("calibrated_rows_input")
        # 校准词表本身已人工复核，跳过基础库通用的重复字/碎片停用规则（保留 哈哈哈 等常用口语）。
        norm = normalize_word(cr.word)
        if not norm:
            bump("calibrated_invalid_skipped")
            continue
        if norm in existing_words:
            bump("calibrated_existing_skipped")
            continue
        if not (2 <= len(norm) <= 4):
            bump("calibrated_length_skipped")
            continue
        # wanxiang 里 1000–3000 权重段混入大量地名/专名/碎片（安溪、打匀等），与本地尺度
        # 对齐后只有 1000 左右，补进来只会污染低权尾部；通用补充只收原始权重 >=5000 的高置信词，
        # 人工/模型精选的 qwen 与白名单词不受此阈值限制。
        if cr.source_id.endswith("wanxiang-jichu") and cr.weight < 5000:
            bump("calibrated_low_confidence_skipped")
            continue
        key = pinyin_key_for(norm, None, cr.pinyin, overrides, syllables)
        if not key or not _project_pinyin_matches(norm, key):
            bump("calibrated_rejected_pinyin")
            continue
        raw = float(max(1, cr.weight))
        mapped = math.exp((math.log(raw) - 2.043864) / 0.825259)
        z = max(0.0, float(zipf_fn(norm)))
        zipf_cap = project_auto_weight(norm, z, "常用词", "") * 2
        w = int(round(min(mapped, float(zipf_cap), float(PROJECT_WEIGHT_CAP))))
        # 不做 1000 保底：低 zipf 的百科/标题词（手机少年 388→约 115）应自然落在既有
        # 常用整词（手机号码 726）之后，不能凭保底把既有候选挤出 40 槽。
        w = max(1, min(MAX_WEIGHT, w))
        # 同类补充词（wanxiang 基础包 / qwen-bulk）在同拼音键已有词时压到该键首词 80%，
        # 只作低权召回；不再保留 1000 的下限，否则同键既有低频常用词（如 词频 279）会被
        # 新增百科词（词品 1000）反超，长句「词频校准流程」会退化成「词品校准」。
        if (cr.source_id.endswith("wanxiang-jichu") or cr.source_id.endswith("qwen-bulk")) and key_top_weight.get(key, 0) > 0:
            w = min(w, max(1, key_top_weight[key] * 4 // 5))
        # v10 的 Qwen 校准补充词是定向领域扩展，不是替代既有常用词：同拼音键已有词时封顶到
        # 既有首词的 90%，只参与召回补位，绝不把「分布式/数据流」等既有候选挤出首选。
        if (cr.source_id.startswith("calibrated-v10:") or cr.source_id.startswith("calibrated-v11:")) and key_top_weight.get(key, 0) > 0:
            w = min(w, max(1, key_top_weight[key] * 9 // 10))
        result[(key, norm)] = w
        existing_words.add(norm)
        key_top_weight[key] = max(key_top_weight.get(key, 0), w)
        bump("calibrated_rows_kept")

    # 同音桶/词频校准（floor）：在项目词与补充词之后应用，只抬低权重不超过目标值的条目，
    # 不降低既有高权重，也不覆盖同键首词保护；每条理由记录在 TSV 第 4 列，便于审计与回滚。
    for wr in load_weight_overrides(lock):
        bump("weight_override_rows_input")
        norm = normalize_word(wr.word)
        if not norm:
            bump("weight_override_invalid_skipped")
            continue
        key = pinyin_key_for(norm, None, wr.pinyin, overrides, syllables)
        if not key or not _project_pinyin_matches(norm, key):
            bump("weight_override_rejected_pinyin")
            continue
        target = max(1, min(MAX_WEIGHT, int(wr.weight)))
        old = result.get((key, norm), 0)
        # 搜狗扩展词只用于缺失词发现：高置信词（wordfreq 映射 >=2000，如 中和/后年/内人）按词频
        # 正常参与竞争；低置信新增词（如 大故 708）按低权召回处理，同拼音键已有词时不超过该键
        # 最低权词的 80%，只排在既有候选之后，不挤占同音/前缀补全配额。
        if wr.source_id.startswith("sogou-expansion") and old == 0 and target < 2_000 and key_min_weight.get(key, 0) > 0:
            target = min(target, max(1, key_min_weight[key] * 4 // 5))
        if target <= old:
            bump("weight_override_noop")
            continue
        result[(key, norm)] = target
        key_top_weight[key] = max(key_top_weight.get(key, 0), target)
        bump("weight_override_raised")

    rows = [Row(key, _jp_of(key), word, weight) for (key, word), weight in result.items()]
    rows.sort(key=lambda r: (r.value, r.key))
    return rows


def guard_output_path(base_db: Path, out_db: Path) -> None:
    if Path(base_db).resolve() == Path(out_db).resolve():
        raise ValueError("输出路径不能等于基线源路径（禁止自吞重建）")


def _read_quick_parases(base_db: Path) -> list[tuple[str, str, int]]:
    tempdir = None
    db_path = Path(base_db)
    if db_path.suffix == ".gz":
        tempdir = tempfile.TemporaryDirectory()
        unpacked = Path(tempdir.name) / "base.db"
        with gzip.open(db_path, "rb") as src, open(unpacked, "wb") as dst:
            while True:
                chunk = src.read(1 << 20)
                if not chunk:
                    break
                dst.write(chunk)
        db_path = unpacked
    try:
        con = sqlite3.connect(str(db_path))
        try:
            return list(con.execute("SELECT key, value, weight FROM quick_parases"))
        finally:
            con.close()
    finally:
        if tempdir is not None:
            tempdir.cleanup()


def _table_for(key: str, value: str) -> tuple[str, str, str]:
    n = len(value)
    first = key[0] if key and "a" <= key[0] <= "z" else "x"
    if n == 1:
        suffix = f"1_{first}"
    elif n <= 7:
        suffix = f"{n}_{first}"
    else:
        suffix = f"others_{first}"
    return f"tbl_{suffix}", suffix, first


def write_full_db(
    rows: Sequence[Row],
    quick_parases: Sequence[tuple[str, str, int]],
    out_path: Path,
    data_revision: str,
) -> None:
    out_path = Path(out_path)
    if out_path.exists():
        out_path.unlink()
    con = sqlite3.connect(str(out_path))
    try:
        con.execute("CREATE TABLE metadata(name TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
        con.execute("""CREATE TABLE quick_parases (
                "key" TEXT NOT NULL,
                "value" TEXT NOT NULL,
                "weight" INTEGER NOT NULL DEFAULT 0,
                UNIQUE("key", "value")
            )""")
        con.executemany("INSERT INTO metadata VALUES (?,?)", [
            ("data_revision", data_revision), ("format_version", "1"),
        ])
        con.executemany("INSERT INTO quick_parases VALUES (?,?,?)", list(quick_parases))
        grouped: dict[str, list[Row]] = collections.defaultdict(list)
        suffixes: dict[str, tuple[str, str]] = {}
        for r in rows:
            table, suffix, first = _table_for(r.key, r.value)
            grouped[table].append(r)
            suffixes[table] = (suffix, first)
        for table in sorted(grouped):
            suffix, _first = suffixes[table]
            con.execute(
                f'CREATE TABLE "{table}" ("key" text, "jp" text, "value" text, "weight" integer default 0)'
            )
            con.execute(f'CREATE INDEX "idx_key_{suffix}" ON "{table}"(key)')
            con.execute(f'CREATE INDEX "idx_jp_{suffix}" ON "{table}"(jp)')
            con.executemany(
                f'INSERT INTO "{table}" VALUES (?,?,?,?)',
                sorted(grouped[table], key=lambda r: (r.key, r.value, -r.weight)),
            )
        con.commit()
        con.execute("VACUUM")
        con.execute("ANALYZE")
        check = con.execute("PRAGMA integrity_check").fetchone()[0]
        if check != "ok":
            raise RuntimeError(f"full.db integrity_check 失败：{check}")
    finally:
        con.close()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lock", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--stoplist", required=True)
    ap.add_argument("--syllables", required=True)
    ap.add_argument("--overrides", required=True)
    ap.add_argument("--out-db", required=True)
    ap.add_argument("--revision", default="2.2.0")
    args = ap.parse_args()
    lock = load_source_lock(Path(args.lock))
    out_db = Path(args.out_db)
    try:
        guard_output_path(lock.base_db, out_db)
    except ValueError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    stats: dict[str, int] = {}
    rows = build_clean_rows(
        lock, Path(args.level1), Path(args.stoplist), Path(args.syllables),
        Path(args.overrides), stats=stats,
    )
    quick = _read_quick_parases(lock.base_db)
    write_full_db(rows, quick, out_db, args.revision)
    single = sum(1 for r in rows if len(r.value) == 1)
    print(f"clean full.db: {len(rows)} rows (single={single}, multi={len(rows)-single}) -> {out_db}")
    print(
        "project lexicon: "
        f"input={stats.get('project_rows_input', 0)} "
        f"unique={stats.get('project_rows_unique', 0)} "
        f"duplicates={stats.get('project_duplicates_collapsed', 0)} "
        f"kept={stats.get('project_rows_kept', 0)} "
        f"pinyin_rejected={stats.get('project_rejected_pinyin', 0)} "
        f"non_han_skipped={stats.get('project_non_han_skipped', 0)} "
        f"invalid_skipped={stats.get('project_invalid_skipped', 0)} "
        f"short_skipped={stats.get('project_short_skipped', 0)}"
    )
    print(
        "calibrated lexicon: "
        f"input={stats.get('calibrated_rows_input', 0)} "
        f"kept={stats.get('calibrated_rows_kept', 0)} "
        f"existing_skipped={stats.get('calibrated_existing_skipped', 0)} "
        f"invalid_skipped={stats.get('calibrated_invalid_skipped', 0)} "
        f"length_skipped={stats.get('calibrated_length_skipped', 0)} "
        f"pinyin_rejected={stats.get('calibrated_rejected_pinyin', 0)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())