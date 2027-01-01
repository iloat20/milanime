#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v0.9.279 词库/PINYIN 工具链单测：属性位、同音重估、下一词蒸馏、多音字审计、H2IX 哈希段。"""
import importlib.util
import sqlite3
import struct
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def load(name):
    path = ROOT / "tools" / f"{name}.py" if name == "build_qj_index" else ROOT / "tools" / "lexicon" / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class V09279ToolsTest(unittest.TestCase):
    def test_word_attrs_flags_and_sorted_output(self):
        mod = load("build_word_attrs")
        self.assertEqual(mod.flags_for_category("网络流行语"), mod.ATTR_INTERNET | mod.ATTR_COLLOQUIAL)
        self.assertEqual(mod.flags_for_category("金融/股票"), mod.ATTR_FINANCE)
        self.assertEqual(mod.flags_for_category("现代风险投资"), mod.ATTR_FINANCE)
        self.assertTrue(mod.flags_for_category("智能科技") & mod.ATTR_TECH)
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "a.tsv"
            mod.write_attrs({"乙": 1, "甲": 64, "空": 0}, out)
            lines = [l for l in out.read_text(encoding="utf-8").splitlines() if not l.startswith("#")]
            self.assertEqual(lines, sorted(lines, key=lambda l: l.split("\t")[0].encode("utf-8")))
            self.assertEqual(len(lines), 2)

    def test_reestimate_is_bounded_and_skips_protected_keys(self):
        mod = load("reestimate_homophones")
        with tempfile.TemporaryDirectory() as td:
            db = Path(td) / "full.db"
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE tbl_2 (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.executemany("INSERT INTO tbl_2 VALUES (?,?,?,?)", [
                ("shi'jian", "sj", "时间", 9000),
                ("shi'jian", "sj", "事件", 8000),
                ("bao'fu", "bf", "报复", 9000),
                ("bao'fu", "bf", "抱负", 8000),
                ("di'shi", "ds", "地势", 9000),
                ("di'shi", "ds", "歧视", 8000),
            ])
            con.commit()
            rows = mod.load_rows(con)
            con.close()
            ev = {"时间": 100.0, "事件": 20000.0, "抱负": 900000.0, "报复": 1.0, "歧视": 1.0}
            updates, top1_changes = mod.compute_updates(
                rows, ev, protected_keys={"di'shi"}, fixed_keys=set(), override_words=set())
            for _table, _key, _word, old, new in updates:
                self.assertGreaterEqual(new, int(old * mod.LOWER_RATIO))
                self.assertLessEqual(new, int(old * mod.UPPER_RATIO) + 1)
            self.assertNotIn("dishi", [u[1] for u in updates])
            self.assertNotIn("di'shi", [u[1] for u in updates])
            self.assertGreaterEqual(len(updates), 2)
            self.assertLessEqual(top1_changes, mod.MAX_TOP1_CHANGES)

    def test_nextword_distillation_top_k_and_scores(self):
        mod = load("distill_nextword_pairs")
        with tempfile.TemporaryDirectory() as td:
            src = Path(td) / "ctx.tsv"
            src.write_text(
                "# h\n今天\t晚上\twan shang\t1000000\t50:0\n"
                "今天\t下午\txia wu\t900000\t20:0\n"
                "今天\t晚上\twan shang\t500000\t5:0\n"
                "不\t行\txing\t500000\t1:0\n",
                encoding="utf-8",
            )
            rows = mod.distill([src], top_k=1)
            self.assertEqual(rows, [("今天", "晚上", "wan shang", mod.BASE_SCORE)])

    def test_polyphone_candidate_discovery(self):
        mod = load("audit_polyphone_candidates")
        rows = [("zeng", "曾", 5000), ("ceng'jing", "曾经", 9000)]
        found = mod.find_candidates(rows, override_words={"曾经"})
        self.assertEqual(found[0][0], "曾")
        self.assertEqual(found[0][2], "曾")
        self.assertEqual(found[0][3], "zeng")
        self.assertNotIn("曾经", [r[0] for r in found])

    def test_h2ix_two_syllable_hash_matches_all_keys(self):
        mod = load("build_qj_index")
        self.assertEqual(mod.two_key_hash(b"ni hao"), mod.two_key_hash(b"ni hao"))
        self.assertNotEqual(mod.two_key_hash(b"ni hao"), mod.two_key_hash(b"ni mai"))
        rows = [
            ("ni'hao", "你好", 500000), ("ni'hao", "拟好", 10000),
            ("zhong'guo", "中国", 400000), ("zhong'guo'ren", "中国人", 300000),
            ("ai", "爱", 200000), ("mai'hui", "ma hui", 1000),
        ]
        with tempfile.TemporaryDirectory() as td:
            qj = Path(td) / "t.qj"
            mod.build_qj(rows, str(qj), {"name": "t", "version": "t"})
            data = qj.read_bytes()
            count = struct.unpack_from("<I", data, 12)[0]
            sections = {}
            for i in range(count):
                tag, _r, off, length = struct.unpack_from("<4sIQQ", data, 32 + i * 24)
                sections[tag] = data[off:off + length]
            h2 = sections[b"H2IX"]
            buckets = struct.unpack_from("<I", h2, 0)[0]
            self.assertTrue(buckets and buckets & (buckets - 1) == 0)
            table = struct.unpack_from(f"<{buckets}I", h2, 4)
            keys_blob, indx = sections[b"KEYS"], sections[b"INDX"]
            keys = []
            for i in range(len(indx) // 16):
                start, _slot, _cnt, klen, _pad = struct.unpack_from("<IIIHH", indx, i * 16)
                keys.append(keys_blob[start:start + klen].decode("utf-8"))
            for idx, key in enumerate(keys):
                if key.count(" ") != 1:
                    continue
                slot = mod.two_key_hash(key.encode("utf-8")) & (buckets - 1)
                while table[slot] != 0:
                    if table[slot] == idx + 1:
                        break
                    slot = (slot + 1) & (buckets - 1)
                self.assertEqual(table[slot], idx + 1, key)


if __name__ == "__main__":
    unittest.main()
