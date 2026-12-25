import gzip, importlib.util, os, sqlite3, tempfile, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("build_clean_lexicon.py")


def load_module():
    spec = importlib.util.spec_from_file_location("bcl", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def make_base(td, rows_by_table=None, quick=None):
    rows_by_table = rows_by_table or {}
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
        self.assertGreaterEqual(
            mod.project_auto_weight("请帮我开一下窗", 0.0, "常用短语"), 12_000
        )
        self.assertLessEqual(
            mod.project_auto_weight("极端高频词", 8.0, "常用词"), mod.PROJECT_WEIGHT_CAP
        )

    def test_project_weights_are_monotonic_and_absence_does_not_boost(self):
        mod = load_module()
        person = mod.project_auto_weight("人名", 4.0, "人名")
        assoc = mod.project_auto_weight("联想", 4.0, "联想短语")
        daily = mod.project_auto_weight("日常", 4.0, "日常高频")
        tech = mod.project_auto_weight("科技", 4.0, "科技流行")
        self.assertEqual([person, assoc, daily, tech], [14_400, 28_800, 24_000, 43_200])
        auto = mod.project_auto_weight("布林线", 2.42, "金融经济")
        self.assertEqual(
            mod.calibrate_weight("沪深三百", 2.42, auto, 4, base_weight=0),
            mod.calibrate_weight("布林线", 2.42, auto, 3, base_weight=113),
        )
        self.assertEqual(
            mod.calibrate_weight("北京", 5.75, mod.project_auto_weight("北京", 5.75, "地名"), 2, base_weight=900_000),
            900_000,
        )
        self.assertLess(person, daily)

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
        bad = []
        for r in mod.load_tsv_sources(lock):
            if any(not mod._is_han_char(ch) for ch in r.word):
                continue
            key = mod._normalize_key(r.pinyin)
            if not mod._project_pinyin_matches(r.word, key):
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
            # 外部权重 log-log 映射后再用 zipf 封顶：269737 → 约 24.7 万，zipf=4 封顶 24000*1.4*2=67200。
            self.assertEqual(by_word["甚么"].weight, 67200)
            self.assertEqual(by_word["甚么"].key, "shen'me")
            self.assertEqual(by_word["是的"].key, "shi'de")
            self.assertNotIn("错音", by_word)
            # 通用 wanxiang 补充：原宿不得压过同键 元素 首选，但保留为第 2 候选；低置信 安溪 不入库。
            self.assertEqual(by_word["原宿"].weight, 27381 * 4 // 5)
            self.assertNotIn("安溪", by_word)
            self.assertEqual(stats["calibrated_rows_kept"], 2)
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
            self.assertGreaterEqual(by_val["北京"].weight, 900_000)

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
            self.assertEqual(got, {"dou'hui": 1982407, "du'hui": 500593})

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
            self.assertEqual(by_val["会议"], 24_000)
            self.assertEqual(by_val["石坚"], 14_400)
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
            # 美的品牌读音取项目权重；基础库高权常用读音 mei'de（6596）不能因同词被覆盖而丢失。
            self.assertEqual(got[("美的", "mei'de")], 6596)
            self.assertEqual(got[("美的", "mei'di")], 43_200)
            # 低权错误/歧义读音 tiao'cang（378 < 1000）随项目词覆盖被剔除。
            self.assertNotIn(("调仓", "tiao'cang"), got)
            self.assertEqual(got[("调仓", "diao'cang")], 36_000)
            # 首音节相同的合法多音字读音 1,812 保留；首音节不同的低权误读 1,382 剔除。
            self.assertEqual(got[("回调", "hui'diao")], 1_812)
            self.assertEqual(got[("回调", "hui'tiao")], 43_200)
            self.assertNotIn(("重仓", "zhong'cang"), got)
            self.assertEqual(got[("重仓", "chong'cang")], 36_000)
            # 同词重复不再由文件顺序决定：后出现的「热门公司」先验应胜出。
            self.assertEqual(got[("百度", "bai'du")], 72_000)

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
            # pin 必须真正压过基础库 662839 的高权同词条目。
            self.assertEqual(got["就是"], 662_840)
            # 项目拼音写错被拒绝时，基础库原正确读音不能连带消失。
            self.assertEqual(got["精益求精"], 5_000)
            self.assertEqual(stats["project_rejected_pinyin"], 1)
            self.assertEqual(stats["project_rows_kept"], 1)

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


if __name__ == "__main__":
    unittest.main()