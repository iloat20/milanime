import importlib.util, tempfile, hashlib, json, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("lexicon_clean.py")


def load_module():
    spec = importlib.util.spec_from_file_location("lc", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class LexiconCleanTest(unittest.TestCase):
    def test_level1_polyphone_and_line_format(self):
        mod = load_module()
        l1 = mod.load_level1(Path("tools/lexicon/level1_3500.tsv"))
        self.assertEqual(len(l1), 3500)
        self.assertEqual(l1["长"], ("chang", "zhang"))
        self.assertIn("xing", l1["行"])

    def test_normalize_drops_traditional_and_extension(self):
        mod = load_module()
        self.assertEqual(mod.normalize_word("会议"), "会议")
        self.assertIsNone(mod.normalize_word("會議"))
        self.assertIsNone(mod.normalize_word("鸡𭎂"))
        self.assertIsNone(mod.normalize_word("abc"))

    def test_stoplist_filters_quantity_fragments(self):
        mod = load_module()
        rules = mod.load_stoplist(Path("tools/lexicon/stoplist.tsv"))
        self.assertTrue(mod.is_stopped("万美金", rules))
        self.assertFalse(mod.is_stopped("会议", rules))

    def test_syllables_413_matches_ranker_table(self):
        mod = load_module()
        syl = mod.load_syllables(Path("tools/lexicon/syllables_413.txt"))
        self.assertEqual(len(syl), 413)
        import re
        segmenter = Path("app/src/main/java/com/milanime/PinyinSegmenter.kt").read_text(encoding="utf-8")
        m = re.search(r'SYLLABLES\s*=\s*"([^"]+)"', segmenter)
        self.assertIsNotNone(m)
        self.assertEqual(syl, frozenset(m.group(1).split()))

    def test_source_lock_hashes_and_tsv_preserves_project_words(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        rows = mod.load_tsv_sources(lock)
        words = {r.word for r in rows}
        self.assertTrue({"会议", "股票", "ETF", "其它"} <= words)
        pinyin_by_word = {r.word: r.pinyin for r in rows}
        self.assertEqual(pinyin_by_word["会议"], "hui'yi")

    def test_project_tsv_uses_category_schema_and_limited_pins(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        rows = mod.load_tsv_sources(lock)
        self.assertTrue(all(r.category and r.priority in ("", "pin") for r in rows))
        pins = [r for r in rows if r.priority == "pin"]
        # 14 条热门公司 pin + modern_common_v5.tsv 的 12 条首选正确率校准 pin。
        self.assertEqual(len(pins), 26)
        hot_company = [r for r in pins if r.category == "热门公司"]
        modern_v5 = [r for r in pins if r.source_id == "modern_v5"]
        self.assertEqual(len(hot_company), 14)
        self.assertEqual(len(modern_v5), 12)
        self.assertEqual(len(hot_company) + len(modern_v5), len(pins))

    def test_source_lock_rejects_bad_sha(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = Path(td) / "base.db.gz"
            base.write_bytes(b"x")
            lock = Path(td) / "sources.lock.json"
            lock.write_text(json.dumps({
                "version": 1,
                "base": {"path": str(base), "sha256": "0" * 64, "license": "x"},
                "tsv_sources": [],
                "wordfreq_lang": "zh",
            }), encoding="utf-8")
            with self.assertRaises(ValueError):
                mod.load_source_lock(lock)


if __name__ == "__main__":
    unittest.main()