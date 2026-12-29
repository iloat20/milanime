#!/usr/bin/env python3
"""v0.9.239 现代语境词与现代同音词校准回归（只读构建产物 full.db.gz）。"""
import gzip
import sqlite3
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DB = ROOT / "tools/lexicon/msime-pinyin.full.db.gz"
MODERN = ROOT / "tools/lexicon/modern_common_v10.tsv"

NEW_WORDS = {"通义千问", "胖东来", "新型工业化", "数智化"}
EXPECTED = {
    "通义千问": ("tong'yi'qian'wen", 10000),
    "胖东来": ("pang'dong'lai", 10000),
    "新型工业化": ("xin'xing'gong'ye'hua", 10000),
    "数智化": ("shu'zhi'hua", 10000),
    "干饭": ("gan'fan", 18000),
    "风电": ("feng'dian", 12000),
}


class ModernContextV10Test(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        with gzip.open(DB, "rb") as src:
            cls.tmp.write(src.read())
        cls.tmp.close()
        cls.con = sqlite3.connect(cls.tmp.name)
        cls.tables = [
            r[0] for r in cls.con.execute(
                "select name from sqlite_master where type='table' and name like 'tbl_%'"
            )
        ]

    @classmethod
    def tearDownClass(cls):
        cls.con.close()
        Path(cls.tmp.name).unlink(missing_ok=True)

    def rows(self, word):
        out = []
        for table in self.tables:
            for key, weight in self.con.execute(
                f"select key, weight from {table} where value=?", (word,)
            ):
                out.append((key, weight))
        return out

    def test_words_and_calibrated_weights(self):
        with MODERN.open(encoding="utf-8") as fh:
            listed = {line.split("\t")[0] for line in fh if line.strip() and not line.startswith("#")}
        self.assertEqual(listed, NEW_WORDS)
        for word, (key, min_weight) in EXPECTED.items():
            rows = self.rows(word)
            self.assertTrue(rows, f"缺少词条 {word}")
            self.assertTrue(
                any(k == key and w >= min_weight for k, w in rows),
                f"{word} 期望 {key} 权重≥{min_weight}，实际 {rows}",
            )

    def test_modern_homophones_lead(self):
        for key, expected in [("gan'fan", "干饭"), ("feng'dian", "风电")]:
            best = {}
            for table in self.tables:
                for value, weight in self.con.execute(
                    f"select value, weight from {table} where key=?", (key,)
                ):
                    if weight > best.get(value, -1):
                        best[value] = weight
            top = max(best, key=best.get)
            self.assertEqual(top, expected, f"{key} Top1={top}, all={sorted(best.items(), key=lambda x:-x[1])[:4]}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
