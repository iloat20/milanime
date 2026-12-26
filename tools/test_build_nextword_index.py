import importlib.util, os, sqlite3, struct, tempfile, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("build_nextword_index.py")

def load_module():
    spec = importlib.util.spec_from_file_location("bni", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod

class BuildNextWordTest(unittest.TestCase):
    def test_meeting_pairs_filter_fragments_and_sort(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute('CREATE TABLE tbl_2 (key TEXT, jp TEXT, value TEXT, weight INTEGER)')
            rows = [
                ("hui'yi'yao'qiu", "hyyq", "会议要求", 16000),
                ("hui'yi'ji'yao", "hyjy", "会议纪要", 9000),
                ("hui'yi'shi'li", "hysl", "会议室里", 5000),
                ("hui'yi'de'wo", "hydw", "会议的我", 4000),
                ("gu'piao'xing'ji'jin", "gpxjj", "股票型基金", 8000),
                ("gu'piao'shi'chang", "gpsc", "股票市场", 43000),
                ("gu'piao", "gp", "股票", 43332),
                ("shi'chang", "sc", "市场", 20000),
                ("ji'jin", "jj", "基金", 15000),
                ("hui'yi", "hy", "会议", 50000),
                ("yao'qiu", "yq", "要求", 20000),
                ("ji'yao", "jy", "纪要", 9000),
                ("shi'li", "sl", "室里", 1000),
                ("de'wo", "dw", "的我", 1000),
                ("xing'ji'jin", "xjj", "型基金", 1000),
            ]
            con.executemany("INSERT INTO tbl_2 VALUES (?,?,?,?)", rows)
            con.commit(); con.close()
            mod = load_module()
            entries = mod.build_entries(db, None)
            by_prev = {}
            for e in entries:
                by_prev.setdefault(e.prev, []).append((e.next, e.score, e.pinyin))
            self.assertEqual(by_prev["会议"], [("要求", 16000, "yao'qiu"), ("纪要", 9000, "ji'yao")])
            self.assertEqual(by_prev["股票"], [("市场", 43000, "shi'chang")])

    def test_collocations_auto_score_from_target_weight_and_pin(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute('CREATE TABLE tbl_2 (key TEXT, jp TEXT, value TEXT, weight INTEGER)')
            rows = [
                ("hui'yi'yao'qiu", "hyyq", "会议要求", 16000),
                ("ji'lu", "jl", "记录", 300),
                ("yao'qiu", "yq", "要求", 200),
                ("ji'yao", "jy", "纪要", 10),
                ("hui'yi", "hy", "会议", 50000),
                ("wei'xin", "wx", "微信", 5000),
                ("zhi'fu", "zf", "支付", 1500),
            ]
            con.executemany("INSERT INTO tbl_2 VALUES (?,?,?,?)", rows)
            con.commit(); con.close()
            tsv = Path(td) / "colloc.tsv"
            tsv.write_text(
                "会议\t纪要\tji yao\t会议\tpin\n"
                "会议\t记录\tji lu\t会议\n"
                "会议\t要求\tyao qiu\t会议\n"
                "会议\t新词\txin ci\t会议\n"
                "微信\t支付\tzhi fu\t科技\n",
                encoding="utf-8",
            )
            entries = mod.build_entries(db, str(tsv))
            by_prev = {}
            for e in entries:
                by_prev.setdefault(e.prev, {})[e.next] = e.score
            self.assertEqual(by_prev["会议"]["纪要"], mod.PINNED_SCORE)
            self.assertEqual(by_prev["会议"]["记录"], 300)
            # 手写搭配覆盖词典自动切出的 会议要求(16000)，普通项按右词权重 200 计算。
            self.assertEqual(by_prev["会议"]["要求"], 200)
            self.assertEqual(by_prev["会议"]["新词"], mod.MIN_SCORE)
            self.assertEqual(by_prev["微信"]["支付"], 1500)

    def test_collocations_reject_old_numeric_score_schema(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute('CREATE TABLE tbl_2 (key TEXT, jp TEXT, value TEXT, weight INTEGER)')
            con.execute("INSERT INTO tbl_2 VALUES (?,?,?,?)", ("hui'yi", "hy", "会议", 50000))
            con.commit(); con.close()
            tsv = Path(td) / "colloc.tsv"
            tsv.write_text("会议\t纪要\tji yao\t9000000\t会议\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                mod.build_entries(db, str(tsv))

    def test_roundtrip_binary_has_magic_and_lookup(self):
        # 构造最小 entries 写盘，再读回校验 header 与首条记录
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            out = os.path.join(td, "next.bin")
            mod.write_index([mod.Entry("会议", "要求", "yao'qiu", 16000)], out)
            data = Path(out).read_bytes()
            self.assertEqual(data[:4], b"NWX1")
            count = struct.unpack_from("<I", data, 8)[0]
            self.assertEqual(count, 1)
            self.assertEqual(mod.lookup(out, "会议"), [("要求", "yao'qiu", 16000)])

    def test_context_tables_allow_function_morpheme_starts_and_dedup_strings(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute('CREATE TABLE tbl_2 (key TEXT, jp TEXT, value TEXT, weight INTEGER)')
            con.execute("INSERT INTO tbl_2 VALUES (?,?,?,?)", ("zhong'jian", "zj", "中间", 5000))
            con.commit(); con.close()
            ctx = Path(td) / "ctx.tsv"
            ctx.write_text(
                "中间\t过渡\tguo du\t654500\t1:0\n"
                "中间\t阶段\tjie duan\t654500\t1:0\n"
                "的\t一部\tyi bu\t1000000\t172:5\n",
                encoding="utf-8",
            )
            entries = mod.build_entries(db, None, str(ctx))
            by_prev = {e.prev: {} for e in entries}
            for e in entries:
                by_prev.setdefault(e.prev, {})[e.next] = e.score
            self.assertEqual(by_prev["中间"]["过渡"], 654500)
            self.assertEqual(by_prev["的"]["一部"], 1000000)
            out = os.path.join(td, "n.bin")
            mod.write_index(entries, out)
            data = Path(out).read_bytes()
            # 去重后两个条目共享同一前词偏移
            e_off = struct.unpack_from("<II", data, 24 + 8 * 3)[0]
            po1 = struct.unpack_from("<IHIHIH i", data, e_off)[0]
            po2 = struct.unpack_from("<IHIHIH i", data, e_off + 22)[0]
            self.assertEqual(po1, po2)
            self.assertEqual({e[0] for e in mod.lookup(out, "中间")}, {"过渡", "阶段"})
            self.assertEqual(mod.lookup(out, "的"), [("一部", "yi'bu", 1000000)])


if __name__ == "__main__":
    unittest.main()