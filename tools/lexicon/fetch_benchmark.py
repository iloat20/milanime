#!/usr/bin/env python3
"""生成《通用规范汉字表》一级字表 3500 字基准清单 level1_3500.tsv。

权威规范：国务院《通用规范汉字表》(国发〔2013〕23号，2013-06-05 公布)，
  官方 PDF（扫描件，无文本层）：
  https://www.gov.cn/xxgk/pub/govpublic/mrlm/201308/W020130822615096093968.pdf

机器可读来源：npm 包 `togscc` v1.3.1（MIT 许可证，数据转录自上述规范汉字表，
  8105 字按官方字序排列）：
  https://registry.npmjs.org/togscc/-/togscc-1.3.1.tgz
  解压于 raw/togscc/package/data/{characters.txt,pinyin.duo.json}。
  已验证：前 3500 字即一级字表——与汉语国学站点按序号列出的 400 个一级卡片
  （raw/gfc_l1*.html，1-100 / 1001-1100 / 2001-2100 / 3001-3100）逐一比对，
  400 字全部落在前 3500 内、无一字落入 3501 之后。

输出：tools/lexicon/level1_3500.tsv
  列：序号  汉字  参考拼音(多音字顿号分隔，去声调)
幂等：相同输入产出相同 TSV。
"""
import json
import os
import re
import sys
import unicodedata

HERE = os.path.dirname(__file__)
RAW = os.path.join(HERE, "raw", "togscc", "package", "data")
OUT = os.path.join(HERE, "level1_3500.tsv")
LEVEL1_N = 3500


def strip_tone(s: str) -> str:
    out = []
    for ch in s:
        if ch in "üǖǘǚǜ":
            out.append("v")
            continue
        d = unicodedata.normalize("NFD", ch)
        out.append("".join(x for x in d if unicodedata.category(x) != "Mn"))
    return "".join(out).strip().lower()


def main() -> int:
    chars = [c.strip() for c in open(os.path.join(RAW, "characters.txt"), encoding="utf-8") if c.strip()]
    single = [x.strip() for x in open(os.path.join(RAW, "pinyin.txt"), encoding="utf-8") if x.strip()]
    duo = json.load(open(os.path.join(RAW, "pinyin.duo.json"), encoding="utf-8"))
    if len(chars) < LEVEL1_N:
        sys.exit(f"togscc 字数不足：{len(chars)}")

    rows = []
    for i, ch in enumerate(chars[:LEVEL1_N], start=1):
        readings = duo.get(ch)
        if readings:
            pin = "、".join(strip_tone(x) for x in readings)
        else:
            idx = i - 1
            primary = single[idx] if idx < len(single) else ""
            pin = strip_tone(primary.split()[0])
        rows.append((i, ch, pin))

    with open(OUT, "w", encoding="utf-8") as fh:
        fh.write("# 通用规范汉字表 一级字表（基准，3500 字）\n")
        fh.write("# 规范来源：国发〔2013〕23号 https://www.gov.cn/xxgk/pub/govpublic/mrlm/201308/W020130822615096093968.pdf\n")
        fh.write("# 机器可读：togscc v1.3.1 (MIT) https://registry.npmjs.org/togscc/\n")
        fh.write("# 列：序号\t汉字\t参考拼音(多音字顿号分隔)\n")
        for sn, ch, pin in rows:
            fh.write(f"{sn}\t{ch}\t{pin}\n")

    print(f"写入 {OUT}，共 {len(rows)} 字")
    return 0


if __name__ == "__main__":
    sys.exit(main())
