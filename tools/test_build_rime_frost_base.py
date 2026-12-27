import gzip, importlib.util, tempfile, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("build_rime_frost_base.py")


def load_module():
    spec = importlib.util.spec_from_file_location("brfb", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def write_dict(path: Path, rows: list[str], header: str = "# test\n...\n") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(header + "\n".join(rows) + "\n", encoding="utf-8")


class BuildRimeFrostBaseTest(unittest.TestCase):
    def test_collects_core_and_positive_cells_with_first_wins_order(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            src = Path(td) / "rime-frost"
            write_dict(
                src / "cn_dicts/8105.dict.yaml",
                ["的\tde\t15378475", "会\thui\t90000", "会议\thui yi\t5000"],
            )
            write_dict(
                src / "cn_dicts/base.dict.yaml",
                [
                    "会议\thui yi\t999999",  # duplicate, first wins
                    "回以\thui yi\t0",       # weight 0 still retained in core
                    "愛\tai\t100",           # traditional excluded
                    "会议\tkuai yi\t5000",   # different pinyin preserved
                ],
            )
            write_dict(src / "cn_dicts/ext.dict.yaml", ["𭎂\tx\t100"])
            write_dict(src / "cn_dicts/others.dict.yaml", ["你好\tni hao\t30000"])
            write_dict(
                src / "cn_dicts/corrections.dict.yaml",
                ["错词\tcuo ci\t999999"],
            )
            write_dict(
                src / "cn_dicts_cell/idiom.dict.yaml",
                ["一石二鸟\tyi shi er niao\t900", "零权细胞词\tyi\t0"],
            )
            write_dict(
                src / "cn_dicts_cell/composite.dict.yaml",
                ["网络长短语\twang luo chang duan yu\t999999"],
            )
            write_dict(
                src / "cn_dicts_cell/luna.dict.yaml",
                ["月神词\tyue shen ci\t999999"],
            )
            rows = mod.collect_rows(src)
            pairs = [(r.key, r.value, r.weight) for r in rows]
            self.assertIn(("hui'yi", "会议", 5000), pairs)
            self.assertIn(("kuai'yi", "会议", 5000), pairs)
            self.assertIn(("hui'yi", "回以", 0), pairs)
            self.assertIn(("ni'hao", "你好", 30000), pairs)
            self.assertIn(("yi'shi'er'niao", "一石二鸟", 900), pairs)
            values = {r.value for r in rows}
            self.assertNotIn("𭎂", values)
            self.assertNotIn("零权细胞词", values)
            self.assertNotIn("网络长短语", values)
            self.assertNotIn("月神词", values)
            self.assertNotIn("错词", values)
            meeting = [r for r in rows if r.key == "hui'yi" and r.value == "会议"]
            self.assertEqual(meeting[0].weight, 5000)

    def test_tone_and_umlaut_normalization_and_quick_parases(self):
        mod = load_module()
        self.assertEqual(mod.normalize_pinyin("lǜ nǚ"), "lv'nv")
        self.assertEqual(mod.normalize_pinyin("zhōng guó"), "zhong'guo")
        with tempfile.TemporaryDirectory() as td:
            q = Path(td) / "quick.tsv"
            q.write_text("# c\naddr\t示例地址\t10\nyyds\t永远滴神\t10\n", encoding="utf-8")
            self.assertEqual(
                mod.load_quick_parases(q),
                [("addr", "示例地址", 10), ("yyds", "永远滴神", 10)],
            )


    def test_parses_hotword_comment_batches(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "others.dict.yaml"
            write_dict(
                p,
                [
                    "# 2026-12-26 新增：知乎热榜缺词",
                    "短会\tduan hui\t0",
                    "小活\txiao huo",
                    "已有词\tyi you ci\t100",
                    "# 2026-12-27 新增：腾讯词库清理",
                    "清理词\tqing li ci\t0",
                    "# 2026-12-27 新增：知乎热榜缺词",
                    "家师\tjia shi\t0",
                    "短会\tduan hui\t0",
                ],
            )
            rows = mod.parse_hotword_batches(p)
            self.assertEqual(
                [(r.batch_date, r.key, r.word, r.pinyin) for r in rows],
                [
                    ("2026-12-26", "duan'hui", "短会", "duan hui"),
                    ("2026-12-26", "xiao'huo", "小活", "xiao huo"),
                    ("2026-12-27", "jia'shi", "家师", "jia shi"),
                ],
            )

    def test_collects_hotword_qwen_multi_source_signals(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            tdp = Path(td)
            qdir = tdp / "qwen"
            qdir.mkdir()
            def write_qwen(name, rows):
                with gzip.open(qdir / f"{name}.dict.yaml.gz", "wt", encoding="utf-8") as fh:
                    fh.write("# header\n...\n")
                    for row in rows:
                        fh.write(row + "\n")
            write_qwen("zhwiki", ["镜映\tjing ying\t104", "短会\tduan hui\t50", "无关词\ta b\t9999"])
            write_qwen("zhwiktionary", ["镜映\tjing ying\t80", "短会\tduan hui\t40"])
            write_qwen("moegirl", ["镜映\tjing ying\t20"])
            write_qwen("web_slang", [])
            hotwords = [
                mod.HotwordBatch("2026-12-27", "duan'hui", "短会", "duan hui"),
                mod.HotwordBatch("2026-12-27", "jing'ying", "镜映", "jing ying"),
                mod.HotwordBatch("2026-12-27", "jia'shi", "家师", "jia shi"),
            ]
            sigs = {s.word: s for s in mod.collect_hotword_qwen_signals(qdir, hotwords)}
            self.assertEqual(sigs["镜映"].nsrc, 3)
            self.assertEqual(sigs["镜映"].raw_max, 104)
            self.assertEqual(sigs["镜映"].raw_sum, 204)
            self.assertIn("zhwiki=104", sigs["镜映"].sources)
            self.assertEqual(sigs["短会"].nsrc, 2)
            self.assertEqual(sigs["短会"].raw_max, 50)
            self.assertEqual(sigs["家师"].nsrc, 0)
            self.assertEqual(sigs["家师"].raw_max, 0)
            self.assertEqual(sigs["家师"].sources, "")

    def test_base_embeds_hotword_qwen_signals_table(self):
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            tdp = Path(td)
            src = tdp / "rime-frost"
            for rel, rows in {
                "cn_dicts/8105.dict.yaml": ["的\tde\t1500"],
                "cn_dicts/base.dict.yaml": [],
                "cn_dicts/ext.dict.yaml": [],
                "cn_dicts/others.dict.yaml": [
                    "# 2026-12-27 新增：知乎热榜缺词",
                    "镜映\tjing ying\t0",
                ],
            }.items():
                write_dict(src / rel, rows)
            q = tdp / "quick.tsv"
            q.write_text("", encoding="utf-8")
            qdir = tdp / "qwen"; qdir.mkdir()
            for name in mod.QWEN_GENERAL_SOURCES:
                with gzip.open(qdir / f"{name}.dict.yaml.gz", "wt", encoding="utf-8") as fh:
                    fh.write("...\n" + ("镜映\tjing ying\t120\n" if name in ("zhwiki", "moegirl") else ""))
            out = tdp / "base.db.gz"
            rc = mod.main.__wrapped__ if hasattr(mod.main, "__wrapped__") else None
            # 直接走命令行参数路径
            import sys as _sys
            old_argv = _sys.argv
            try:
                _sys.argv = [
                    str(SCRIPT), "--source-dir", str(src), "--quick-parases", str(q),
                    "--out-db", str(out), "--qwen-dir", str(qdir), "--revision", "test",
                ]
                self.assertEqual(mod.main(), 0)
            finally:
                _sys.argv = old_argv
            import sqlite3 as _sqlite3
            with gzip.open(out, "rb") as fh:
                raw = tdp / "base.db"
                raw.write_bytes(fh.read())
            con = _sqlite3.connect(raw)
            rows = con.execute(
                "SELECT value, nsrc, raw_max, raw_sum, sources FROM hotword_qwen_signals"
            ).fetchall()
            con.close()
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0][0], "镜映")
            self.assertEqual(rows[0][1], 2)
            self.assertEqual(rows[0][2], 120)


if __name__ == "__main__":
    unittest.main()