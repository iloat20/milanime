#!/usr/bin/env python3
"""把本项目原创常用/流行/金融经济词库幂等合并进米兰键盘（milanime）的运行时词典。

离线、可复现：
  数据源：tools/lexicon/common_lexicon.tsv（本项目原创手写，无第三方版权）
  输出 1：app/src/main/assets/dict/msime-pinyin.db  （纯汉字词条）
  输出 2：app/src/main/assets/dict/msime-english.db （含拉丁字母/数字的展示词，如 ETF、A股、K线）

TSV 列（TAB 分隔，`#` 开头为注释，空行跳过）：
  词 <TAB> 全拼（音节空格或单引号分隔，可带声调） <TAB> 类别 <TAB> priority（可选：pin）
  weight 不再手写，统一由 wordfreq zipf + 类别先验自动计算。

规则：
  * 已存在相同 (key, value)：只在现有权重低于新词时提升权重，绝不下调、不覆盖既有候选；
  * 新词权重由 wordfreq + 类别先验自动计算，避免手工档位漂移；
  * 纯汉字词条进入 tbl_<音节数>_<首字母>（>7 音节进 tbl_others_<首字母>）；
  * 含拉丁字母/数字的展示词进入 english_words（word=小写全拼连写，display=词）；
  * 有实际写入时才 VACUUM/ANALYZE（幂等重跑不重排页，保持产物哈希稳定）；结束做 integrity_check。

用法：
  python3 scripts/merge-common-lexicon.py
  python3 scripts/merge-common-lexicon.py --db <pinyin.db> --en-db <english.db> --tsv <common.tsv>
"""
import argparse
import os
import re
import sqlite3
import sys
import unicodedata

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from tools.lexicon_clean import project_auto_weight  # noqa: E402
from wordfreq import zipf_frequency  # noqa: E402

TABLE_RE = re.compile(r"^tbl_(\d+)_([a-z])$")
SYL_RE = re.compile(r"^[a-z]+$")
HANZI_RE = re.compile(r"^[\u4e00-\u9fff]+$")
# 展示词里允许出现的拉丁字母/数字/常见间隔符
LATIN_OK = re.compile(r"[A-Za-z0-9]")



def strip_tone(s: str) -> str:
    """去声调标记；ü/ǖ/ǘ/ǚ/ǜ 统一转 v；小写化。"""
    out = []
    for ch in s:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        d = unicodedata.normalize("NFD", ch)
        out.append("".join(x for x in d if unicodedata.category(x) != "Mn"))
    return "".join(out).strip().lower()


def parse_tsv(path: str):
    """产出 (value, segments, weight, category)；weight 由词频 + 类别先验计算。"""
    rows = []
    with open(path, encoding="utf-8") as fh:
        for lineno, line in enumerate(fh, 1):
            line = line.rstrip("\n")
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                sys.exit(f"TSV 列数不足（{path}:{lineno}）: {line!r}")
            value = parts[0].strip()
            pinyin = parts[1].strip()
            category = parts[2].strip() or "未分类"
            priority = parts[3].strip().lower() if len(parts) > 3 else ""
            if priority not in ("", "pin"):
                sys.exit(f"未知 priority {priority!r}（{path}:{lineno}）")
            if not value:
                continue
            segments = [strip_tone(x) for x in re.split(r"[\s']+", pinyin) if x]
            segments = [s for s in segments if s]
            weight = project_auto_weight(value, zipf_frequency(value, "zh"), category, priority)
            rows.append((value, segments, weight, category))
    return rows


def pinyin_table(con: sqlite3.Connection, nsyl: int, initial: str) -> str:
    """返回目标表名；缺表则按现有 schema 建表并补索引。"""
    if nsyl > 7:
        name = f"tbl_others_{initial}"
    else:
        name = f"tbl_{nsyl}_{initial}"
    exists = con.execute(
        "select 1 from sqlite_master where type='table' and name=?", (name,)
    ).fetchone()
    if not exists:
        con.execute(
            f'CREATE TABLE "{name}" ( '
            '"key" text, "jp" text, "value" text, "weight" integer default 0 )'
        )
        con.execute(f'CREATE INDEX "idx_key_{name}" ON "{name}" (key)')
        con.execute(f'CREATE INDEX "idx_jp_{name}" ON "{name}" (jp)')
    return name


def main() -> int:
    ap = argparse.ArgumentParser(description="合并原创常用词库到运行时词典")
    ap.add_argument("--db", default="app/src/main/assets/dict/msime-pinyin.db")
    ap.add_argument("--en-db", default="app/src/main/assets/dict/msime-english.db")
    ap.add_argument("--tsv", default="tools/lexicon/common_lexicon.tsv")
    args = ap.parse_args()

    for p in (args.db, args.en_db, args.tsv):
        if not os.path.isfile(p):
            sys.exit(f"缺少文件: {p}")

    rows = parse_tsv(args.tsv)
    print(f"TSV 解析条目: {len(rows)}")

    pcon = sqlite3.connect(args.db)
    econ = sqlite3.connect(args.en_db)

    # 现有 (key, value) 集合（pinyin）
    p_tables = [
        r[0] for r in pcon.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )
    ]
    exist_p = set()
    for t in p_tables:
        exist_p.update(pcon.execute(f'select key, value from "{t}"'))
    exist_e = set(econ.execute("select word, display from english_words"))

    added_p = raised_p = skipped_p = 0
    added_e = raised_e = skipped_e = 0
    by_category = {}
    seen = set()

    for value, segments, weight, category in rows:
        tag = (value, tuple(segments))
        if tag in seen:
            continue
        seen.add(tag)

        by_category.setdefault(category, {"added": 0, "skipped": 0})

        is_hanzi = bool(HANZI_RE.match(value))
        if not is_hanzi:
            # 展示词 → english_words；word 为全拼连写小写
            if not segments or not all(SYL_RE.match(s) for s in segments):
                skipped_e += 1
                by_category[category]["skipped"] += 1
                continue
            word = "".join(segments)
            if not word.isascii() or not word:
                skipped_e += 1
                by_category[category]["skipped"] += 1
                continue
            if (word, value) in exist_e:
                cur = econ.execute(
                    "select weight from english_words where word=? and display=?",
                    (word, value),
                ).fetchone()[0]
                if weight > cur:
                    econ.execute(
                        "update english_words set weight=? where word=? and display=?",
                        (weight, word, value),
                    )
                    raised_e += 1
                else:
                    skipped_e += 1
                    by_category[category]["skipped"] += 1
                continue
            econ.execute(
                "insert into english_words (word, display, weight) values (?, ?, ?)",
                (word, value, weight),
            )
            exist_e.add((word, value))
            added_e += 1
            by_category[category]["added"] += 1
            continue

        # 纯汉字 → pinyin 表；音节数必须与字数一致，否则跳过（避免错配）
        if len(segments) != len(value):
            skipped_p += 1
            by_category[category]["skipped"] += 1
            continue
        if not all(SYL_RE.match(s) for s in segments):
            skipped_p += 1
            by_category[category]["skipped"] += 1
            continue
        key = "'".join(segments)
        jp = "".join(s[0] for s in segments)
        initial = segments[0][0]
        table = pinyin_table(pcon, len(segments), initial)

        if (key, value) in exist_p:
            cur = pcon.execute(
                f'select weight from "{table}" where key=? and value=?',
                (key, value),
            ).fetchone()
            cur_w = cur[0] if cur else 0
            if weight > cur_w:
                pcon.execute(
                    f'update "{table}" set weight=? where key=? and value=?',
                    (weight, key, value),
                )
                raised_p += 1
            else:
                skipped_p += 1
                by_category[category]["skipped"] += 1
            continue

        pcon.execute(
            f'insert into "{table}" (key, jp, value, weight) values (?, ?, ?, ?)',
            (key, jp, value, weight),
        )
        exist_p.add((key, value))
        added_p += 1
        by_category[category]["added"] += 1

    wrote = (added_p + raised_p + added_e + raised_e) > 0
    pcon.commit()
    econ.commit()
    # 仅在有实际写入时才 VACUUM/ANALYZE：幂等重跑不重排页，保持产物哈希稳定
    if wrote:
        pcon.execute("VACUUM")
        pcon.execute("ANALYZE")
        econ.execute("ANALYZE")
        pcon.commit()

    chk = pcon.execute("PRAGMA integrity_check").fetchone()[0]
    e_chk = econ.execute("PRAGMA integrity_check").fetchone()[0]

    print(f"pinyin.db: 新增 {added_p}，提权 {raised_p}，跳过 {skipped_p}")
    print(f"english.db: 新增 {added_e}，提权 {raised_e}，跳过 {skipped_e}")
    print("分类明细:")
    for cat, stat in sorted(by_category.items()):
        print(f"  {cat}: 新增 {stat['added']}，跳过 {stat['skipped']}")
    print(f"integrity_check pinyin={chk} english={e_chk}")
    if chk != "ok" or e_chk != "ok":
        sys.exit("integrity_check 失败")
    return 0


if __name__ == "__main__":
    sys.exit(main())
