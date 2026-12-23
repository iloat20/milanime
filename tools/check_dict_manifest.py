#!/usr/bin/env python3
"""校验 app/src/main/assets/dict 与 DictInstaller.kt 的资产指纹清单（精确大小 + SHA-256）一一对应。"""
from __future__ import annotations

import hashlib
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
INSTALLER = ROOT / "app/src/main/java/com/milanime/DictInstaller.kt"
ASSET_DIR = ROOT / "app/src/main/assets/dict"

# 把清单里的常量引用展开成字面量，便于统一解析指纹
EXPANSIONS = {
    "AssetFingerprint(SENTENCE_MODEL_FILE, SENTENCE_MODEL_BYTES,":
        'AssetFingerprint("sentence-model.safetensors", 4_486_280L,',
    "RERANK_FILE, RERANK_FILE_BYTES,":
        '"msime-rerank.bin", 36_944L,',
}


def main() -> int:
    src = INSTALLER.read_text(encoding="utf-8")
    for old, new in EXPANSIONS.items():
        src = src.replace(old, new)
    fps: dict[str, tuple[int, str]] = {}
    for m in re.finditer(
        r'AssetFingerprint\(\s*"([^"]+)"\s*,\s*([0-9_]+)L\s*,\s*"([0-9a-f]{64})"\s*\)',
        src,
    ):
        name, size, digest = m.group(1), int(m.group(2).replace("_", "")), m.group(3)
        fps[name] = (size, digest)
    files = {p.name: p for p in ASSET_DIR.iterdir() if p.is_file()}
    errors: list[str] = []
    if set(files) != set(fps):
        errors.append(
            f"清单与 assets/dict 不一致: only_files={sorted(set(files) - set(fps))} "
            f"only_manifest={sorted(set(fps) - set(files))}"
        )
    for name in sorted(set(files) & set(fps)):
        size, digest = fps[name]
        data = files[name].read_bytes()
        if len(data) != size:
            errors.append(f"{name}: 大小 {len(data)} != {size}")
        actual = hashlib.sha256(data).hexdigest()
        if actual != digest:
            errors.append(f"{name}: SHA-256 {actual} != {digest}")
    if errors:
        print("\n".join(errors))
        return 1
    print(f"词典资产清单一致: {len(fps)} 个文件（大小 + SHA-256）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
