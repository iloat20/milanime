#!/usr/bin/env python3
"""生成词典覆盖审计用的基准清单（可复现）。

产出（均在 tools/lexicon/ 下）：
  level1_3500.tsv          一级字表 3500 字（由 fetch_benchmark.py 生成）
  common_words_benchmark.tsv  现代汉语常用双/三/五字词基准（wordfreq 中文高频词）
  idioms_benchmark.tsv     四字成语基准（chinese-xinhua，按 wordfreq 词频排序）

依赖：pip install pypinyin wordfreq
来源与许可见 SOURCES.md。基准清单仅用于覆盖核对；写入词典的词条以
scripts/audit-dict-coverage.py --fix 与 supplement_common.tsv 为准。
"""
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(__file__)
RAW = os.path.join(HERE, "raw")
HAN = re.compile(r"^[\u4e00-\u9fff]+$")
WORD_TOPN = 30000  # 取高频前 3 万作为常用词基准


def build_level1() -> None:
    subprocess.run([sys.executable, os.path.join(HERE, "fetch_benchmark.py")], check=True)


def build_words() -> None:
    import wordfreq

    freq = wordfreq.get_frequency_dict("zh", wordlist="best")
    cand = [(w, f) for w, f in freq.items() if HAN.match(w) and 2 <= len(w) <= 5]
    cand.sort(key=lambda x: -x[1])
    cand = cand[:WORD_TOPN]
    out = os.path.join(HERE, "common_words_benchmark.tsv")
    with open(out, "w", encoding="utf-8") as fh:
        fh.write("# 常用词基准（wordfreq zh 高频，纯汉字 2-5 字，按词频降序）\n")
        fh.write("# 来源：wordfreq (MIT/Apache-2.0) https://pypi.org/project/wordfreq/\n")
        fh.write("# 列：词\t字数\t词频(原始频率，仅用于排序)\n")
        for w, f in cand:
            fh.write(f"{w}\t{len(w)}\t{f:.6e}\n")
    print(f"写入 {out}，{len(cand)} 词")


def build_idioms() -> None:
    import wordfreq

    freq = wordfreq.get_frequency_dict("zh", wordlist="best")
    src = os.path.join(RAW, "xh_idiom.json")
    data = json.load(open(src, encoding="utf-8"))
    rows = []
    for x in data:
        w = x.get("word", "")
        if len(w) == 4 and HAN.match(w):
            rows.append((w, x.get("pinyin", ""), freq.get(w, 0.0)))
    rows.sort(key=lambda r: -r[2])
    out = os.path.join(HERE, "idioms_benchmark.tsv")
    with open(out, "w", encoding="utf-8") as fh:
        fh.write("# 四字成语基准（chinese-xinhua，按 wordfreq 词频降序）\n")
        fh.write("# 来源：https://github.com/pwxcoo/chinese-xinhua （仅作覆盖核对清单）\n")
        fh.write("# 列：成语\t拼音\t词频\n")
        for w, py, f in rows:
            fh.write(f"{w}\t{py}\t{f:.6e}\n")
    print(f"写入 {out}，{len(rows)} 成语")


def main() -> int:
    build_level1()
    build_words()
    build_idioms()
    return 0


if __name__ == "__main__":
    sys.exit(main())
