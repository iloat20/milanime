#!/usr/bin/env python3
"""离线提取常用英文词表，生成 Kotlin 内嵌数据文件。

- 来源：assets/dict/msime-english.db（SCOWL，版权与许可见
  assets/dict/msime-scowl_Copyright.txt，不在本脚本内复制全文）。
- 仅按词频 Top N 取纯小写字母词（长度 >= MIN_LEN），主线程查表走 HashSet，
  不在按键路径打开/查询 SQLite。
- 同一单词在库内可能有多条大小写展示（如 ai→AI、dvd→DVD），取词频最高的展示；
  与小写词形不同的展示以覆盖表导出。

用法：
    python3 tools/lexicon/gen_english_common.py [db_path] [out_kt] [top_n]
"""
import re
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DB = ROOT / "app/src/main/assets/dict/msime-english.db"
DEFAULT_OUT = ROOT / "app/src/main/java/com/milaniem/EnglishCommonWords.kt"
MIN_LEN = 3
TOP_N = 6000

# 金融/科技高频缩写与中文键盘专有简写：SCOWL 权重低（常被 Top N 截掉），但中文键盘高频需要
# （v0.9.86 真机反馈：输入 ip'o 没有 IPO 候选；同批补 etf→ETF、kxian→K线）。
REQUIRED_WORDS = {"ipo", "etf", "kxian", "kline", "gdp", "cpi", "cfo", "gpu", "ppt"}

WORD_RE = re.compile(r"[a-z]+")
# 全重复字母串（aaa / www）不是可用单词，剔除
JUNK_RE = re.compile(r"(.)\1+$")


def kt_str(s: str) -> str:
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


def main() -> int:
    db = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_DB
    out = Path(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_OUT
    top_n = int(sys.argv[3]) if len(sys.argv) > 3 else TOP_N

    conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    best = {}
    for word, display, weight in conn.execute(
        "SELECT word, display, weight FROM english_words ORDER BY weight DESC"
    ):
        if not isinstance(word, str) or len(word) < MIN_LEN:
            continue
        if not WORD_RE.fullmatch(word):
            continue
        if JUNK_RE.fullmatch(word):
            continue
        prev = best.get(word)
        if prev is None or weight > prev[1]:
            best[word] = (display, weight)
    conn.close()

    words = sorted(best.items(), key=lambda kv: (-kv[1][1], kv[0]))[:top_n]
    picked = {w: d for w, (d, _) in words}
    # 必要高频缩写总是纳入（若库内存在），不受 Top N 截断影响
    for w in REQUIRED_WORDS:
        if w in best:
            picked[w] = best[w][0]
    entries = sorted(picked.items())
    overrides = sorted((w, d) for w, d in entries if d != w)

    lines = [
        "// 自动生成：tools/lexicon/gen_english_common.py，请勿手工修改。",
        f"// 来源：assets/dict/msime-english.db（SCOWL，许可见 assets/dict/msime-scowl_Copyright.txt），按词频 Top {top_n} 离线提取 + 必要高频缩写。",
        "package com.milaniem",
        "",
        "/** 常用英文词表（纯小写字母），主线程 HashSet O(1) 查表；词表冷启动初始化一次。 */",
        "internal object EnglishCommonWords {",
        "    private val WORDS: Set<String> = setOf(",
    ]
    for w, _ in entries:
        lines.append(f"        {kt_str(w)},")
    lines.append("    )")
    lines.append("")
    lines.append("    private val DISPLAY_OVERRIDE: Map<String, String> = mapOf(")
    for w, d in overrides:
        lines.append(f"        {kt_str(w)} to {kt_str(d)},")
    lines.append("    )")
    lines.append("")
    lines.append("    fun contains(word: String): Boolean = word in WORDS")
    lines.append("")
    lines.append("    /** 词表内词的展示形（保留词典大小写，如 dvd→DVD）；无覆盖时返回小写原词。 */")
    lines.append("    fun displayOf(word: String): String = DISPLAY_OVERRIDE[word] ?: word")
    lines.append("}")
    lines.append("")

    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines), encoding="utf-8")
    print(f"wrote {out}: {len(entries)} words, {len(overrides)} display overrides")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
