import math
import struct
import tempfile
import unittest
from pathlib import Path

from build_qj_index import (
    QJ_FLAG_LOG_WEIGHT,
    QJ_HEADER,
    LOG_WEIGHT_SCALE,
    build_qj,
    encode_log_weight,
    read_idxm,
    two_key_hash,
)


class QjWeightEncodingTests(unittest.TestCase):
    def test_encode_matches_fixed_point_log1p(self):
        for raw in (0, 1, 9, 100, 1_000, 10_000, 400_000, 9_000_000):
            expected = math.floor(math.log1p(raw) * LOG_WEIGHT_SCALE + 0.5)
            self.assertEqual(encode_log_weight(raw), expected)
        values = [encode_log_weight(w) for w in (1, 10, 100, 1_000, 10_000)]
        self.assertEqual(values, sorted(values))
        self.assertEqual(encode_log_weight(0), 0)

    def test_build_qj_sets_header_flag_meta_and_encoded_slots(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "test.qj"
            build_qj([("ni'hao", "你好", 1000), ("ni'hao", "尼好", 1)], str(out), {})
            data = out.read_bytes()
            header = QJ_HEADER.unpack_from(data, 0)
            magic, version, kind, section_count, reserved = header
            self.assertEqual(magic, b"QINGJIAN")
            self.assertEqual((version, kind), (1, 1))
            self.assertEqual(reserved[0] & QJ_FLAG_LOG_WEIGHT, QJ_FLAG_LOG_WEIGHT)
            # 定位 SLOT 节，确认写入的是编码后的对数概率且按降序排列。
            slot_off = slot_len = 0
            for i in range(section_count):
                tag, _reserved, offset, length = struct.unpack_from("<4sIQQ", data, 32 + i * 24)
                if tag == b"SLOT":
                    slot_off, slot_len = offset, length
                if tag == b"META":
                    meta = data[offset:offset + length].decode("utf-8")
                    self.assertIn('weight_encoding = "log1p_milli_v1"', meta)
                    self.assertIn('weight_scale = "1000"', meta)
            self.assertEqual(slot_len, 2 * 12)
            freqs = [struct.unpack_from("<IIHH", data, slot_off + i * 12)[1] for i in range(2)]
            self.assertEqual(freqs, [encode_log_weight(1000), encode_log_weight(1)])

    def test_build_qj_emits_offline_derived_sections(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "derived.qj"
            build_qj([("ni", "你", 900), ("ni'hao", "你好", 1000)], str(out), {})
            data = out.read_bytes()
            _magic, _version, _kind, section_count, _reserved = QJ_HEADER.unpack_from(data, 0)
            sections = {}
            for i in range(section_count):
                tag, _r, off, length = struct.unpack_from("<4sIQQ", data, 32 + i * 24)
                sections[tag] = data[off:off + length]
            self.assertEqual(section_count, 9)
            h2ix = sections[b"H2IX"]
            buckets = struct.unpack_from("<I", h2ix, 0)[0]
            self.assertEqual(buckets, 2)
            self.assertEqual(len(h2ix), 4 + buckets * 4)
            slot = (two_key_hash(b"ni hao") & (buckets - 1))
            vals = struct.unpack_from(f"<{buckets}I", h2ix, 4)
            self.assertTrue(any(vals[(slot + i) % buckets] == 2 for i in range(buckets)))
            self.assertEqual(len(sections[b"JPIX"]), 2 * 4)
            self.assertEqual(len(sections[b"NSIX"]), 2 * 4)
            hans = struct.unpack("<I", sections[b"HANS"])
            self.assertEqual(hans, (ord("你"),))
            # 去空格归一排序：ni < nihao。
            nsix = struct.unpack("<2I", sections[b"NSIX"])
            self.assertEqual(nsix, (0, 1))


if __name__ == "__main__":
    unittest.main()
