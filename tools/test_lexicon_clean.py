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
        self.assertTrue({"会议", "股票", "其它"} <= words)
        # 运行时只收纯汉字词条；含拉丁字母/数字的死条目已从 active TSV 清掉。
        self.assertFalse(any(w in words for w in ("ETF", "A股", "72法则", "WiFi")))
        pinyin_by_word = {r.word: r.pinyin for r in rows}
        self.assertEqual(pinyin_by_word["会议"], "hui'yi")
        # 多音字短语审定：voice 转文字 = zhuan，不是 zhuai。
        self.assertEqual(pinyin_by_word["语音转文字"], "yu'yin'zhuan'wen'zi")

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

    def test_network_slang_category_floor_and_short_word_safety(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        rows = mod.load_tsv_sources(lock)
        v6 = {r.word: r for r in rows if r.source_id == "internet_v6"}
        self.assertGreaterEqual(len(v6), 60)
        for word in ("词元", "手搓", "夯爆了", "不烧心", "数字员工", "中国购物开箱", "邪修", "搭子"):
            self.assertIn(word, v6)
        # v0.9.197：3 字以上网络流行语 36,000 保底；2 字词按 12,000 下限提权，
        # 即使外部词频为 0 也能压过普通低权同音词（如 dazi→搭子 优先于 打字）。
        self.assertEqual(mod.project_auto_weight("夯爆了", 0.0, "网络流行"), 36_000)
        self.assertEqual(mod.project_auto_weight("中国购物开箱", 0.0, "网络流行"), 36_000)
        self.assertEqual(mod.project_auto_weight("词元", 0.0, "网络流行"), 12_000)
        self.assertEqual(mod.project_auto_weight("搭子", 0.0, "网络流行"), 12_000)
        self.assertGreaterEqual(mod.project_auto_weight("词元", 5.0, "网络流行"), 12_000)
        # 「最新常用」再高一档：2 字 14,000、3 字及以上 40,000。
        self.assertEqual(mod.project_auto_weight("搭子", 0.0, "最新常用"), 14_000)
        self.assertEqual(mod.project_auto_weight("词元经济", 0.0, "最新常用"), 40_000)
        rows_v7 = [r for r in rows if r.source_id == "latest_v7"]
        self.assertEqual(len(rows_v7), 524)
        self.assertIn("搭子", {r.word for r in rows_v7})

    def test_modern_hot_and_common_idiom_categories(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        rows = mod.load_tsv_sources(lock)
        modern = {r.word: r for r in rows if r.source_id == "modern_v8"}
        idioms = {r.word: r for r in rows if r.source_id == "idioms_v1"}
        self.assertEqual(len(modern), 1066)
        self.assertEqual(len(idioms), 486)
        self.assertEqual(modern["微调模型"].pinyin, "wei'tiao'mo'xing")
        self.assertEqual(modern["调休上班"].pinyin, "tiao'xiu'shang'ban")
        self.assertEqual(modern["大模型应用"].category, "现代热词")
        self.assertIn("颠倒乾坤", idioms)
        self.assertNotIn("扭转干坤", idioms)
        # 现代热词 2 字保底 8,000、3 字及以上 16,000；常用成语保底 12,000。
        self.assertEqual(mod.project_auto_weight("超充", 0.0, "现代热词"), 8_000)
        self.assertEqual(mod.project_auto_weight("大模型应用", 0.0, "现代热词"), 16_000)
        self.assertEqual(mod.project_auto_weight("打草惊蛇", 0.0, "常用成语"), 12_000)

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