import importlib.util, sqlite3, tempfile, os, unittest
from pathlib import Path

EVAL_SCRIPT = Path(__file__).with_name("eval_lexicon_quality.py")


def load_module():
    spec = importlib.util.spec_from_file_location("elq", EVAL_SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class EvalLexiconQualityTest(unittest.TestCase):
    def test_evaluate_top1_noise_and_traditional(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE tbl_2_h (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.execute("CREATE TABLE tbl_2_s (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.executemany("INSERT INTO tbl_2_h VALUES (?,?,?,?)", [
                ("hui'yi", "hy", "会议", 500000),
                ("hui'yi", "hy", "回役", 300000),
            ])
            con.executemany("INSERT INTO tbl_2_s VALUES (?,?,?,?)", [
                ("shi'jie", "sj", "世界", 500000),
                ("shi'jie", "sj", "十节课", 400000),
                ("shi'jie", "sj", "世界额", 300000),
                ("shi'jie", "sj", "世界额", 200000),
                ("shi'jie", "sj", "世界", 100),
            ])
            con.commit(); con.close()
            mod = load_module()
            cases = [mod.EvalCase("hui'yi", "会议", "daily", ""),
                     mod.EvalCase("shi'jie", "世界", "daily", "")]
            r = mod.evaluate(db, cases, "tools/lexicon/level1_3500.tsv")
            self.assertEqual((r["total"], r["top1"], r["top8"]), (2, 2, 2))
            self.assertEqual(r["noise_at_8_cases"], 1)


if __name__ == "__main__":
    unittest.main()