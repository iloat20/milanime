#!/usr/bin/env python3
"""把 iDvel/rime-ice 最新基础词库合并进米兰键盘（milaniem）的 msime-pinyin.db。

来源：https://github.com/iDvel/rime-ice
固定提交：a324536f15d62f0f46315c4ee93f58d01d294342（2026-12-14）
文件：cn_dicts/base.dict.yaml（GPL-3.0）
用法：python3 scripts/merge-rime-ice.py --dict cn_dicts/base.dict.yaml
只补充当前库里没有的 (全拼, 词) 条目，不改动已有词条与权重；新词保留原相对词频。
"""
import argparse, os, re, sqlite3, sys, unicodedata

TABLE_RE = re.compile(r"^tbl_(\d+)_([a-z])$")
VALID_SYL = re.compile(r"^[a-z]+$")

def strip_tone(s: str) -> str:
    out = []
    for ch in s:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        d = unicodedata.normalize("NFD", ch)
        out.append("".join(x for x in d if unicodedata.category(x) != "Mn"))
    return "".join(out)

def parse_dict(path: str):
    in_body = False
    for line in open(path, encoding="utf-8"):
        if not in_body:
            if line.strip() == "...":
                in_body = True
            continue
        if not line or line.startswith("#") or "\t" not in line:
            continue
        parts = line.rstrip("\n").split("\t")
        if len(parts) < 3:
            continue
        val = parts[0].strip()
        py = strip_tone(parts[1]).strip().lower()
        try:
            wt = int(float(parts[2]))
        except ValueError:
            continue
        syl = py.split()
        # 只收 2~5 个音节的纯汉字词；音节必须为纯 ASCII 拼音
        if not (2 <= len(syl) <= 5) or len(syl) != len(val):
            continue
        if not all(VALID_SYL.match(s) for s in syl):
            continue
        if not all("\u4e00" <= c <= "\u9fff" for c in val):
            continue
        if wt <= 0:
            continue
        key = "'".join(syl)
        jp = "".join(s[0] for s in syl)
        yield key, jp, val, wt, len(syl), syl[0][0]

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default="app/src/main/assets/dict/msime-pinyin.db")
    ap.add_argument("--dict", required=True)
    ap.add_argument("--min-weight", type=int, default=100, help="3~5 音节的权重下限")
    args = ap.parse_args()
    if not os.path.isfile(args.db):
        sys.exit(f"db not found: {args.db}")
    con = sqlite3.connect(args.db)
    tables = {}
    for (name,) in con.execute("select name from sqlite_master where type='table'"):
        m = TABLE_RE.match(name)
        if m:
            tables[(int(m.group(1)), m.group(2))] = name
    exist = set()
    for name in tables.values():
        exist.update(con.execute(f'select key, value from "{name}"'))
    added = 0; skipped_dup = 0; skipped_low = 0
    seen_new = set()
    for key, jp, val, wt, nsyl, first in parse_dict(args.dict):
        if nsyl >= 3 and wt < args.min_weight:
            skipped_low += 1
            continue
        if (key, val) in exist or (key, val) in seen_new:
            skipped_dup += 1
            continue
        table = tables.get((nsyl, first))
        if table is None:
            table = f"tbl_{nsyl}_{first}"
            con.execute(f'''CREATE TABLE "{table}" (
   "key" text, "jp" text, "value" text, "weight" integer default 0
)''')
            con.execute(f'CREATE INDEX "idx_key_{nsyl}_{first}" ON "{table}" (key)')
            con.execute(f'CREATE INDEX "idx_jp_{nsyl}_{first}" ON "{table}" (jp)')
            tables[(nsyl, first)] = table
        con.execute(f'insert into "{table}" (key, jp, value, weight) values (?, ?, ?, ?)',
                    (key, jp, val, min(wt, 1_000_000)))
        seen_new.add((key, val))
        added += 1
    con.commit()
    con.execute("VACUUM")
    con.execute("ANALYZE")
    con.commit()
    print(f"added={added} dup={skipped_dup} low={skipped_low}")
    con.close()

if __name__ == "__main__":
    main()
