import gzip, importlib.util, os, tempfile, unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
AUDIT = ROOT / "tools/audit_lexicon_quality.py"
EVAL = ROOT / "tools/eval_lexicon_quality.py"
NEXT = ROOT / "tools/build_nextword_index.py"


def load(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class QualityGatesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.td = tempfile.TemporaryDirectory()
        cls.db = os.path.join(cls.td.name, "full.db")
        with gzip.open(ROOT / "tools/lexicon/msime-pinyin.full.db.gz", "rb") as src, open(cls.db, "wb") as dst:
            dst.write(src.read())

    @classmethod
    def tearDownClass(cls):
        cls.td.cleanup()

    def test_clean_runtime_db_has_no_traditional_or_duplicates(self):
        mod = load(AUDIT, "audit_gate")
        level1_path = str(ROOT / "tools/lexicon/level1_3500.tsv")
        r = mod.audit(self.db, level1_path)
        self.assertEqual(r["contains_traditional"], 0)
        self.assertEqual(r["trad_simp_duplicate_groups"], 0)
        self.assertEqual(r["non_basic_han_entries"], 0)
        self.assertEqual(r["ext_entries"], 0)
        # 少数非一级字仅允许来自项目审定的姓氏精确落位表，禁止其他生僻单字进入。
        level1 = mod.load_level1_chars(level1_path)
        outside = {
            row.value
            for row in mod.iter_rows(self.db)
            if len(row.value) == 1 and row.table.startswith("tbl_1_") and row.value not in level1
        }
        self.assertEqual(outside, {"笪", "缪", "俟", "覃", "仝"})
        self.assertLessEqual(r["single_keys_with_non_l1_top8"], 6)
        self.assertEqual(r["single_keys_with_trad_top8"], 0)

    def test_quality_eval_meets_floor(self):
        mod = load(EVAL, "eval_gate")
        cases = mod.load_eval(str(ROOT / "eval/lexicon_quality_v1.tsv"))
        r = mod.evaluate(self.db, cases, str(ROOT / "tools/lexicon/level1_3500.tsv"))
        self.assertGreaterEqual(r["top1_rate"], 0.95)
        self.assertGreaterEqual(r["top8_rate"], 0.995)
        self.assertLess(r["noise_at_8_rate"], 0.02)
        self.assertEqual(r["trad_at_8"], 0)

    def test_meeting_nextword_contains_expected_and_no_single_char_fragments(self):
        nw = load(NEXT, "nw_gate")
        entries = nw.lookup(str(ROOT / "app/src/main/assets/dict/msime-nextword.bin"), "会议")
        top = entries[:8]
        self.assertGreaterEqual(len(top), 4)
        nexts = [e[0] for e in top]
        expected = {"纪要", "记录", "要求", "召开", "讨论", "议程", "内容", "室"}
        hits = expected & set(nexts)
        self.assertGreaterEqual(len(hits), 4, f"top={nexts}")
        self.assertTrue(all(len(w) >= 2 for w in nexts), f"single-char fragment: {nexts}")


if __name__ == "__main__":
    unittest.main()