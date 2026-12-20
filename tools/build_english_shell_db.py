#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从完整 msime-english.db 生成运行时最小 schema 壳数据库。

v0.9.97 起产品已移除英文输入/英文候选，只保留 msime-english.db 作为
msime-engine 代次要求的在场文件。壳库保留完整 schema、source_notices
与 user_version，不保留词条与互译数据，避免 APK 携带约 2.1 MB 无用数据。

用法:
  python3 tools/build_english_shell_db.py <完整 msime-english.db> <输出 msime-english.db>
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
        user_version = src.execute("PRAGMA user_version").fetchone()[0]
        objects = src.execute(
            "SELECT type, name, sql FROM sqlite_master "
            "WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' "
            "ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 ELSE 2 END, rowid"
        ).fetchall()
        for _type, _name, sql in objects:
            dst.execute(sql)
        for table in ("source_notices",):
            if not src.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (table,)
            ).fetchone():
                continue
            columns = [row[1] for row in src.execute(f"PRAGMA table_info({quote_ident(table)})")]
            placeholders = ",".join("?" for _ in columns)
            insert = (
                f"INSERT INTO {quote_ident(table)} "
                f"({','.join(quote_ident(column) for column in columns)}) VALUES ({placeholders})"
            )
            for row in src.execute(f"SELECT * FROM {quote_ident(table)}"):
                dst.execute(insert, row)
        dst.execute(f"PRAGMA user_version = {int(user_version)}")
        dst.commit()
        dst.execute("VACUUM")
        for table in ("english_words", "en_zh_glosses", "zh_en_glosses"):
            left = dst.execute(f"SELECT COUNT(*) FROM {quote_ident(table)}").fetchone()[0]
            if left:
                raise SystemExit(f"输出库 {table} 仍有 {left} 条数据，拒绝生成")
    finally:
        dst.close()
        src.close()


def main() -> int:
    if len(sys.argv) != 3:
        print("用法: build_english_shell_db.py <完整 msime-english.db> <输出 msime-english.db>", file=sys.stderr)
        return 2
    build(sys.argv[1], sys.argv[2])
    print(f"english shell db: {os.path.getsize(sys.argv[2])} bytes -> {sys.argv[2]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
