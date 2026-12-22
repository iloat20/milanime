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

if __name__ == "__main__":
    unittest.main()