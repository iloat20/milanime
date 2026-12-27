#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""词典发布单一真源测试：DICT_VERSION ↔ dict_manifest.json ↔ .qj META ↔ assets 哈希。"""
from __future__ import annotations

import hashlib
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import generate_dict_manifest as gen  # noqa: E402


class DictManifestTest(unittest.TestCase):
    def test_version_matches_qj_meta(self) -> None:
        version = gen.read_version()
        self.assertRegex(version, r"^\d+\.\d+\.\d+$")
        self.assertEqual(gen.qj_meta_version(gen.DICT_DIR / gen.QJ_FILE), version)

    def test_generated_manifest_and_kotlin_are_current(self) -> None:
        version = gen.read_version()
        manifest_text, entries = gen.build_manifest(version)
        self.assertEqual(gen.MANIFEST_PATH.read_text(encoding="utf-8"), manifest_text)
        kotlin_text = gen.build_kotlin(version, manifest_text, entries)
        self.assertEqual(gen.KOTLIN_PATH.read_text(encoding="utf-8"), kotlin_text)
        names = {e["name"] for e in entries}
        self.assertIn("msime-pinyin.qj", names)
        self.assertIn("msime-rerank.bin", names)
        self.assertNotIn("dict_manifest.json", names)
        self.assertIn("dict_manifest.json", kotlin_text)

    def test_manifest_entries_match_asset_hashes(self) -> None:
        import json

        manifest = json.loads(gen.MANIFEST_PATH.read_text(encoding="utf-8"))
        self.assertEqual(manifest["content_id"], "dict-v" + manifest["data_version"].replace(".", "_"))
        for entry in manifest["files"]:
            data = (gen.DICT_DIR / entry["name"]).read_bytes()
            self.assertEqual(len(data), entry["bytes"], entry["name"])
            self.assertEqual(hashlib.sha256(data).hexdigest(), entry["sha256"], entry["name"])


if __name__ == "__main__":
    unittest.main()
