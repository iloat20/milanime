import gzip, importlib.util, os, sqlite3, tempfile, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("build_clean_lexicon.py")


def load_module():
    spec = importlib.util.spec_from_file_location("bcl", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def make_base(td, rows_by_table=None, quick=None, hotwords=None, qwen_signals=None):
    rows_by_table = rows_by_table or {}
    hotwords = hotwords or []
    db = os.path.join(td, "base.db")
    con = sqlite3.connect(db)
    con.execute("CREATE TABLE metadata(name TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
    con.execute("CREATE TABLE quick_parases (\"key\" TEXT NOT NULL, \"value\" TEXT NOT NULL, \"weight\" INTEGER NOT NULL DEFAULT 0, UNIQUE(\"key\", \"value\"))")
    con.execute("INSERT INTO metadata VALUES ('data_revision','2.0.55')")
    for k, v, w in (quick or [("addr", "示例地址", 10)]):
        con.execute("INSERT INTO quick_parases VALUES (?,?,?)", (k, v, w))
    for table, rows in rows_by_table.items():
        con.execute(f'CREATE TABLE "{table}" (key TEXT, jp TEXT, value TEXT, weight INTEGER)')
        con.executemany(f'INSERT INTO "{table}" VALUES (?,?,?,?)', rows)
    if hotwords:
        con.execute(
            "CREATE TABLE hotword_batches (batch_date TEXT NOT NULL, key TEXT NOT NULL, "
            "jp TEXT NOT NULL, value TEXT NOT NULL, pinyin TEXT NOT NULL, weight INTEGER NOT NULL DEFAULT 0)"
        )
        con.executemany("INSERT INTO hotword_batches VALUES (?,?,?,?,?,?)", hotwords)
    if qwen_signals is not None:
        con.execute(
            "CREATE TABLE hotword_qwen_signals (value TEXT PRIMARY KEY, nsrc INTEGER NOT NULL, "
            "raw_max INTEGER NOT NULL, raw_sum INTEGER NOT NULL, sources TEXT NOT NULL)"
        )
        con.executemany("INSERT INTO hotword_qwen_signals VALUES (?,?,?,?,?)", qwen_signals)
    con.commit(); con.close()
    gz = db + ".gz"
    with open(db, "rb") as src, gzip.open(gz, "wb") as dst:
        dst.write(src.read())
    return Path(gz)


class BuildCleanLexiconTest(unittest.TestCase):
    def test_calibrate_weight_bands_and_drop(self):
        mod = load_module()
        self.assertGreaterEqual(mod.calibrate_weight("会议", 5.5, 0, 2), 100_000)
        self.assertGreater(mod.calibrate_weight("会议", 5.5, 0, 2),
                           mod.calibrate_weight("罕词", 1.5, 0, 2))
        self.assertEqual(mod.calibrate_weight("垃圾", 0.2, 0, 2), 0)
        self.assertGreater(
            mod.calibrate_weight("你好", 4.69, 0, 2, base_weight=705916),
            mod.calibrate_weight("你和", 5.47, 0, 2, base_weight=37205),
        )
        self.assertGreater(
            mod.calibrate_weight("你好", 4.69, 0, 2, base_weight=705916),
            mod.calibrate_weight("你会", 5.27, 0, 2, base_weight=643108),
        )
        self.assertEqual(mod.calibrate_weight("项目长词", 0.0, 32_000, 4), 32_000)
        self.assertEqual(mod.calibrate_weight("超长项目词条", 0.0, 32_000, 9), 32_000)
        self.assertEqual(mod.calibrate_weight("超长无来源词条", 5.0, 0, 9), 0)
        # 项目词权重由 zipf + 类别先验自动生成，不再需要手写档位。
        self.assertGreater(
            mod.project_auto_weight("会议", 5.5, "日常高频"),
            mod.project_auto_weight("何欢", 2.73, "人名"),
        )
        self.assertGreater(
            mod.project_auto_weight("会议", 5.5, "日常高频"),
            mod.project_auto_weight("会议", 4.5, "日常高频"),
        )
        self.assertEqual(mod.project_auto_weight("招商银行", 1.0, "热门公司", "pin"), 400_000)
        # 历史兼容函数不再保留类别/短语保底：zipf=0 映射到最低权重 1。
        self.assertEqual(mod.project_auto_weight("请帮我开一下窗", 0.0, "常用短语"), 1)
        self.assertLessEqual(
            mod.project_auto_weight("极端高频词", 8.0, "常用词"), mod.PROJECT_WEIGHT_CAP
        )

    def test_project_weights_are_monotonic_and_absence_does_not_boost(self):
        mod = load_module()
        person = mod.project_auto_weight("人名", 4.0, "人名")
        assoc = mod.project_auto_weight("联想", 4.0, "联想短语")
        daily = mod.project_auto_weight("日常", 4.0, "日常高频")
        tech = mod.project_auto_weight("科技", 4.0, "科技流行")
        # 不再使用类别乘数：同一 zipf 下四类项目词进入同一参考尺度，权重相等。
        self.assertEqual([person, assoc, daily, tech], [21_485] * 4)
        auto = mod.project_auto_weight("布林线", 2.42, "金融经济")
        self.assertEqual(
            mod.calibrate_weight("沪深三百", 2.42, auto, 4, base_weight=0),
            mod.calibrate_weight("布林线", 2.42, auto, 3, base_weight=113),
        )
        self.assertEqual(
            mod.calibrate_weight("北京", 5.75, mod.project_auto_weight("北京", 5.75, "地名"), 2, base_weight=900_000),
            900_000,
        )
        self.assertLess(mod.project_auto_weight("冷词", 2.0, "日常高频"), daily)

    def test_project_pinyin_rejects_wrong_char_reading_and_reports_stats(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td)
            tsv = Path(td) / "common.tsv"
            tsv.write_text(
                "精益求精\tjing yi jing qiu\t成语\n"
                "天作之合\ttian zhi zhi he\t成语\n"
                "栩栩如生\txu xu ru sheng\t成语\n",
                encoding="utf-8",
            )
            lock = mod.SourceLock(base, (mod.TsvSource("common", tsv, "project"),), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t精\tjing\n2\t益\tyi\n3\t求\tqiu\n4\t天\ttian\n"
                "5\t作\tzuo\n6\t之\tzhi\n7\t合\the\n8\t栩\txu\n9\t如\tru\n10\t生\tsheng\n",
                encoding="utf-8",
            )
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: 4.0, stats=stats,
            )
            values = {r.value for r in rows}
            self.assertNotIn("精益求精", values)
            self.assertNotIn("天作之合", values)
            self.assertIn("栩栩如生", values)
            self.assertEqual(stats["project_rejected_pinyin"], 2)
            self.assertEqual(stats["project_rows_kept"], 1)

    def test_common_lexicon_pinyin_matches_char_readings(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        overrides = mod.load_overrides(Path("tools/lexicon/polyphone_overrides.tsv"))
        bad = []
        for r in mod.load_tsv_sources(lock):
            if any(not mod._is_han_char(ch) for ch in r.word):
                continue
            key = mod._normalize_key(r.pinyin)
            if not mod._project_pinyin_matches(r.word, key, overrides):
                bad.append((r.word, r.pinyin, r.category))
        self.assertEqual(bad, [])

    def test_calibrated_sources_fill_missing_only_and_validate_pinyin(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, rows_by_table={
                "tbl_2_s": [("shi'de", "shd", "似的", 9412)],
                "tbl_2_y": [("yuan'su", "ys", "元素", 27381)],
            })
            tsv = Path(td) / "common.tsv"
            tsv.write_text("是的\tshi de\t常用\n", encoding="utf-8")
            cal = Path(td) / "calibrated.tsv"
            cal.write_text(
                "# vetted\n"
                "是的\tshi de\t82727\twanxiang\n"   # 已存在/项目词，不覆盖
                "甚么\tshen me\t269737\twanxiang\n"  # 缺失，按校准权重补入
                "错音\tcou yin\t99999\tbad\n"       # 汉字读音校验失败
                "补充太长短语\twu zi bu chong\t5000\tbad\n"  # 长度超过 4 跳过
                "原宿\tyuan su\t81677\twanxiang-jichu\n"  # 通用补充：同键已有首词时压到其 80%
                "安溪\tan xi\t1168\twanxiang-jichu\n",    # 通用补充低置信尾部（<5000）跳过
                encoding="utf-8",
            )
            lock = mod.SourceLock(
                base,
                (mod.TsvSource("common", tsv, "project"),),
                "zh",
                (mod.CalibratedSource("cal", cal, "vetted"),),
            )
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t是\tshi\n2\t的\tde\n3\t似\tsi\n4\t甚\tshen\n5\t么\tme\n6\t错\tcuo\n7\t音\tyin\n"
                "8\t元\tyuan\n9\t素\tsu\n10\t原\tyuan\n11\t宿\tsu\n12\t安\tan\n13\t溪\txi\n",
                encoding="utf-8",
            )
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: 4.0, stats=stats,
            )
            by_word = {r.value: r for r in rows}
            # 校准补充词不再跳过已有词，也不做 log-log 映射/封顶：原始 269737 经统一参考尺度映射。
            self.assertEqual(by_word["甚么"].weight, 268_677)
            self.assertEqual(by_word["甚么"].key, "shen'me")
            self.assertEqual(by_word["是的"].key, "shi'de")
            self.assertNotIn("错音", by_word)
            # 通用 wanxiang 补充：原宿不再被压到同键首词的 80%，按统一参考尺度证据参与竞争；低置信 安溪 不入库。
            self.assertEqual(by_word["原宿"].weight, 81_453)
            self.assertNotIn("安溪", by_word)
            # 校准补充不再跳过已有词：是的、甚么、原宿 3 条入池。
            self.assertEqual(stats["calibrated_rows_kept"], 3)
            self.assertEqual(stats["calibrated_rejected_pinyin"], 1)
            self.assertEqual(stats["calibrated_length_skipped"], 1)
            self.assertEqual(stats["calibrated_low_confidence_skipped"], 1)

    def test_real_calibrated_supplement_is_clean_and_vetted(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        rows = mod.load_calibrated_sources(lock)
        self.assertGreaterEqual(len(rows), 800)
        seen = set()
        for r in rows:
            self.assertNotIn(r.word, seen, f"校准词表重复: {r.word}")
            seen.add(r.word)
            self.assertTrue(2 <= len(r.word) <= 6, r.word)
            self.assertTrue(all("\u4e00" <= ch <= "\u9fff" for ch in r.word), r.word)
            self.assertLessEqual(r.weight, 300_000)
            key = mod._normalize_key(r.pinyin)
            self.assertTrue(mod._project_pinyin_matches(r.word, key), (r.word, r.pinyin))
        self.assertTrue(any(r.word == "验证集" and r.source_id.endswith("qwen-curated") for r in rows))
        self.assertTrue(any(r.word == "知识图谱" and r.source_id.endswith("qwen-curated") for r in rows))
        self.assertFalse(any(r.word == "是模型" for r in rows), "qwen cs_ai 的句子碎片不得进入校准词表")

    def test_build_drops_trad_extension_and_keeps_project_words(self):

        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {
                "tbl_1_a": [("ai", "a", "爱", 500000), ("ai", "a", "愛", 9000)],
                "tbl_2_h": [("hui'yi", "hy", "会议", 100), ("hui'yi", "hy", "會議", 900)],
                "tbl_2_s": [("shi'jie", "sj", "世界", 100)],
                "tbl_2_h_a": [("han'ci", "hc", "罕词", 1000)],
                "tbl_2_d": [("da'lao", "dl", "大佬", 100)],
                "tbl_2_b": [("bei'jing", "bj", "北京", 900000)],
                "tbl_3_j": [("ji'𭎂'z", "jjz", "鸡𭎂子", 9), ("wan'mei'jin", "wmj", "万美金", 9)],
            })
            tsv = Path(td) / "common.tsv"
            tsv.write_text("# h\n会议\thui yi\t日常高频\n大佬\tda lao\t日常高频\n北京\tbei jing\t地名\n", encoding="utf-8")
            lock = mod.SourceLock(base, (mod.TsvSource("common", tsv, "project"),), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t爱\tai\n2\t会\thui\n3\t议\tyi\n4\t世\tshi\n5\t界\tjie\n6\t罕\than\n7\t词\tci\n8\t大\tda\n9\t佬\tlao\n10\t万\twan\n11\t美\tmei\n12\t金\tjin\n13\t北\tbei\n14\t京\tjing\n", encoding="utf-8")
            zipf = {"会议": 5.5, "世界": 5.2, "罕词": 1.5, "大佬": 3.5, "万美金": 0.2, "北京": 5.75}
            rows = mod.build_clean_rows(lock, l1, Path("tools/lexicon/stoplist.tsv"),
                                        Path("tools/lexicon/syllables_413.txt"),
                                        Path(td) / "overrides.tsv", zipf_fn=lambda w: zipf.get(w, 0.0))
            values = {r.value for r in rows}
            self.assertNotIn("愛", values)
            self.assertNotIn("會議", values)
            self.assertNotIn("鸡𭎂子", values)
            self.assertNotIn("万美金", values)
            self.assertIn("会议", values)
            self.assertIn("世界", values)
            self.assertIn("大佬", values)
            by_val = {r.value: r for r in rows}
            self.assertGreater(by_val["会议"].weight, by_val["罕词"].weight)
            self.assertEqual(by_val["会议"].key, "hui'yi")
            # 统一参考尺度下北京（基础 900,000 与地名类别先验）池化为约 135,770。
            self.assertAlmostEqual(by_val["北京"].weight, 135_770, delta=500)

    def test_preserves_both_base_polyphone_readings(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {
                "tbl_2_d": [("dou'hui", "dh", "都会", 1982407), ("du'hui", "dh", "都会", 500593)],
            })
            lock = mod.SourceLock(base, (), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t都\tdou、du\n2\t会\thui、kuai\n", encoding="utf-8")
            rows = mod.build_clean_rows(lock, l1, Path("tools/lexicon/stoplist.tsv"),
                                        Path("tools/lexicon/syllables_413.txt"),
                                        Path(td) / "overrides.tsv", zipf_fn=lambda w: 4.0)
            got = {r.key: r.weight for r in rows if r.value == "都会"}
            # 参考尺度分段线性插值带来 <0.5% 的往返量化误差，两读音均应保留且保持原量级。
            self.assertAlmostEqual(got["dou'hui"], 1982407, delta=1982407 * 0.005)
            self.assertAlmostEqual(got["du'hui"], 500593, delta=500593 * 0.005)

    def test_single_chars_only_level1_and_polyphone(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {
                "tbl_1_c": [("chang", "c", "长", 100), ("zhang", "z", "长", 90), ("chang", "c", "長", 999999)],
                "tbl_1_c2": [("cen", "c", "嵾", 999999)],
                "tbl_1_g": [("gei", "g", "给", 100), ("gei", "g", "給", 999999)],
                "tbl_1_g2": [("guo", "g", "过", 100)],
            })
            lock = mod.SourceLock(base, (), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t长\tchang、zhang\n2\t给\tgei\n3\t过\tguo\n", encoding="utf-8")
            rows = mod.build_clean_rows(lock, l1, Path("tools/lexicon/stoplist.tsv"),
                                        Path("tools/lexicon/syllables_413.txt"),
                                        Path(td) / "overrides.tsv", zipf_fn=lambda w: 5.0 if w in "长给过" else 0.0)
            vals = [r.value for r in rows]
            self.assertNotIn("長", vals)
            self.assertNotIn("嵾", vals)
            self.assertNotIn("給", vals)
            self.assertEqual(sorted(r.key for r in rows if r.value == "长"), ["chang", "zhang"])
            self.assertEqual(sum(1 for r in rows if r.value == "长"), 2)
            long_w = {r.key: r.weight for r in rows if r.value == "长"}
            self.assertEqual(long_w["chang"], 100)
            self.assertEqual(long_w["zhang"], 90)
            self.assertIn("给", vals)
            self.assertIn("过", vals)

    def test_rime_frost_low_weight_pruned_and_project_auto_weights_keep_common_words(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {
                "tbl_2_s": [("shi'jian", "sj", "时间", 169881), ("shi'hou", "sh", "视后", 0)],
                "tbl_2_h": [("hui'yi", "hy", "会议", 5364), ("hui'yi", "hy", "回以", 0)],
            })
            tsv = Path(td) / "common.tsv"
            tsv.write_text("会议\thui yi\t日常高频\n石坚\tshi jian\t人名\n", encoding="utf-8")
            lock = mod.SourceLock(base, (mod.TsvSource("common", tsv, "project"),), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t时\tshi\n2\t间\tjian\n3\t视\tshi\n4\t后\thou\n"
                "5\t会\thui\n6\t议\tyi\n7\t回\thui\n8\t以\tyi\n"
                "9\t石\tshi\n10\t坚\tjian\n",
                encoding="utf-8",
            )
            rows = mod.build_clean_rows(lock, l1, Path("tools/lexicon/stoplist.tsv"),
                                        Path("tools/lexicon/syllables_413.txt"),
                                        Path(td) / "overrides.tsv", zipf_fn=lambda w: 4.0)
            by_val = {r.value: r.weight for r in rows if r.value in ("时间", "视后", "回以", "会议", "石坚")}
            self.assertNotIn("视后", by_val)
            self.assertNotIn("回以", by_val)
            # 项目词不再使用类别乘数/保底，统一走参考尺度；会议叠加基础证据后略高于石坚。
            self.assertAlmostEqual(by_val["会议"], 23_929, delta=200)
            self.assertAlmostEqual(by_val["石坚"], 14_006, delta=200)
            self.assertLess(by_val["会议"], by_val["时间"])

    def test_project_non_han_stats_and_pin_wins_duplicate(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {"tbl_2_g": [("gong'si", "gs", "公司", 100)]})
            tsv = Path(td) / "common.tsv"
            tsv.write_text(
                "公司\tgong si\t常用公司\n"
                "公司\tgong si\t热门公司\tpin\n"
                "ETF\tetf\t英文缩写\n",
                encoding="utf-8",
            )
            lock = mod.SourceLock(base, (mod.TsvSource("common", tsv, "project"),), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t公\tgong\n2\t司\tsi\n", encoding="utf-8")
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: 4.0, stats=stats,
            )
            by_val = {r.value: r.weight for r in rows}
            self.assertEqual(by_val["公司"], 400_000)
            self.assertEqual(stats["project_rows_input"], 3)
            self.assertEqual(stats["project_non_han_skipped"], 1)
            self.assertEqual(stats["project_rows_unique"], 1)
            self.assertEqual(stats["project_duplicates_collapsed"], 1)
            self.assertEqual(stats["project_rows_kept"], 1)

    def test_project_duplicate_prefers_higher_prior_and_alternate_reading(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {
                "tbl_2_m": [("mei'de", "md", "美的", 6596), ("mei'di", "md", "美的", 6596)],
                "tbl_2_d": [("tiao'cang", "tc", "调仓", 378), ("diao'cang", "tc", "调仓", 378)],
                "tbl_2_h": [("hui'diao", "hd", "回调", 1812)],
                "tbl_2_z": [("zhong'cang", "zc", "重仓", 1382)],
            })
            tsv = Path(td) / "common.tsv"
            tsv.write_text(
                "美的\tmei di\t品牌\n"
                "百度\tbai du\t品牌\n"
                "百度\tbai du\t热门公司\n"
                "调仓\tdiao cang\t股市交易\n"
                "回调\thui tiao\t金融经济\n"
                "重仓\tchong cang\t股市交易\n",
                encoding="utf-8",
            )
            lock = mod.SourceLock(base, (mod.TsvSource("common", tsv, "project"),), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t美\tmei\n2\t的\tde、di\n3\t百\tbai\n4\t度\tdu\n"
                "5\t调\tdiao、tiao\n6\t仓\tcang\n"
                "7\t回\thui\n8\t重\tchong、zhong\n",
                encoding="utf-8",
            )
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: 4.0,
            )
            got = {(r.value, r.key): r.weight for r in rows}
            # 统一证据池：项目词所有合法读音共享同一类别先验，并与基础证据池化，不再出现 1,812 vs 43,200 的硬跳档。
            self.assertEqual(got[("美的", "mei'de")], 46_748)
            self.assertEqual(got[("美的", "mei'di")], 46_748)
            # 低权歧义读音 tiao'cang（378）随项目词覆盖被剔除。
            self.assertNotIn(("调仓", "tiao'cang"), got)
            self.assertEqual(got[("调仓", "diao'cang")], 35_978)
            # 同词合法读音保留并池化；首音节不同的低权误读 1,382 剔除。
            self.assertEqual(got[("回调", "hui'diao")], 43_105)
            self.assertEqual(got[("回调", "hui'tiao")], 43_200)
            self.assertNotIn(("重仓", "zhong'cang"), got)
            self.assertEqual(got[("重仓", "chong'cang")], 36_000)
            # 同词重复折叠后按同一类别先验池化（不再按来源类别乘数分档）。
            self.assertEqual(got[("百度", "bai'du")], 47_121)

    def test_invalid_project_pinyin_keeps_base_and_pin_beats_high_base(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {
                "tbl_2_j": [("jiu'shi", "js", "就是", 662839)],
                "tbl_4_j": [("jing'yi'qiu'jing", "jyqj", "精益求精", 5000)],
            })
            tsv = Path(td) / "common.tsv"
            tsv.write_text(
                "就是\tjiu shi\t常用词\tpin\n"
                "精益求精\tjing yi qiu you\t成语\n",
                encoding="utf-8",
            )
            lock = mod.SourceLock(base, (mod.TsvSource("common", tsv, "project"),), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t就\tjiu\n2\t是\tshi\n3\t精\tjing\n4\t益\tyi\n5\t求\tqiu\n",
                encoding="utf-8",
            )
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: 4.0, stats=stats,
            )
            got = {r.value: r.weight for r in rows}
            # pin 是显式参考锚点 400,000，不再与基础库做数值 max；基础库 662,839 被锚点覆盖。
            self.assertEqual(got["就是"], 400_000)
            # 项目拼音写错被拒绝时，基础库原正确读音不能连带消失。
            self.assertEqual(got["精益求精"], 3_891)
            self.assertEqual(stats["project_rejected_pinyin"], 1)
            self.assertEqual(stats["project_rows_kept"], 1)

    def test_duplicate_override_uses_max_target_not_average(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td)
            ov = Path(td) / "overrides.tsv"
            ov.write_text(
                "座位\tzuo wei\t80000\tv1\n"
                "座位\tzuo wei\t250000\tv2\n",
                encoding="utf-8",
            )
            lock = mod.SourceLock(
                base, (), "zh", (),
                (mod.WeightOverrideSource("ov", ov, "project"),),
            )
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t座\tzuo\n2\t位\twei\n", encoding="utf-8")
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "poly.tsv",
                zipf_fn=lambda w: 4.0,
            )
            got = {r.value: r.weight for r in rows}
            # 同 pair 多版本 override 取最大目标 250,000 作为下限；若误按证据平均会落到约 141,000。
            self.assertAlmostEqual(got["座位"], 250_000, delta=500)

    def test_sogou_low_confidence_missing_word_is_capped_below_key_min(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, {"tbl_2_d": [
                ("da'gai", "dg", "大改", 50),
                ("da'ge", "dg", "搭个", 305),
            ]})
            ov = Path(td) / "sogou.tsv"
            ov.write_text("搭盖\tda'gai\t300\tsogou\n", encoding="utf-8")
            lock = mod.SourceLock(
                base, (), "zh", (),
                (mod.WeightOverrideSource("sogou-expansion-v1", ov, "project"),),
            )
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t大\tda\n2\t改\tgai\n3\t搭\tda\n4\t个\tge\n5\t盖\tgai\n", encoding="utf-8")
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "poly.tsv",
                zipf_fn=lambda w: 3.3,
            )
            got = {r.value: r.weight for r in rows}
            # 低置信搜狗扩展词只作缺失词发现：不吸 wordfreq、不抬到 300，压到同键最低权 80%。
            self.assertLessEqual(got["搭盖"], 40)
            self.assertGreater(got["搭盖"], 0)

    def test_override_is_lower_bound_not_exact_target(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td)
            tsv = Path(td) / "tech.tsv"
            tsv.write_text("混沌工程\thun dun gong cheng\t科技流行\n", encoding="utf-8")
            ov = Path(td) / "overrides.tsv"
            ov.write_text("混沌工程\thun'dun'gong'cheng\t3000\t旧下限\n", encoding="utf-8")
            lock = mod.SourceLock(
                base, (mod.TsvSource("tech", tsv, "project"),), "zh", (),
                (mod.WeightOverrideSource("ov", ov, "project"),),
            )
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t混\thun\n2\t沌\tdun\n3\t工\tgong\n4\t程\tcheng\n",
                encoding="utf-8",
            )
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "poly.tsv",
                zipf_fn=lambda w: 2.7,
            )
            got = {r.value: r.weight for r in rows}
            # 低下限（3,000）不得把科技流行类别先验从 3 万级拉到 3 千级。
            self.assertGreater(got["混沌工程"], 10_000)

    def test_refuses_base_equals_out(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td)
            with self.assertRaises(ValueError):
                mod.guard_output_path(base, base)

    def test_write_full_db_schema_and_quick_parases(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "clean.db"
            rows = [
                mod.Row("gei", "g", "给", 500000),
                mod.Row("hui'yi", "hy", "会议", 500000),
                mod.Row("zhe'ge'hen'chang'de'ci'tiao'le", "zghcdct", "这个很长的词条了", 1000),
            ]
            mod.write_full_db(rows, [("addr", "示例地址", 10)], out, "2.0.56")
            con = sqlite3.connect(out)
            meta = dict(con.execute("SELECT name, value FROM metadata"))
            self.assertEqual(meta["data_revision"], "2.0.56")
            self.assertEqual(meta["format_version"], "1")
            self.assertEqual(con.execute("SELECT count(*) FROM quick_parases").fetchone()[0], 1)
            self.assertEqual(con.execute("SELECT count(*) FROM tbl_1_g").fetchone()[0], 1)
            self.assertEqual(con.execute("SELECT count(*) FROM tbl_2_h").fetchone()[0], 1)
            self.assertEqual(con.execute("SELECT count(*) FROM tbl_others_z").fetchone()[0], 1)
            self.assertEqual(con.execute("PRAGMA integrity_check").fetchone()[0], "ok")
            con.close()


    def test_rime_frost_hotwords_are_built_from_base_with_conservative_caps(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(
                td,
                {
                    "tbl_2_j": [
                        ("jia'shi", "js", "驾驶", 3806),
                        ("bao'hao", "bh", "包好", 322),
                        ("jian'ka", "jk", "建卡", 32),
                    ],
                },
                hotwords=[
                    ("2026-12-26", "jia'shi", "js", "家师", "jia shi", 0),
                    ("2026-12-26", "bao'hao", "bh", "报号", "bao hao", 0),
                    ("2026-12-26", "jian'ka", "jk", "剪卡", "jian ka", 0),
                    ("2026-12-26", "di're", "dr", "低热", "di re", 0),
                ],
            )
            lock = mod.SourceLock(base, (), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t驾\tjia\n2\t驶\tshi\n3\t家\tjia\n4\t师\tshi\n"
                "5\t包\tbao\n6\t好\thao\n7\t报\tbao\n8\t号\thao\n"
                "9\t建\tjian\n10\t卡\tka\n11\t剪\tjian\n12\t低\tdi\n13\t热\tre\n",
                encoding="utf-8",
            )
            zipf = {"家师": 4.5, "报号": 4.5, "剪卡": 3.1, "低热": 1.0}
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: zipf.get(w, 0.0), stats=stats,
            )
            by_word = {r.value: r for r in rows}
            # 既有首选权重 >=200：热词被压到既有 Top1 的 90% 以下，不得抢占 Top1。
            self.assertGreater(by_word["驾驶"].weight, by_word["家师"].weight)
            self.assertGreater(by_word["包好"].weight, by_word["报号"].weight)
            # 绝对上限：热词最终权重不超过保守封顶 2000。
            self.assertLessEqual(by_word["家师"].weight, mod.HOTWORD_MAX_WEIGHT)
            self.assertLessEqual(by_word["剪卡"].weight, mod.HOTWORD_MAX_WEIGHT)
            # 既有首选权重 <200 的长尾弱词：允许热词补缺后成为首选（剪卡 > 建卡）。
            self.assertGreater(by_word["剪卡"].weight, by_word["建卡"].weight)
            # 噪声阈值：zipf < 2.0 的热词直接丢弃。
            self.assertNotIn("低热", by_word)
            self.assertEqual(stats["hotword_rows_input"], 4)
            self.assertEqual(stats["hotword_noise_skipped"], 1)
            self.assertGreaterEqual(stats["hotword_capped"], 1)
            self.assertLess(by_word["报号"].weight, by_word["包好"].weight)

    def test_hotword_qwen_multi_source_consensus_lifts_and_rescues_noise(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(
                td,
                {
                    "tbl_2_j": [
                        ("jia'shi", "js", "驾驶", 3806),
                    ],
                },
                hotwords=[
                    ("2026-12-27", "jing'ying", "jy", "镜映", "jing ying", 0),
                    ("2026-12-27", "qiang'ci", "qc", "强词", "qiang ci", 0),
                    ("2026-12-27", "dan'yuan", "dy", "单源", "dan yuan", 0),
                    ("2026-12-27", "jia'shi", "js", "家师", "jia shi", 0),
                ],
                qwen_signals=[
                    # 两源共识、wordfreq zipf=2.43（wf≈9），Qwen raw=104 -> 映射约 23
                    ("镜映", 2, 104, 180, "zhwiki=104;moegirl=76"),
                    # 两源强共识（>=1000），即使 zipf<2 也允许绕过噪声阈值
                    ("强词", 2, 1200, 1500, "zhwiki=1200;web_slang=300"),
                    # 仅单源，不作为热词抬权依据
                    ("单源", 1, 5000, 5000, "zhwiki=5000"),
                ],
            )
            lock = mod.SourceLock(base, (), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text(
                "1\t驾\tjia\n2\t驶\tshi\n3\t家\tjia\n4\t师\tshi\n"
                "5\t镜\tjing\n6\t映\tying\n7\t强\tqiang\n8\t词\tci\n"
                "9\t单\tdan\n10\t源\tyuan\n",
                encoding="utf-8",
            )
            zipf = {"镜映": 2.43, "强词": 1.0, "单源": 1.0, "家师": 4.4}
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: zipf.get(w, 0.0), stats=stats,
            )
            by_word = {r.value: r for r in rows}
            self.assertAlmostEqual(by_word["镜映"].weight, mod.hotword_qwen_weight(104), delta=2)
            self.assertGreater(by_word["镜映"].weight, 9)
            self.assertAlmostEqual(by_word["强词"].weight, mod.hotword_qwen_weight(1200), delta=2)
            self.assertLessEqual(by_word["强词"].weight, mod.HOTWORD_MAX_WEIGHT)
            # 单源即使 raw 高，仍按 wordfreq 噪声阈值丢弃（不被单源抬权/救回）
            self.assertNotIn("单源", by_word)
            # Qwen 抬权后仍必须服从同键既有 Top1 90% 保护
            self.assertGreater(by_word["驾驶"].weight, by_word["家师"].weight)
            self.assertGreaterEqual(stats["hotword_qwen_consensus"], 2)
            self.assertGreaterEqual(stats["hotword_qwen_lifted"], 2)
            self.assertNotIn("hotword_qwen_table_missing", stats)

    def test_missing_qwen_signal_table_falls_back_without_crash(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            base = make_base(td, hotwords=[("2026-12-27", "jia'shi", "js", "家师", "jia shi", 0)])
            lock = mod.SourceLock(base, (), "zh")
            l1 = Path(td) / "l1.tsv"
            l1.write_text("1\t家\tjia\n2\t师\tshi\n3\t驾\tjia\n4\t驶\tshi\n", encoding="utf-8")
            stats = {}
            rows = mod.build_clean_rows(
                lock, l1, Path("tools/lexicon/stoplist.tsv"),
                Path("tools/lexicon/syllables_413.txt"), Path(td) / "overrides.tsv",
                zipf_fn=lambda w: 4.0, stats=stats,
            )
            self.assertIn("家师", {r.value for r in rows})
            self.assertEqual(stats.get("hotword_qwen_table_missing"), 1)

if __name__ == "__main__":
    unittest.main()