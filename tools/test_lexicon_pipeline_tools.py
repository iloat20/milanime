#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Qwen 统一管线 / 一致性检查 / 词库回归门禁的轻量单测。"""
from __future__ import annotations

import gzip
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
sys.path.insert(0, str(ROOT / "tools" / "lexicon"))

import build_qwen_pipeline as pipeline  # noqa: E402
import check_qwen_calibration as qwen_check  # noqa: E402
import lexicon_regression_gate as reg  # noqa: E402


class QwenPipelineToolsTest(unittest.TestCase):
    def test_diff_tsv_detects_added_removed_changed(self):
        with tempfile.TemporaryDirectory() as td:
            old = Path(td) / "old.tsv"
            new = Path(td) / "new.tsv"
            old.write_text(
                "词甲\tci'jia\t100\tcommon\n词乙\tci'yi\t200\tcurated\n",
                encoding="utf-8",
            )
            new.write_text(
                "词甲\tci'jia\t150\tcommon\n词丙\tci'bing\t300\tbulk\n",
                encoding="utf-8",
            )
            d = pipeline.diff_tsv(old, new)
            self.assertEqual(d["old"], 2)
            self.assertEqual(d["new"], 2)
            self.assertEqual(d["added"], ["词丙"])
            self.assertEqual(d["removed"], ["词乙"])
            self.assertEqual([c[0] for c in d["changed"]], ["词甲"])
            self.assertEqual(d["changed"][0][1][2], 100)
            self.assertEqual(d["changed"][0][2][2], 150)

    def test_check_fingerprint_reports_missing(self):
        with tempfile.TemporaryDirectory() as td:
            missing = Path(td) / "qwen_pipeline_fingerprint.json"
            with mock.patch.object(qwen_check, "FINGERPRINT", missing):
                errors = qwen_check.check_fingerprint()
            self.assertTrue(errors)
            self.assertIn("缺少 Qwen 管线指纹", errors[0])

    def test_check_fingerprint_detects_script_drift(self):
        import json

        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            fp_path = td_path / "fp.json"
            # 构造一个最小但完整合法的指纹，再把其中一个脚本 SHA 改错
            lock = {
                "base": {"path": "tools/lexicon/sources/base-rime-frost-bd804bd.db.gz"},
                "upstream": {
                    "rime_qwen_freq": {
                        "tag": "v0.4.1",
                        "assets_sha256": {f"{n}.dict.yaml.gz": "x" for n in qwen_check.QWEN_DICT_ASSETS},
                    }
                },
            }
            fp = {
                "base_sha256": qwen_check.sha256_file(ROOT / lock["base"]["path"]),
                "level1_sha256": qwen_check.sha256_file(qwen_check.LEVEL1_PATH),
                "qwen_assets": {n: "x" for n in qwen_check.QWEN_DICT_ASSETS},
                "upstream_qwen_tag": "v0.4.1",
                "scripts": {name: "bad" for name in qwen_check.SCRIPT_NAMES},
                "outputs": {rel: qwen_check.sha256_file(path) for rel, path in qwen_check.OUTPUT_PATHS.items()},
            }
            fp_path.write_text(json.dumps(fp), encoding="utf-8")
            with mock.patch.object(qwen_check, "FINGERPRINT", fp_path), \
                 mock.patch.object(qwen_check, "LOCK_PATH", td_path / "lock.json"):
                (td_path / "lock.json").write_text(json.dumps(lock), encoding="utf-8")
                errors = qwen_check.check_fingerprint()
            self.assertTrue(any("脚本已变更但未重算产物" in e for e in errors), errors)
            self.assertFalse(any("level1" in e for e in errors), errors)

    def test_hotword_qwen_signal_coverage_guard(self):
        with tempfile.TemporaryDirectory() as td:
            db = Path(td) / "base.db"
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE hotword_batches (batch_date TEXT, key TEXT, jp TEXT, value TEXT, pinyin TEXT, weight INTEGER)")
            con.executemany("INSERT INTO hotword_batches VALUES (?,?,?,?,?,?)", [
                ("2026-12-27", "duan'hui", "dh", "短会", "duan hui", 0),
                ("2026-12-27", "jing'ying", "jy", "镜映", "jing ying", 0),
            ])
            con.commit(); con.close()
            gz = Path(td) / "base.db.gz"
            with open(db, "rb") as src, gzip.open(gz, "wb") as dst:
                dst.write(src.read())
            errs = qwen_check.check_hotword_qwen_signals(gz)
            self.assertTrue(any("缺少 hotword_qwen_signals 表" in e for e in errs), errs)

            con = sqlite3.connect(db)
            con.execute("CREATE TABLE hotword_qwen_signals (value TEXT PRIMARY KEY, nsrc INTEGER, raw_max INTEGER, raw_sum INTEGER, sources TEXT)")
            con.execute("INSERT INTO hotword_qwen_signals VALUES ('短会', 0, 0, 0, '')")
            con.commit(); con.close()
            with open(db, "rb") as src, gzip.open(gz, "wb") as dst:
                dst.write(src.read())
            errs = qwen_check.check_hotword_qwen_signals(gz)
            self.assertTrue(any("覆盖不完整" in e and "镜映" in e for e in errs), errs)

            con = sqlite3.connect(db)
            con.execute("INSERT INTO hotword_qwen_signals VALUES ('镜映', 2, 104, 180, 'zhwiki=104;moegirl=76')")
            con.commit(); con.close()
            with open(db, "rb") as src, gzip.open(gz, "wb") as dst:
                dst.write(src.read())
            self.assertEqual(qwen_check.check_hotword_qwen_signals(gz), [])

    def test_regression_sets_parse_and_rare_rate(self):
        with tempfile.TemporaryDirectory() as td:
            surv = Path(td) / "survival.tsv"
            surv.write_text("# word\tkey\tmax_rank\n短会\tduan'hui\t5\n", encoding="utf-8")
            prot = Path(td) / "protect.tsv"
            prot.write_text("# protected\tchallenger\tkey\n驾驶\t家师\tjia'shi\n", encoding="utf-8")
            self.assertEqual(reg.load_survival(surv), [("短会", "duan'hui", 5)])
            self.assertEqual(reg.load_protect(prot), [("驾驶", "家师", "jia'shi")])

            level1 = set("你好中国")
            ranked = {
                "ni'hao": [("你好", 100), ("𠀀好", 50), ("佾", 10)],
                "zhong'guo": [("中国", 100)],
            }
            rate, rare, total = reg.compute_rare_rate(ranked, set(ranked), level1)
            self.assertEqual(total, 4)
            # 𠀀 不在一级表且为扩展区生僻字；佾 不在 level1
            self.assertEqual(rare, 2)
            self.assertAlmostEqual(rate, 0.5)


if __name__ == "__main__":
    unittest.main()
