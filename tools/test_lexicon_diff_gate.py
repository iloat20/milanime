#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""词库 diff 评测门禁测试。"""
from __future__ import annotations

import gzip
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import lexicon_diff_gate as gate  # noqa: E402


def make_db(path: Path, tables: dict[str, list[tuple[str, str, int]]]) -> None:
    con = sqlite3.connect(path)
    try:
        for name, rows in tables.items():
            con.execute(f'CREATE TABLE "{name}" (key TEXT, value TEXT, weight INTEGER)')
            con.executemany(f'INSERT INTO "{name}" VALUES (?,?,?)', rows)
        con.commit()
    finally:
        con.close()


class LexiconDiffGateTest(unittest.TestCase):
    def test_compute_diff_tracks_top1_and_major_top1(self) -> None:
        old = {
            ("a'k", "甲"): 500,
            ("a'k", "乙"): 100,
            ("b'k", "丙"): 10,
            ("c'k", "旧"): 300,
        }
        new = {
            ("a'k", "甲"): 500,
            ("a'k", "丁"): 900,
            ("b'k", "戊"): 50,
            ("d'k", "新"): 70,
        }
        stats, added, removed, changed, top1_changed, major = gate.compute_diff(old, new)
        self.assertEqual(stats.old_rows, 4)
        self.assertEqual(stats.new_rows, 4)
        self.assertEqual(stats.added, 3)
        self.assertEqual(stats.removed, 3)
        self.assertEqual(stats.weight_changed, 0)
        self.assertEqual({k for k, _ in added}, {"a'k", "b'k", "d'k"})
        self.assertEqual({k for k, _ in removed}, {"a'k", "b'k", "c'k"})
        self.assertEqual(len(top1_changed), 2)
        self.assertEqual([item[0] for item in major], ["a'k"])
        self.assertEqual(stats.major_top1_changed, 1)
        self.assertEqual(stats.top1_changed, 2)

    def test_major_top1_only_counts_heavier_takeover(self) -> None:
        # 旧热词被保守降权后让位给原常用词：新 Top1 更轻，不应算回归。
        old = {("jia'shi", "家师"): 18095, ("jia'shi", "驾驶"): 3806}
        new = {("jia'shi", "家师"): 1975, ("jia'shi", "驾驶"): 3806}
        stats, _a, _r, _c, top1_changed, major = gate.compute_diff(old, new)
        self.assertEqual(len(top1_changed), 1)
        self.assertEqual(stats.major_top1_changed, 0)
        self.assertEqual(major, [])

    def test_ignore_dropped_excludes_recalibrated_hotwords(self) -> None:
        old = {("duan'hui", "短会"): 19988, ("ci'yu", "常用词"): 1000}
        new = {("duan'hui", "短会"): 1975, ("ci'yu", "常用词"): 400}
        stats_all, *_ = gate.compute_diff(old, new)
        self.assertEqual(stats_all.weight_dropped_half, 2)
        stats_ign, *_ = gate.compute_diff(old, new, ignore_dropped={("duan'hui", "短会")})
        self.assertEqual(stats_ign.weight_dropped_half, 1)

    def test_load_hotword_keys_reads_batches(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "base.db"
            con = sqlite3.connect(p)
            con.execute("CREATE TABLE hotword_batches (batch_date TEXT, key TEXT, jp TEXT, value TEXT, pinyin TEXT, weight INTEGER)")
            con.execute("INSERT INTO hotword_batches VALUES ('2026-12-27', \"duan'hui\", 'dh', '短会', 'duan hui', 0)")
            con.commit(); con.close()
            self.assertEqual(gate.load_hotword_keys(p), {("duan'hui", "短会")})

    def test_evaluate_guards_reports_each_failure(self) -> None:
        stats = gate.DiffStats(
            old_rows=100_000,
            new_rows=100_000,
            added=60_000,
            removed=1_000,
            weight_changed=0,
            top1_changed=700,
            major_top1_changed=11,
            keys=100_000,
            weight_dropped_half=300,
        )
        failures = gate.evaluate_guards(stats)
        self.assertEqual(len(failures), 8)
        self.assertTrue(any("高权重 Top1 变更" in f for f in failures))

    def test_cli_writes_report_and_exit_code_follows_guards(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            old_path = tmp / "old.db.gz"
            new_path = tmp / "new.db"
            old_raw = tmp / "old.db"
            make_db(old_raw, {"tbl_2_s": [("a'k", "甲", 500), ("b'k", "乙", 300)]})
            with old_raw.open("rb") as src, gzip.open(old_path, "wb") as dst:
                dst.write(src.read())
            make_db(new_path, {
                "tbl_2_s": [("a'k", "丙", 900), ("b'k", "丁", 800)],
                "tbl_3_s": [("c'd'e", "新词", 400)],
            })
            report = tmp / "report.md"
            proc = subprocess.run(
                [
                    sys.executable, str(ROOT / "tools/lexicon_diff_gate.py"),
                    "--old-db", str(old_path),
                    "--new-db", str(new_path),
                    "--report", str(report),
                    "--max-removed-abs", "0",
                    "--max-removed-ratio", "0",
                    "--max-added-abs", "0",
                    "--max-added-ratio", "0",
                    "--max-top1-changed-abs", "0",
                    "--max-top1-changed-ratio", "0",
                    "--max-major-top1-changed", "1",
                ],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(proc.returncode, 1)
            self.assertIn("高权重 Top1 变更 2 > 上限 1", proc.stdout)
            text = report.read_text(encoding="utf-8")
            self.assertIn("**FAIL**", text)
            self.assertIn("高权重 Top1 变更（旧 Top1 权重 ≥200）", text)
            self.assertIn("新词", text)
            proc_ok = subprocess.run(
                [
                    sys.executable, str(ROOT / "tools/lexicon_diff_gate.py"),
                    "--old-db", str(old_path),
                    "--new-db", str(new_path),
                    "--report", str(report),
                    "--max-removed-abs", "0",
                    "--max-removed-ratio", "0",
                    "--max-added-abs", "0",
                    "--max-added-ratio", "0",
                    "--max-top1-changed-abs", "0",
                    "--max-top1-changed-ratio", "0",
                    "--max-major-top1-changed", "2",
                ],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(proc_ok.returncode, 0, proc_ok.stdout + proc_ok.stderr)
            self.assertIn("lexicon diff gate PASS", proc_ok.stdout)


if __name__ == "__main__":
    unittest.main()