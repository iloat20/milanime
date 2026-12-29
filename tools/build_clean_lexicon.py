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
    from unified_weights import (
        BASE_PRECISION, BASE_PRECISION_COUNT_SCALE, CALIBRATED_PRECISION, CATEGORY_FALLBACK_PRECISION,
        CATEGORY_MIN_SAMPLES, GLOBAL_UNKNOWN_ZIPF, PIN_PRECISION,
        PROJECT_BASE_COUNT_SCALE, PROJECT_BASE_PRECISION, PROJECT_PIN_WEIGHT,
        PROJECT_PRIOR_PRECISION, WORD_FREQ_PRECISION, CategoryReference,
        ReferenceScale, default_scale, default_wordfreq_reference, length_bucket,
        pooled_reference,
    )
except ImportError:  # package-style import from repo root
    from tools.unified_weights import (
        BASE_PRECISION, BASE_PRECISION_COUNT_SCALE, CALIBRATED_PRECISION, CATEGORY_FALLBACK_PRECISION,
        CATEGORY_MIN_SAMPLES, GLOBAL_UNKNOWN_ZIPF, PIN_PRECISION,
        PROJECT_BASE_COUNT_SCALE, PROJECT_BASE_PRECISION, PROJECT_PIN_WEIGHT,
        PROJECT_PRIOR_PRECISION, WORD_FREQ_PRECISION, CategoryReference,
        ReferenceScale, default_scale, default_wordfreq_reference, length_bucket,
        pooled_reference,
    )

try:
    from lexicon_clean import (
        Row, SourceRow, SourceLock, TsvSource, CalibratedSource, CalibratedRow,
        WeightOverrideSource, WeightOverrideRow,
        HotwordBatch, HotwordQwenSignal, has_hotword_qwen_signals, load_base_rows, load_calibrated_sources,
        load_hotword_batches, load_hotword_qwen_signals, load_level1,
        load_source_lock, load_stoplist, load_syllables, load_tsv_sources, load_weight_overrides,
        normalize_word, is_stopped, strip_tone, project_auto_weight,
    )
except ImportError:  # package-style import from repo root
    from tools.lexicon_clean import (
        Row, SourceRow, SourceLock, TsvSource, CalibratedSource, CalibratedRow,
        WeightOverrideSource, WeightOverrideRow,
        HotwordBatch, HotwordQwenSignal, has_hotword_qwen_signals, load_base_rows, load_calibrated_sources,
        load_hotword_batches, load_hotword_qwen_signals, load_level1,
        load_source_lock, load_stoplist, load_syllables, load_tsv_sources, load_weight_overrides,
        normalize_word, is_stopped, strip_tone, project_auto_weight,
    )

CORE_MIN = 100_000
EXTENDED_MAX = 50_000
SINGLE_BASE = 500_000
MAX_WEIGHT = 9_000_000
PROJECT_WEIGHT_CAP = 400_000
# 白霜「知乎热榜缺词」weight=0 热词的构建期保守策略：
# - 噪声阈值：wordfreq zh zipf < 2.0 的词条不进入运行时词库；
# - 权重上限：首版先封顶 2000，避免 短会/小活 之类未经评测验证的映射压过常用词；
# - 同音首词保护：同键既有非热词 Top1 权重 >=200 时，热词最多为其次 90%。
HOTWORD_MIN_ZIPF = 2.0
HOTWORD_MAX_WEIGHT = 2000
HOTWORD_TOP1_PROTECT_MIN = 200
# Qwen 多源共识（zhwiki/zhwiktionary/moegirl/web_slang，与 v12 同口径）：
# - 至少 2 个来源共现且原始权重 >=100，才把 Qwen 映射权重并入热词权重（取 wordfreq 与 Qwen 较大值）；
# - 至少 2 个来源共现且原始权重 >=1000 视为强共识，允许绕过 wordfreq zipf 噪声阈值（仍受 2000 封顶与 Top1 保护）；
# - 单源信号不作为热词抬权依据，避免把百科孤例抬进热词层。
HOTWORD_QWEN_MIN_SOURCES = 2
HOTWORD_QWEN_MIN_RAW = 100
HOTWORD_QWEN_STRONG_RAW = 1000


def hotword_qwen_weight(raw_max: int) -> int:
    """Qwen 原始权重 -> 本地词库尺度（与 build_qwen_calibration_v10.local_weight 的 log-log 映射一致）。"""
    if raw_max <= 0:
        return 0
    mapped = math.exp((math.log(float(max(1, raw_max))) - 2.043864) / 0.825259)
    return max(1, min(HOTWORD_MAX_WEIGHT, int(round(mapped))))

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


def _project_pinyin_matches(word: str, key: str, overrides: Mapping[str, str] | None = None) -> bool:
    """项目 TSV 拼音逐字校验：汉字读音必须属于该字，非汉字（如 A股 的 A）跳过。

    词级审定读音覆盖（polyphone_overrides.tsv）优先：允许 pypinyin 读法不在
    413 音节表、但输入法实际使用的约定读音（如「嗯」用 en）。
    """
    if overrides and word in overrides and key == _normalize_key(overrides[word]):
        return True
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
    scale: ReferenceScale = default_scale()

    def _zipf(word: str) -> float:
        if word not in zipf_cache:
            zipf_cache[word] = max(0.0, float(zipf_fn(word)))
        return zipf_cache[word]

    # 类别先验校准：类别不再作为乘数或长度/类别保底，而是用 v0.9.205 基线拟合的
    # “类别 -> 参考 Zipf 分位数曲线”（CategoryReference）把类别内 wordfreq 排名映射到
    # 同一参考尺度；缺失 wordfreq 的词回退到类别中位数。
    # wordfreq 原值先经全局等渗曲线映射到参考 Zipf，避免其网络语料量纲直接与本地竞争。
    category_ref = CategoryReference.load()
    wf_reference = default_wordfreq_reference()

    def _project_rank(word: str, row: SourceRow) -> tuple[bool, float, float]:
        # 同词重复：pin 优先，其次实测 wordfreq，最后类别参考中位数；不再依赖类别乘数排名。
        cat_med = category_ref.median(row.category)
        return (
            row.priority == "pin",
            _zipf(word),
            cat_med if cat_med is not None else category_ref.global_median(),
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
        if old is None or _project_rank(norm, pr) > _project_rank(norm, old):
            project_by_word[norm] = pr
    bump("project_rows_input", len(project_rows))
    bump("project_rows_unique", len(project_by_word))
    bump("project_duplicates_collapsed", project_han_rows - len(project_by_word))

    # 仅当项目词拼音本身合法时才标记项目读音；若项目拼音写错，基础库词条必须保底留下。
    project_key_by_word: dict[str, str] = {}
    for word, pr in project_by_word.items():
        key = pinyin_key_for(word, None, pr.pinyin, overrides, syllables)
        if key and _project_pinyin_matches(word, key, overrides):
            project_key_by_word[word] = key

    project_global_prior = category_ref.global_median()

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

    # 统一证据池：所有多字词先映射到同一条 Zipf 参考尺度，再在池内按证据精度加权平均。
    # 不再用类别乘数、长度/类别保底或 max(base, project) 混拼。
    evidence: dict[tuple[str, str], list[tuple[float, float]]] = collections.defaultdict(list)

    def add_evidence(key: str, word: str, reference_zipf: float, precision: float) -> None:
        evidence[(key, word)].append((reference_zipf, precision))

    for word, prs in list(base_by_word.items()):
        if is_stopped(word, stop_rules):
            continue
        if len(word) > 8:
            continue
        project_key = project_key_by_word.get(word)
        weighted_by_key: dict[str, int] = {}
        for br in prs:
            key = pinyin_key_for(word, br.key, None, overrides, syllables)
            if key:
                # 项目词同读音键不再吞掉基础权重，而是在证据池中与项目/wordfreq 证据共同校准；
                # 不同键的多音字读音则只在基础权重足够时保留（美的 mei'de / 回调 hui'diao）。
                if project_key is not None and key != project_key:
                    min_base = (
                        SECONDARY_READING_MIN_BASE
                        if key.split("'", 1)[0] == project_key.split("'", 1)[0]
                        else SECONDARY_READING_DIFF_INITIAL_MIN
                    )
                    if max(1, br.weight) < min_base:
                        continue
                weighted_by_key[key] = max(weighted_by_key.get(key, 0), max(1, br.weight))
        for key, base_w in weighted_by_key.items():
            # rime-frost 中 weight<10 的长词是极低频名/短语碎片；weight=9/100 的平坦噪声簇
            # 用 wordfreq 做删除门禁，其余保留为基础证据（由参考曲线映射到 Zipf 尺度）。
            if 0 < base_w < 10:
                continue
            if base_w in (9, 100) and _zipf(word) < 1.0:
                continue
            if word in project_by_word:
                base_precision = min(
                    PROJECT_BASE_PRECISION,
                    max(0.0, float(base_w) / PROJECT_BASE_COUNT_SCALE),
                )
            else:
                base_precision = min(
                    BASE_PRECISION,
                    max(0.0, float(base_w) / BASE_PRECISION_COUNT_SCALE),
                )
            if base_precision > 0:
                add_evidence(key, word, scale.weight_to_zipf(base_w), base_precision)

    # 项目词：不再单独生成 auto_weight，而是把词条登记到统一证据池；
    # pin 作为显式高精度锚点（v0.9.205 的 400,000 参考锚）而非 max() 覆盖。
    project_pairs: set[tuple[str, str]] = set()
    project_category_by_word: dict[str, str] = {}
    pinned_pairs: set[tuple[str, str]] = set()
    for word, pr in project_by_word.items():
        if len(word) < 2:
            bump("project_short_skipped")
            continue
        key = pinyin_key_for(word, None, pr.pinyin, overrides, syllables)
        if not key or not _project_pinyin_matches(word, key, overrides):
            bump("project_rejected_pinyin")
            continue
        pair = (key, word)
        project_pairs.add(pair)
        project_category_by_word[word] = pr.category
        if pr.priority == "pin":
            pinned_pairs.add(pair)
        bump("project_rows_kept")

    # 校准补充词表：现在所有来源都进入同一参考尺度证据池，不再跳过“已存在词”，
    # 也不再做 log-log 映射、zipf*2 封顶、同键 80%/90% 压权或 max() 覆盖；
    # 仅保留人工审定的低置信过滤（wanxiang-jichu 原始权重 <5000）。
    for cr in load_calibrated_sources(lock):
        bump("calibrated_rows_input")
        norm = normalize_word(cr.word)
        if not norm:
            bump("calibrated_invalid_skipped")
            continue
        if not (2 <= len(norm) <= 4):
            bump("calibrated_length_skipped")
            continue
        if cr.source_id.endswith("wanxiang-jichu") and cr.weight < 5000:
            bump("calibrated_low_confidence_skipped")
            continue
        key = pinyin_key_for(norm, None, cr.pinyin, overrides, syllables)
        if not key or not _project_pinyin_matches(norm, key, overrides):
            bump("calibrated_rejected_pinyin")
            continue
        raw_weight = max(1, min(MAX_WEIGHT, int(cr.weight)))
        add_evidence(key, norm, scale.weight_to_zipf(raw_weight), CALIBRATED_PRECISION)
        bump("calibrated_rows_kept")

    # 白霜热词：来源为基线库 hotword_batches（由 build_rime_frost_base.py 按
    # others.dict.yaml 注释批次解析），不再依赖外部日期 TSV。权重由 wordfreq zh
    # 经统一参考尺度映射并施加上限/噪声阈值；最终合并后再做同音首词保护。
    hotword_pairs: set[tuple[str, str]] = set()
    qwen_signals = load_hotword_qwen_signals(lock.base_db)
    if qwen_signals is None:
        bump("hotword_qwen_table_missing")
    for hb in load_hotword_batches(lock.base_db):
        bump("hotword_rows_input")
        norm = normalize_word(hb.word)
        if not norm or not (2 <= len(norm) <= 4):
            bump("hotword_invalid_skipped")
            continue
        if is_stopped(norm, stop_rules):
            bump("hotword_stop_skipped")
            continue
        key = hb.key or pinyin_key_for(norm, None, hb.pinyin, overrides, syllables)
        if not key or not _project_pinyin_matches(norm, key, overrides):
            bump("hotword_rejected_pinyin")
            continue
        qs = qwen_signals.get(norm) if qwen_signals is not None else None
        qwen_nsrc = qs.nsrc if qs is not None else 0
        qwen_raw = qs.raw_max if qs is not None else 0
        qwen_consensus = (
            qwen_nsrc >= HOTWORD_QWEN_MIN_SOURCES and qwen_raw >= HOTWORD_QWEN_MIN_RAW
        )
        qwen_strong = (
            qwen_nsrc >= HOTWORD_QWEN_MIN_SOURCES and qwen_raw >= HOTWORD_QWEN_STRONG_RAW
        )
        z = _zipf(norm)
        if z < HOTWORD_MIN_ZIPF and not qwen_strong:
            bump("hotword_noise_skipped")
            continue
        wf_weight = max(1, min(HOTWORD_MAX_WEIGHT, scale.zipf_to_weight(max(0.0, z))))
        qwen_weight = hotword_qwen_weight(qwen_raw) if qwen_consensus else 0
        weight = max(wf_weight, qwen_weight)
        if qwen_consensus:
            bump("hotword_qwen_consensus")
            if qwen_weight > wf_weight:
                bump("hotword_qwen_lifted")
        add_evidence(key, norm, scale.weight_to_zipf(weight), CALIBRATED_PRECISION)
        hotword_pairs.add((key, norm))
        bump("hotword_rows_kept")

    # 人工同音/词频校准表语义是“权重下限（只抬不降）”。先把所有概率型来源在统一参考
    # 尺度池化，再把人工下限作为截断约束（MAP under lower-bound）：只抬到下限，不会
    # 像精确观测那样把高于下限的有效先验拉低（如 混沌工程 类别先验 32k vs 旧下限 3k）。
    # 同 pair 多条 override 是不同版本的逐级下限（如 座位 v1=80,000 / v2=250,000），
    # 取其最大目标作为唯一人工下限锚点。
    # sogou-expansion 只做“缺失词发现”：若该词已由基础库/项目/校准源提供证据，则忽略其
    # 低置信下限，避免像「搭盖」12→300 这样挤掉同前缀常用词（否则 dag 会把 搭个 挤出配额）。
    override_targets: dict[tuple[str, str], int] = {}
    # exact-* 来源是审定的「精确落位」：不参与 wordfreq/基础证据池求值，也不做只抬不降下限，
    # 用于罕见姓氏单字读音、易错地名/专名等必须可控、不可被现代语料词频抬飞的条目。
    exact_targets: dict[tuple[str, str], int] = {}
    non_sogou_override_pairs: set[tuple[str, str]] = set()
    for wr in load_weight_overrides(lock):
        bump("weight_override_rows_input")
        norm = normalize_word(wr.word)
        if not norm:
            bump("weight_override_invalid_skipped")
            continue
        key = pinyin_key_for(norm, None, wr.pinyin, overrides, syllables)
        if not key or not _project_pinyin_matches(norm, key, overrides):
            bump("weight_override_rejected_pinyin")
            continue
        target = max(1, min(MAX_WEIGHT, int(wr.weight)))
        pair = (key, norm)
        if wr.source_id.startswith("exact-"):
            exact_targets[pair] = max(exact_targets.get(pair, 0), target)
            bump("weight_override_exact")
            continue
        override_targets[pair] = max(override_targets.get(pair, 0), target)
        if not wr.source_id.startswith("sogou-expansion"):
            non_sogou_override_pairs.add(pair)

    # 搜狗低置信缺失词（target<2000 且基础/项目/校准源均无证据）：只按 80% 同键最低权
    # 召回，不额外吸收 wordfreq 证据，避免其被抬到正常候选层（搭盖 300 !=> 应约 12）。
    sogou_low_conf_missing = {
        pair for pair, target in override_targets.items()
        if pair not in non_sogou_override_pairs and target < 2_000 and pair not in evidence
    }

    all_pairs = set(evidence) | project_pairs | set(override_targets)
    base_weights: dict[tuple[str, str], int] = {}
    for key, word in all_pairs:
        pair = (key, word)
        ev = list(evidence.get(pair, ()))
        z_wf = _zipf(word)
        z_wf_ref = wf_reference.calibrate(z_wf)
        if pair in pinned_pairs:
            # pin 是显式参考锚点（与 v0.9.205 的 400,000 对齐），不与其他来源做数值 max。
            ev = [(scale.weight_to_zipf(PROJECT_PIN_WEIGHT), PIN_PRECISION)]
        else:
            project_cat = project_category_by_word.get(word)
            if project_cat is not None:
                # 项目词：类别 + 词长分层的参考曲线，按类别内 wordfreq 分位数校准（同尺度证据），
                # 不再用 category * multiplier、类别保底或 max()，也不重复叠加裸 wordfreq。
                bucket = length_bucket(word)
                cat_bucket = bucket if category_ref.has(project_cat, bucket) else "*"
                z_proj = category_ref.calibrate(project_cat, z_wf, (), cat_bucket)
                if z_proj is not None:
                    ev.append((z_proj, PROJECT_PRIOR_PRECISION))
                elif z_wf_ref is not None:
                    ev.append((z_wf_ref, WORD_FREQ_PRECISION))
                else:
                    ev.append((project_global_prior, CATEGORY_FALLBACK_PRECISION))
            elif z_wf_ref is not None and pair not in sogou_low_conf_missing:
                ev.append((z_wf_ref, WORD_FREQ_PRECISION))
        z_ref = pooled_reference(ev)
        if z_ref is None:
            continue
        w = max(1, min(MAX_WEIGHT, scale.zipf_to_weight(z_ref)))
        base_weights[pair] = w

    # 同键最低基础权重：用于低置信搜狗扩展词的 80% 封顶（只做缺失词发现）。
    key_min_weight: dict[str, int] = {}
    for (key, _word), w in base_weights.items():
        prev = key_min_weight.get(key)
        key_min_weight[key] = w if prev is None else min(prev, w)

    # 保留单字层，把统一参考尺度池化后的多字词合入。
    singles = {pair: w for pair, w in result.items() if len(pair[1]) == 1}
    result = {**singles, **base_weights}
    for pair, target in override_targets.items():
        key, word = pair
        old_w = base_weights.get(pair, 0)
        # 搜狗扩展词只用于缺失词发现：高置信词（target>=2000）按词频正常竞争；低置信
        # 缺失词（如 大故 708）同键已有词时压到该键最低权词的 80%，避免把 搭盖 12→300
        # 后挤占 dag 前缀补全配额（搭个 被挤出 24 个两字词名额）。
        if pair in sogou_low_conf_missing:
            floor = key_min_weight.get(key, 0)
            if floor > 0:
                target = min(target, max(1, floor * 4 // 5))
                bump("weight_override_sogou_capped")
        if target > old_w:
            result[pair] = target
            bump("weight_override_raised")
        else:
            bump("weight_override_noop")

    # 精确落位条目最后写入（覆盖 singles/base_weights 的自动估值），保证审定的罕见读音/地名权重精确可控。
    for pair, target in exact_targets.items():
        result[pair] = target
        bump("weight_override_exact_applied")

    # 白霜热词同键 Top1 保护（在人工 override 之后执行，确保最终结果生效）：
    # 只补缺词，不抢占既有非热词首选；既有 Top1 权重 <200 视为长尾弱词允许替代，
    # >=200 则把热词压到既有 Top1 的 90% 以下（防止「家师」压过「驾驶」）。
    non_hotword_top: dict[str, int] = {}
    for (key, _word), w in result.items():
        if (key, _word) in hotword_pairs:
            continue
        prev = non_hotword_top.get(key)
        if prev is None or w > prev:
            non_hotword_top[key] = w
    hotword_capped = 0
    for pair in hotword_pairs:
        if pair not in result:
            continue
        key, _word = pair
        top = non_hotword_top.get(key, 0)
        # 既有候选权重 <200 视为长尾弱词，允许热词补缺后成为首选（剪卡/落袋/马血等既有热词）；
        # >=200 视为有既有排序价值的词，热词不得抢占其 Top1（如 驾驶 3806 vs 家师、小伙 1305 vs 小活）。
        if top < HOTWORD_TOP1_PROTECT_MIN:
            continue
        cap = max(1, top * 9 // 10)
        if result[pair] > cap:
            result[pair] = cap
            hotword_capped += 1
    hotword_ceiling_capped = 0
    for pair in hotword_pairs:
        if pair in result and result[pair] > HOTWORD_MAX_WEIGHT:
            result[pair] = HOTWORD_MAX_WEIGHT
            hotword_ceiling_capped += 1
    if hotword_capped:
        stats["hotword_capped"] = hotword_capped
    if hotword_ceiling_capped:
        stats["hotword_ceiling_capped"] = hotword_ceiling_capped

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
    hotword_batches: Sequence[HotwordBatch] | None = None,
    hotword_qwen_signals: Sequence[HotwordQwenSignal] | None = None,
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
        if hotword_batches is not None:
            con.execute(
                "CREATE TABLE hotword_batches ("
                "batch_date TEXT NOT NULL, key TEXT NOT NULL, jp TEXT NOT NULL, "
                "value TEXT NOT NULL, pinyin TEXT NOT NULL, weight INTEGER NOT NULL DEFAULT 0)"
            )
            con.executemany(
                "INSERT INTO hotword_batches VALUES (?,?,?,?,?,?)",
                [
                    (hb.batch_date, hb.key, "".join(seg[0] for seg in hb.key.split("'") if seg),
                     hb.word, hb.pinyin, 0)
                    for hb in hotword_batches
                ],
            )
        if hotword_qwen_signals is not None:
            con.execute(
                "CREATE TABLE hotword_qwen_signals ("
                "value TEXT PRIMARY KEY, nsrc INTEGER NOT NULL, raw_max INTEGER NOT NULL, "
                "raw_sum INTEGER NOT NULL, sources TEXT NOT NULL)"
            )
            con.executemany(
                "INSERT INTO hotword_qwen_signals VALUES (?,?,?,?,?)",
                [
                    (sig.word, sig.nsrc, sig.raw_max, sig.raw_sum, sig.sources)
                    for sig in hotword_qwen_signals
                ],
            )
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
    ap.add_argument("--root", default=None, help="lock 中相对路径的解析根目录（默认由 lock 位置推断）")
    ap.add_argument("--level1", required=True)
    ap.add_argument("--stoplist", required=True)
    ap.add_argument("--syllables", required=True)
    ap.add_argument("--overrides", required=True)
    ap.add_argument("--out-db", required=True)
    ap.add_argument("--revision", default="2.2.0")
    args = ap.parse_args()
    lock = load_source_lock(Path(args.lock), Path(args.root) if args.root else None)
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
        f"pinyin_rejected={stats.get('calibrated_rejected_pinyin', 0)} "
        f"hotword_capped={stats.get('hotword_capped', 0)} "
        f"hotword_ceiling={stats.get('hotword_ceiling_capped', 0)} "
        f"hotword_qwen_consensus={stats.get('hotword_qwen_consensus', 0)} "
        f"hotword_qwen_lifted={stats.get('hotword_qwen_lifted', 0)} "
        f"hotword_qwen_table_missing={stats.get('hotword_qwen_table_missing', 0)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())