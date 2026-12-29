import gzip
import shutil
import sqlite3
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DB_GZ = ROOT / "tools/lexicon/msime-pinyin.full.db.gz"
SOURCE = ROOT / "tools/lexicon/modern_common_v9.tsv"

EXPECTED = {
    ("tuan'bo", "团播"),
    ("shen'du'qiu'suo", "深度求索"),
    ("qian'zhi'cang", "前置仓"),
    ("ji'yin'bian'ji", "基因编辑"),
    ("shan'mu", "山姆"),
    ("zhi'pu", "智谱"),
}


class ModernContextV9Test(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
        cls._tmp.close()
        with gzip.open(DB_GZ, "rb") as src, open(cls._tmp.name, "wb") as dst:
            shutil.copyfileobj(src, dst)
        cls.con = sqlite3.connect(cls._tmp.name)

    @classmethod
    def tearDownClass(cls):
        cls.con.close()
        Path(cls._tmp.name).unlink(missing_ok=True)

    def test_source_declares_all_modern_terms(self):
        words = {
            line.split("\t")[0]
            for line in SOURCE.read_text(encoding="utf-8").splitlines()
            if line and not line.startswith("#")
        }
        self.assertTrue(
            {"团播", "深度求索", "前置仓", "基因编辑", "山姆", "智谱"}.issubset(words)
        )

    def test_terms_are_present_with_high_weight(self):
        for key, word in EXPECTED:
            table = f"tbl_{len(word)}_{key[0]}"
            weight = self.con.execute(
                f'SELECT weight FROM "{table}" WHERE key=? AND value=?', (key, word)
            ).fetchone()
            self.assertIsNotNone(weight, f"missing {key} {word}")
            self.assertGreaterEqual(weight[0], 10_000, f"{key} {word} weight={weight[0]}")


if __name__ == "__main__":
    unittest.main()
