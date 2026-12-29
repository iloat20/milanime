import gzip
import shutil
import sqlite3
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DB_GZ = ROOT / "tools/lexicon/msime-pinyin.full.db.gz"


class SurnamePlaceLexiconTest(unittest.TestCase):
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

    def _weight(self, key: str, word: str) -> int:
        table = f"tbl_{len(word)}_{key[0]}"
        row = self.con.execute(
            f'SELECT weight FROM "{table}" WHERE key=? AND value=?', (key, word)
        ).fetchone()
        return int(row[0]) if row else 0

    def test_surname_single_readings_are_bounded_and_recallable(self):
        cases = {
            ("曾", "zeng"): 500,
            ("单", "shan"): 400,
            ("解", "xie"): 400,
            ("区", "ou"): 400,
            ("查", "zha"): 300,
            ("仇", "qiu"): 300,
            ("乐", "yue"): 800,
            ("缪", "miao"): 400,
            ("缪", "mou"): 150,
            ("覃", "qin"): 400,
            ("覃", "tan"): 150,
            ("仝", "tong"): 200,
            ("尉", "yu"): 150,
            ("万", "mo"): 100,
            ("俟", "qi"): 50,
        }
        for (word, key), minimum in cases.items():
            with self.subTest(word=word, key=key):
                w = self._weight(key, word)
                self.assertGreaterEqual(w, minimum, f"{word} 读音 {key} 缺失或权重过低")
        # 曾 zeng 提到高频候选区（不超同键常用字数量级），并确认未出现跨键误写。
        self.assertGreaterEqual(self._weight("zeng", "曾"), 1000)
        self.assertGreater(self._weight("zeng", "增"), 0)
        self.assertEqual(0, self._weight("ni", "缪"))

    def test_surname_phrases_and_tricky_place_names_present(self):
        cases = {
            "曾先生": "zeng'xian'sheng",
            "区先生": "ou'xian'sheng",
            "单先生": "shan'xian'sheng",
            "解先生": "xie'xian'sheng",
            "缪女士": "miao'nv'shi",
            "覃女士": "qin'nv'shi",
            "曾总": "zeng'zong",
            "尉迟": "yu'chi",
            "尉迟恭": "yu'chi'gong",
            "万俟": "mo'qi",
            "单县": "shan'xian",
            "歙县": "she'xian",
            "黟县": "yi'xian",
            "鄄城": "juan'cheng",
            "浚县": "xun'xian",
            "蔚县": "yu'xian",
            "乐清": "yue'qing",
            "乐亭": "lao'ting",
            "番禺": "pan'yu",
            "大埔": "da'bu",
            "犍为": "qian'wei",
            "尉氏": "wei'shi",
            "洪洞": "hong'tong",
            "解州": "xie'zhou",
            "繁峙": "fan'shi",
            "会稽": "kuai'ji",
        }
        for word, key in cases.items():
            with self.subTest(word=word):
                self.assertGreater(self._weight(key, word), 0, f"{word} 缺 {key} 读音")

    def test_existing_place_variants_not_lost(self):
        # 六安保留 liu'an / lu'an 两种输入；阿房宫保留既有多个输入路径；尉迟不误写成 wei'chi。
        self.assertGreater(self._weight("liu'an", "六安"), 0)
        self.assertGreater(self._weight("lu'an", "六安"), 0)
        self.assertGreater(self._weight("e'fang'gong", "阿房宫"), 0)
        self.assertGreater(self._weight("a'fang'gong", "阿房宫"), 0)
        self.assertEqual(0, self._weight("wei'chi", "尉迟"))


if __name__ == "__main__":
    unittest.main()
