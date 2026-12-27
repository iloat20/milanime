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
        # 统一校准后 project_auto_weight 仅作历史兼容：不再有网络流行/最新常用类别保底，
        # 同一 zipf 映射到同一参考权重，随 zipf 单调递增。
        self.assertEqual(mod.project_auto_weight("夯爆了", 0.0, "网络流行"),
                         mod.project_auto_weight("词元", 0.0, "最新常用"))
        self.assertGreater(mod.project_auto_weight("词元", 5.0, "网络流行"),
                           mod.project_auto_weight("词元", 0.0, "网络流行"))
        self.assertEqual(mod.project_auto_weight("搭子", 4.0, "网络流行"),
                         mod.project_auto_weight("搭子", 4.0, "最新常用"))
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
        # 不再按类别/词长设保底；同 zipf 下现代热词与常用成语走同一参考尺度。
        self.assertEqual(mod.project_auto_weight("超充", 4.0, "现代热词"),
                         mod.project_auto_weight("打草惊蛇", 4.0, "常用成语"))
        self.assertGreater(mod.project_auto_weight("大模型应用", 5.0, "现代热词"),
                           mod.project_auto_weight("超充", 4.0, "现代热词"))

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

    def test_source_lock_explicit_root_allows_stage_lock_outside_repo(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "root"
            root.mkdir()
            base = root / "base.db.gz"
            base.write_bytes(b"x")
            digest = hashlib.sha256(b"x").hexdigest()
            work = Path(td) / "work"
            work.mkdir()
            lock = work / "sources.lock.json"
            lock.write_text(json.dumps({
                "version": 1,
                "base": {"path": "base.db.gz", "sha256": digest, "license": "x"},
                "tsv_sources": [],
                "wordfreq_lang": "zh",
            }), encoding="utf-8")
            resolved = mod.load_source_lock(lock, root)
            self.assertEqual(resolved.base_db, base.resolve())


if __name__ == "__main__":
    unittest.main()