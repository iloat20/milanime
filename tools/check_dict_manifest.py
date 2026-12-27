#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""校验词典发布单一真源：

  tools/lexicon/DICT_VERSION
    → tools/generate_dict_manifest.py
    → app/src/main/assets/dict/dict_manifest.json
    → app/src/main/java/com/milanime/DictManifestData.kt
    → 随包 assets/dict/* 与 .qj META version

任何一处手工漂移、资产大小/SHA-256 不符或生成物过期都会失败。
"""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import generate_dict_manifest as gen  # noqa: E402


def main() -> int:
    version = gen.read_version()
    manifest_path = gen.MANIFEST_PATH
    kotlin_path = gen.KOTLIN_PATH
    errors: list[str] = []

    if not manifest_path.is_file():
        print(f"缺少 {manifest_path.relative_to(ROOT)}，请运行 python3 tools/generate_dict_manifest.py")
        return 1
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if manifest.get("data_version") != version:
        errors.append(f"dict_manifest.json data_version={manifest.get('data_version')!r} != DICT_VERSION={version!r}")
    expected_content = "dict-v" + version.replace(".", "_")
    if manifest.get("content_id") != expected_content:
        errors.append(f"dict_manifest.json content_id={manifest.get('content_id')!r} != {expected_content!r}")

    files = {p.name: p for p in gen.DICT_DIR.iterdir() if p.is_file()}
    expected_names = set(files) - {gen.MANIFEST_FILE}
    entries = manifest.get("files", [])
    names = [e.get("name") for e in entries]
    if len(names) != len(set(names)):
        errors.append("dict_manifest.json files 含重复文件名")
    if set(names) != expected_names:
        errors.append(
            f"清单与 assets/dict 不一致: only_files={sorted(expected_names - set(names))} "
            f"only_manifest={sorted(set(names) - expected_names)}"
        )
    for e in entries:
        name = e.get("name", "")
        p = files.get(name)
        if p is None:
            continue
        data = p.read_bytes()
        if len(data) != e.get("bytes"):
            errors.append(f"{name}: 大小 {len(data)} != {e.get('bytes')}")
        actual = hashlib.sha256(data).hexdigest()
        if actual != e.get("sha256"):
            errors.append(f"{name}: SHA-256 {actual} != {e.get('sha256')}")

    qj_version = gen.qj_meta_version(gen.DICT_DIR / gen.QJ_FILE)
    if qj_version != version:
        errors.append(f"msime-pinyin.qj META version={qj_version!r} != DICT_VERSION={version!r}")

    expected_manifest, expected_entries = gen.build_manifest(version)
    if manifest_path.read_text(encoding="utf-8") != expected_manifest:
        errors.append("dict_manifest.json 不是最新生成结果，请运行 python3 tools/generate_dict_manifest.py")
    if not kotlin_path.is_file():
        errors.append(f"缺少 {kotlin_path.relative_to(ROOT)}")
    else:
        expected_kotlin = gen.build_kotlin(version, expected_manifest, expected_entries)
        if kotlin_path.read_text(encoding="utf-8") != expected_kotlin:
            errors.append("DictManifestData.kt 与生成结果不一致，请运行 python3 tools/generate_dict_manifest.py")

    if errors:
        print("\n".join(errors))
        return 1
    print(f"词典资产清单一致: version={version}, {len(entries)} 个资产 + manifest（大小 + SHA-256 + .qj META）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
