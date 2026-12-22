#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从完整 msime-pinyin.db 生成运行时最小 schema 壳数据库。

运行时所有内置拼音查询都走同目录的 msime-pinyin.qj（青简 .qj Dictionary v1 只读 mmap 词典），
msime-pinyin.db 只保留表结构、metadata 与 quick_parases，供 msime-engine
代次复制、学习日志回放、快捷短语与少量 SQLite 兜底路径使用。

用法:
  python3 tools/build_runtime_shell_db.py <完整 msime-pinyin.db> <输出 msime-pinyin.db>
"""

from __future__ import annotations

import os
import sqlite3
import sys


def quote_ident(name: str) -> str:
    return '"' + name.replace('"', '""') + '"'


def build(source: str, output: str) -> None:
    if os.path.abspath(source) == os.path.abspath(output):
        raise SystemExit("输入和输出不能是同一个文件")
    if os.path.exists(output):
        os.remove(output)
    src = sqlite3.connect(source)
    dst = sqlite3.connect(output)
    try:
        objects = src.execute(
            "SELECT type, name, sql FROM sqlite_master "
            "WHERE sql IS NOT NULL AND name != 'sqlite_stat1' "
            "ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 ELSE 2 END, rowid"
        ).fetchall()
        for _type, _name, sql in objects:
            dst.execute(sql)
        for table in ("quick_parases", "metadata"):
            columns = [row[1] for row in src.execute(f"PRAGMA table_info({quote_ident(table)})")]
            if not columns:
                continue
            placeholders = ",".join("?" for _ in columns)
            insert = (
                f"INSERT INTO {quote_ident(table)} "
                f"({','.join(quote_ident(column) for column in columns)}) VALUES ({placeholders})"
            )
            for row in src.execute(f"SELECT * FROM {quote_ident(table)}"):
                dst.execute(insert, row)
        dst.commit()
        dst.execute("VACUUM")
        leftover = 0
        tables = [row[0] for row in dst.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'tbl_%'"
        )]
        for table in tables:
            leftover += dst.execute(f"SELECT COUNT(*) FROM {quote_ident(table)}").fetchone()[0]
        if leftover:
            raise SystemExit(f"输出库仍有 {leftover} 条词条，拒绝生成")
    finally:
        dst.close()
        src.close()


def main() -> int:
    if len(sys.argv) != 3:
        print("用法: build_runtime_shell_db.py <完整 msime-pinyin.db> <输出 msime-pinyin.db>", file=sys.stderr)
        return 2
    build(sys.argv[1], sys.argv[2])
    print(f"shell db: {os.path.getsize(sys.argv[2])} bytes -> {sys.argv[2]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())