#!/usr/bin/env python3
"""米兰键盘（milaniem）拼音词典覆盖审计与幂等补全脚本。

只读写词典数据与审计产物，不触碰 Rust / Kotlin / Gradle / APK。

基准清单（tools/lexicon/，来源见 tools/lexicon/SOURCES.md）：
  level1_3500.tsv            《通用规范汉字表》一级 3500 字（含参考拼音）
  common_words_benchmark.tsv wordfreq 中文高频纯汉字词（2-5 字，按词频排序）
  idioms_benchmark.tsv        四字成语清单（chinese-xinhua，按词频排序）

用法：
  # 只审计，输出缺失字/词、覆盖率、抽查拼音候选；不写库
  python3 scripts/audit-dict-coverage.py

  # 缺字 / 缺多音字读音 / 核心抽查不达标时以非零退出（CI 可用）
  python3 scripts/audit-dict-coverage.py --check

  # 幂等补全：缺失一级字、缺失多音字读音、supplement_common.tsv 中的常见词/成语
  python3 scripts/audit-dict-coverage.py --fix

  # 同时把基准中达到词频阈值且通过过滤的常见词/成语一并补入（默认关闭，仅补 supplement）
  python3 scripts/audit-dict-coverage.py --fix --fix-benchmark

抽查示例：
  python3 scripts/audit-dict-coverage.py --sample ji,zhong,guo,shi,yi,bu,jizizai
"""
import argparse
import os
import re
import sqlite3
import sys
import unicodedata
from collections import defaultdict

HAN_RE = re.compile(r"^[\u4e00-\u9fff]+$")
TABLE_RE = re.compile(r"^tbl_(\d+)_([a-z])$")
SYL_RE = re.compile(r"^[a-z]+$")

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
DEFAULT_DB = os.path.join(ROOT, "app", "src", "main", "assets", "dict", "msime-pinyin.db")
DEFAULT_L1 = os.path.join(ROOT, "tools", "lexicon", "level1_3500.tsv")
DEFAULT_WORDS = os.path.join(ROOT, "tools", "lexicon", "common_words_benchmark.tsv")
DEFAULT_IDIOMS = os.path.join(ROOT, "tools", "lexicon", "idioms_benchmark.tsv")
DEFAULT_SUPP = os.path.join(ROOT, "tools", "lexicon", "supplement_common.tsv")

# 新词权重档位（均低于库内顶级常用词：单字百万级、双字十万级）
NEW_CHAR_WEIGHT = 6000      # 新补一级常用字：高于生僻字(权重 9/0)，不抢既有常用字
NEW_READING_WEIGHT = 5000    # 新补多音字读音
NEW_WORD_WEIGHT = 10000      # 新补常见双/三字词
NEW_IDIOM_WEIGHT = 6000      # 新补四字成语
NEW_WORD_CAP = 20000         # 任何新词权重上限
# 基准自动补入的词频阈值（wordfreq 原始频率）；低于阈值视为非常用词，不自动写入
DEFAULT_WORD_FREQ = 5e-7
DEFAULT_IDIOM_FREQ = 1e-7

# 抽查必须命中的核心常用词
CORE_WORDS = ["你好", "今天", "中国", "微信", "人工智能", "画蛇添足"]
# 明确不收录的伪词 / 非词（jizizai 为逐字拼接，非真实词）
KNOWN_PSEUDO = {"jizizai"}


def strip_tone(s: str) -> str:
    out = []
    for ch in s:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        d = unicodedata.normalize("NFD", ch)
        out.append("".join(x for x in d if unicodedata.category(x) != "Mn"))
    return "".join(out).strip().lower()


def read_tsv(path: str):
    rows = []
    if not os.path.isfile(path):
        return rows
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            rows.append(line.split("\t"))
    return rows


def pinyin_for(text: str):
    """用 pypinyin 取无声调拼音（ü→v）；失败返回 None。"""
    try:
        from pypinyin import Style, lazy_pinyin

        seg = [strip_tone(x) for x in lazy_pinyin(text, style=Style.NORMAL)]
        if seg and all(seg):
            return seg
    except Exception:
        pass
    return None


class DictIndex:
    def __init__(self, db: str):
        self.db = db
        self.con = sqlite3.connect(db)
        self.tables = [
            r[0]
            for r in self.con.execute(
                "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%'"
            )
        ]
        self.single_tables = [t for t in self.tables if re.match(r"^tbl_1_[a-z]$", t)]
        # value -> set(全拼 key)，单字读音
        self.char_readings = defaultdict(set)
        # 全部展示词集合
        self.values = set()
        # (key, value) -> weight
        self.entry_weight = {}
        # 库内已出现过的合法音节（用于校验拼音）
        self.syllables = set()
        self._load()

    def _load(self) -> None:
        for t in self.tables:
            for key, value, weight in self.con.execute(
                f'SELECT key, value, weight FROM "{t}"'
            ):
                self.values.add(value)
                self.entry_weight[(key, value)] = weight
                for syl in key.split("'"):
                    if SYL_RE.match(syl):
                        self.syllables.add(syl)
                if len(value) == 1:
                    for syl in key.split("'"):
                        if SYL_RE.match(syl):
                            self.char_readings[value].add(syl)

    def table_for(self, segments) -> str:
        n = len(segments)
        initial = segments[0][0]
        name = f"tbl_others_{initial}" if n > 7 else f"tbl_{n}_{initial}"
        exists = self.con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)
        ).fetchone()
        if not exists:
            self.con.execute(
                f'CREATE TABLE "{name}" ( '
                '"key" text, "jp" text, "value" text, "weight" integer default 0 )'
            )
            self.con.execute(f'CREATE INDEX "idx_key_{name}" ON "{name}" (key)')
            self.con.execute(f'CREATE INDEX "idx_jp_{name}" ON "{name}" (jp)')
            self.tables.append(name)
        return name

    def valid_syllables(self, segments) -> bool:
        return all(SYL_RE.match(s) for s in segments) and all(
            s in self.syllables or s in _EXTRA_SYL for s in segments
        )


# 库内可能未单列、但拼音方案合法的音节（补全白名单）
_EXTRA_SYL = {
    "bo", "po", "mo", "fo", "de", "te", "ne", "le", "ge", "ke", "he", "ji", "qi",
    "xi", "zhi", "chi", "shi", "ri", "zi", "ci", "si", "yi", "wu", "yu", "ye",
    "yue", "yuan", "yin", "yun", "ying", "wa", "wo", "wai", "wei", "wan", "wen",
    "wang", "weng", "ya", "yao", "you", "yan", "yin", "yang", "yong", "ju", "qu",
    "xu", "zhu", "chu", "shu", "ru", "zu", "cu", "su", "duan", "tuan", "nuan",
    "luan", "guan", "kuan", "huan", "juan", "quan", "xuan", "zhuan", "chuan",
    "shuan", "zuan", "cuan", "suan", "bia", "pou", "den", "nou", "sou", "tei",
    "dia", "rua", "nve", "lve", "jiong", "qiong", "xiong",
    # 叹词/语气词音节（库内已有 m / ng / o / yo 同类条目）
    "hng", "ng", "m", "o", "yo", "ê",
}


def audit_chars(idx: DictIndex, l1_path: str):
    rows = read_tsv(l1_path)
    missing, miss_reading, bad_reading = [], [], []
    for sn, ch, pin, *_ in rows:
        ref = set(pin.split("、")) if pin else set()
        db = idx.char_readings.get(ch, set())
        if ch not in idx.values:
            missing.append((ch, pin))
        elif ref - db:
            miss_reading.append((ch, sorted(ref), sorted(db)))
        if db and ref:
            extra = db - ref
            if extra:
                bad_reading.append((ch, sorted(db), sorted(ref)))
    total = len(rows)
    present = total - len(missing)
    return {
        "total": total,
        "present": present,
        "missing": missing,
        "missing_reading": miss_reading,
        "bad_reading": bad_reading,
        "coverage": present / total if total else 0.0,
    }


def _load_benchmark_words(path: str):
    out = []
    for parts in read_tsv(path):
        if len(parts) < 2:
            continue
        w = parts[0]
        try:
            freq = float(parts[2]) if len(parts) >= 3 else 0.0
        except ValueError:
            freq = 0.0
        if HAN_RE.match(w):
            out.append((w, len(w), freq))
    return out


def audit_words(idx: DictIndex, words_path: str, idioms_path: str):
    res = {"by_len": defaultdict(lambda: [0, 0]), "missing": [], "idioms": {}}
    for w, n, freq in _load_benchmark_words(words_path):
        res["by_len"][n][0] += 1
        if w in idx.values:
            res["by_len"][n][1] += 1
        else:
            res["missing"].append((w, n, freq))
    # 成语
    idiom_rows = []
    for parts in read_tsv(idioms_path):
        if len(parts) < 2:
            continue
        w, py = parts[0], parts[1]
        try:
            freq = float(parts[2]) if len(parts) >= 3 else 0.0
        except ValueError:
            freq = 0.0
        if HAN_RE.match(w) and len(w) == 4:
            idiom_rows.append((w, py, freq))
    total_i = len(idiom_rows)
    present_i = sum(w in idx.values for w, _, _ in idiom_rows)
    missing_i = [(w, py, f) for w, py, f in idiom_rows if w not in idx.values]
    res["idioms"] = {
        "total": total_i,
        "present": present_i,
        "missing": missing_i,
        "missing_count": len(missing_i),
        "coverage": present_i / total_i if total_i else 0.0,
    }
    return res


def sample_check(idx: DictIndex, samples):
    out = []
    for raw in samples:
        raw = raw.strip().lower()
        if not raw:
            continue
        segs = raw.split("'")
        rec = {"input": raw, "kind": "word" if len(segs) > 1 else "char"}
        if len(segs) == 1:
            initial = segs[0][0]
            t = f"tbl_1_{initial}"
            if t in idx.single_tables:
                rows = idx.con.execute(
                    f'SELECT value, weight FROM "{t}" WHERE key=? ORDER BY weight DESC',
                    (segs[0],),
                ).fetchall()
                rec["total"] = len(rows)
                rec["top8"] = rows[:8]
                if raw == "ji":
                    for rank, (v, w) in enumerate(rows, 1):
                        if v == "挤":
                            rec["ji_rank"] = rank
                            rec["ji_weight"] = w
                            break
            else:
                rec["error"] = f"缺表 {t}"
        else:
            n = len(segs)
            initial = segs[0][0]
            t = f"tbl_others_{initial}" if n > 7 else f"tbl_{n}_{initial}"
            if t in idx.tables:
                key = "'".join(segs)
                rows = idx.con.execute(
                    f'SELECT value, weight FROM "{t}" WHERE key=? ORDER BY weight DESC LIMIT 10',
                    (key,),
                ).fetchall()
                rec["hits"] = rows
            else:
                rec["error"] = f"缺表 {t}"
        out.append(rec)
    return out


def core_check(idx: DictIndex):
    res = {}
    for w in CORE_WORDS:
        res[w] = w in idx.values
    return res


# ---------- 补全 ----------

def _upsert(con, table, key, jp, value, weight):
    existing = con.execute(
        f'SELECT weight FROM "{table}" WHERE key=? AND value=?', (key, value)
    ).fetchone()
    if existing:
        cur = existing[0]
        if weight > cur:  # 只提权，绝不下调
            con.execute(
                f'UPDATE "{table}" SET weight=? WHERE key=? AND value=?',
                (weight, key, value),
            )
            return "raised"
        return "skip"
    con.execute(
        f'INSERT INTO "{table}" (key, jp, value, weight) VALUES (?, ?, ?, ?)',
        (key, jp, value, weight),
    )
    return "added"


def fix_db(idx: DictIndex, args, char_audit, word_audit):
    con = idx.con
    added = defaultdict(int)
    raised = defaultdict(int)
    skipped = defaultdict(int)

    def bin_act(act, bucket):
        if act == "added":
            added[bucket] += 1
        elif act == "raised":
            raised[bucket] += 1
        else:
            skipped[bucket] += 1

    # 1) 缺失一级字 + 缺失多音字读音
    for ch, pin in char_audit["missing"]:
        segs = pinyin_for(ch)
        if not segs or not idx.valid_syllables(segs):
            skipped["char_pinyin"] += 1
            continue
        seg = segs[0]
        table = idx.table_for([seg])
        key = seg
        jp = seg[0]
        bin_act(_upsert(con, table, key, jp, ch, NEW_CHAR_WEIGHT), "char")

    for ch, ref, db in char_audit["missing_reading"]:
        # 补齐基准中存在、库内缺失的读音
        ref_set = set(ref)
        for seg in sorted(ref_set - set(db)):
            if not SYL_RE.match(seg) or (seg not in idx.syllables and seg not in _EXTRA_SYL):
                skipped["reading_pinyin"] += 1
                continue
            table = idx.table_for([seg])
            bin_act(_upsert(con, table, seg, seg[0], ch, NEW_READING_WEIGHT), "reading")

    # 2) supplement_common.tsv 显式词条
    supp = read_tsv(args.supplement)
    for parts in supp:
        if len(parts) < 2:
            continue
        value, py = parts[0].strip(), parts[1].strip()
        weight = int(parts[2]) if len(parts) >= 3 and parts[2].strip() else NEW_WORD_WEIGHT
        weight = min(max(weight, 1), NEW_WORD_CAP)
        segments = [strip_tone(x) for x in re.split(r"[\s']+", py) if x]
        if not HAN_RE.match(value) or len(segments) != len(value):
            skipped["supp_format"] += 1
            continue
        if not idx.valid_syllables(segments):
            skipped["supp_pinyin"] += 1
            continue
        table = idx.table_for(segments)
        key = "'".join(segments)
        jp = "".join(s[0] for s in segments)
        bucket = "idiom" if len(value) == 4 else "word"
        bin_act(_upsert(con, table, key, jp, value, weight), bucket)

    # 3) 可选：基准中达到词频阈值且通过过滤的常见词/成语
    if args.fix_benchmark:
        for w, n, freq in word_audit["missing"]:
            if freq < args.word_freq:
                continue
            if not _benchmark_word_ok(w, idx):
                skipped["bench_filter"] += 1
                continue
            segments = pinyin_for(w)
            if not segments or len(segments) != len(w) or not idx.valid_syllables(segments):
                skipped["bench_pinyin"] += 1
                continue
            weight = NEW_IDIOM_WEIGHT if n == 4 else NEW_WORD_WEIGHT
            table = idx.table_for(segments)
            key = "'".join(segments)
            jp = "".join(s[0] for s in segments)
            bucket = "idiom" if n == 4 else "word"
            bin_act(_upsert(con, table, key, jp, w, weight), bucket)
        for w, py, freq in word_audit["idioms"]["missing"]:
            if freq < args.idiom_freq:
                continue
            if not _benchmark_word_ok(w, idx):
                skipped["bench_filter"] += 1
                continue
            segments = [strip_tone(x) for x in re.split(r"\s+", py) if x]
            if len(segments) != 4 or not idx.valid_syllables(segments):
                segments = pinyin_for(w)
            if not segments or len(segments) != 4 or not idx.valid_syllables(segments):
                skipped["bench_pinyin"] += 1
                continue
            table = idx.table_for(segments)
            key = "'".join(segments)
            jp = "".join(s[0] for s in segments)
            bin_act(_upsert(con, table, key, jp, w, NEW_IDIOM_WEIGHT), "idiom")

    # 数据版本递增（不动引擎读取的 format_version；另立 data_revision 行）
    con.execute(
        "INSERT OR REPLACE INTO metadata(name, value) VALUES('data_revision', ?)",
        (args.revision,),
    )
    con.commit()
    wrote = sum(added.values()) + sum(raised.values()) > 0
    if wrote:
        con.execute("VACUUM")
        con.execute("ANALYZE")
        con.commit()
    chk = con.execute("PRAGMA integrity_check").fetchone()[0]
    return added, raised, skipped, wrote, chk


# 音译人名 / 逐字拼接常见后缀，命中即判为不可自动写入的碎片
_TRANS_SUFFIX = (
    "斯", "克", "格", "德", "拉", "尔", "什", "夫", "特", "利", "里", "马", "布",
    "洛", "瓦", "亚", "奥", "卡", "尼", "罗", "多", "贝", "维", "巴", "帕", "米",
    "瑟", "埃", "杜", "蒙", "安", "图", "伦", "妮", "娅", "莎", "姆", "迪", "扬",
)


def _benchmark_word_ok(w: str, idx: DictIndex) -> bool:
    if not HAN_RE.match(w) or not (2 <= len(w) <= 5):
        return False
    # 音译碎片：双字且以后缀字结尾
    if len(w) == 2 and w[1] in _TRANS_SUFFIX:
        return False
    return True


def main() -> int:
    ap = argparse.ArgumentParser(description="拼音词典覆盖审计与幂等补全")
    ap.add_argument("--db", default=DEFAULT_DB)
    ap.add_argument("--level1", default=DEFAULT_L1)
    ap.add_argument("--words", default=DEFAULT_WORDS)
    ap.add_argument("--idioms", default=DEFAULT_IDIOMS)
    ap.add_argument("--supplement", default=DEFAULT_SUPP)
    ap.add_argument("--sample", default="ji,zhong,guo,shi,yi,bu,jizizai")
    ap.add_argument("--check", action="store_true", help="缺口未达标时非零退出")
    ap.add_argument("--fix", action="store_true", help="幂等写入补全")
    ap.add_argument("--fix-benchmark", action="store_true", help="连带补入达阈值的基准词")
    ap.add_argument("--word-freq", type=float, default=DEFAULT_WORD_FREQ)
    ap.add_argument("--idiom-freq", type=float, default=DEFAULT_IDIOM_FREQ)
    ap.add_argument("--revision", default="2.0.47", help="写入 metadata.data_revision 的数据版本号")
    ap.add_argument("--json", action="store_true", help="输出 JSON 报告")
    args = ap.parse_args()

    idx = DictIndex(args.db)
    char_audit = audit_chars(idx, args.level1)
    word_audit = audit_words(idx, args.words, args.idioms)
    samples = sample_check(idx, args.sample.split(","))
    core = core_check(idx)

    fix_stat = None
    if args.fix:
        added, raised, skipped, wrote, chk = fix_db(idx, args, char_audit, word_audit)
        fix_stat = {
            "added": dict(added),
            "raised": dict(raised),
            "skipped": dict(skipped),
            "wrote": wrote,
            "integrity": chk,
        }
        # 补全后重建索引并重新审计（反映写入后的真实状态）
        idx = DictIndex(args.db)
        char_audit = audit_chars(idx, args.level1)
        word_audit = audit_words(idx, args.words, args.idioms)
        samples = sample_check(idx, args.sample.split(","))
        core = core_check(idx)

    report = {
        "db": args.db,
        "chars": {
            "total": char_audit["total"],
            "present": char_audit["present"],
            "coverage": round(char_audit["coverage"], 4),
            "missing": char_audit["missing"],
            "missing_reading": char_audit["missing_reading"],
            "bad_reading_count": len(char_audit["bad_reading"]),
        },
        "words": {
            "by_len": {str(k): {"present": v[1], "total": v[0]} for k, v in word_audit["by_len"].items()},
            "missing_count": len(word_audit["missing"]),
            "idioms": {
                "total": word_audit["idioms"]["total"],
                "present": word_audit["idioms"]["present"],
                "coverage": round(word_audit["idioms"]["coverage"], 4),
                "missing_count": len(word_audit["idioms"]["missing"]),
            },
        },
        "core": core,
        "samples": samples,
        "fix": fix_stat,
    }

    if args.json:
        import json as _json

        print(_json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print("=== 一级字覆盖 ===")
        print(f"  总数 {char_audit['total']}，已收录 {char_audit['present']}，"
              f"覆盖率 {char_audit['coverage']*100:.2f}%")
        if char_audit["missing"]:
            print(f"  缺字 {len(char_audit['missing'])}: {char_audit['missing'][:20]}")
        if char_audit["missing_reading"]:
            print(f"  缺多音字读音 {len(char_audit['missing_reading'])}: "
                  f"{char_audit['missing_reading'][:20]}")
        print("=== 常用词覆盖（按字数）===")
        for n, (tot, pres) in sorted(word_audit["by_len"].items()):
            print(f"  {n} 字: {pres}/{tot}（{pres/tot*100:.1f}%）")
        idm = word_audit["idioms"]
        print(f"=== 成语覆盖: {idm['present']}/{idm['total']} "
              f"（{idm['coverage']*100:.1f}%），缺 {idm['missing_count']} ===")
        print("=== 核心常用词抽查 ===")
        for w, ok in core.items():
            print(f"  {'✓' if ok else '✗'} {w}")
        print("=== 拼音候选抽查 ===")
        for s in samples:
            if s["kind"] == "char":
                extra = ""
                if "ji_rank" in s:
                    extra = f"；「挤」排名 {s['ji_rank']}（权重 {s['ji_weight']}）"
                print(f"  {s['input']}: 候选 {s.get('total',0)}，top8={[v for v,_ in s.get('top8',[])]}{extra}")
            else:
                print(f"  {s['input']}: hits={[v for v,_ in s.get('hits',[])]}")
        if fix_stat:
            print("=== 补全统计 ===")
            print(f"  新增 {fix_stat['added']}，提权 {fix_stat['raised']}，跳过 {fix_stat['skipped']}")
            print(f"  integrity_check: {fix_stat['integrity']}")

    # --check：缺字 / 缺读音 / 核心词未命中 视为不达标
    fail = []
    if char_audit["missing"]:
        fail.append(f"缺字 {len(char_audit['missing'])}")
    if char_audit["missing_reading"]:
        fail.append(f"缺多音字读音 {len(char_audit['missing_reading'])}")
    for w, ok in core.items():
        if not ok:
            fail.append(f"核心词未命中:{w}")
    if args.check and fail:
        print("CHECK 未通过：" + "；".join(fail), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
