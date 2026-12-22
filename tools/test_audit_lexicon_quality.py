import importlib.util, sqlite3, tempfile, os, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("audit_lexicon_quality.py")


def load_module():
    spec = importlib.util.spec_from_file_location("alq", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class AuditLexiconQualityTest(unittest.TestCase):
    def test_counts_traditional_duplicates_and_single_char_noise(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE tbl_1_g (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.execute("CREATE TABLE tbl_2_a (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.executemany("INSERT INTO tbl_1_g VALUES (?,?,?,?)", [
                ("ai", "a", "爱", 500000), ("ai", "a", "愛", 1900),
                ("guo", "g", "过", 100000), ("guo", "g", "過", 90000),
                ("cen", "c", "岑", 5000), ("cen", "c", "嵾", 4000),
                ("guo", "g", "果", 80000), ("guo", "g", "国", 70000),
                ("guo", "g", "锅", 60000), ("guo", "g", "郭", 50000),
                ("guo", "g", "裹", 40000), ("guo", "g", "帼", 30000),
            ])
            con.executemany("INSERT INTO tbl_2_a VALUES (?,?,?,?)", [
                ("ai'qing", "aq", "爱情", 100), ("ai'qing", "aq", "愛情", 9),
                ("da'lao", "dl", "大佬", 100), ("ji'𭎂", "jj", "鸡𭎂", 9),
            ])
            con.commit(); con.close()
            l1 = os.path.join(td, "l1.tsv")
            Path(l1).write_text("# h\n1\t爱\ta i\n2\t过\tguo\n3\t岑\tcen\n4\t果\tguo\n5\t国\tguo\n6\t锅\tguo\n7\t郭\tguo\n8\t裹\tguo\n9\t帼\tguo\n", encoding="utf-8")
            r = load_module().audit(db, l1)
            self.assertEqual(r["total"], 16)
            self.assertEqual(r["contains_traditional"], 4)
            self.assertGreaterEqual(r["trad_simp_duplicate_groups"], 2)
            self.assertEqual(r["single_entries"], 12)
            self.assertEqual(r["single_unique_chars"], 12)
            self.assertGreaterEqual(r["single_keys_with_trad_top8"], 2)
            self.assertGreaterEqual(r["single_keys_with_non_l1_top8"], 1)
            self.assertEqual(r["non_basic_han_entries"], 1)
            self.assertEqual(r["weight_flat_9"], 2)


if __name__ == "__main__":
    unittest.main()