#!/usr/bin/env python3
"""从 rust/Cargo.lock 生成传递依赖 SBOM（CycloneDX 精简 JSON），固定 115 个 crate 的清单。"""
from __future__ import annotations

import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCK = ROOT / "rust/Cargo.lock"
OUT = ROOT / "THIRD_PARTY_NOTICES/rust-cargo-lock-sbom.json"


def parse_packages(text: str) -> list[dict]:
    pkg = None
    out = []
    for line in text.splitlines():
        s = line.strip()
        if s == "[[package]]":
            if pkg:
                out.append(pkg)
            pkg = {}
        elif pkg is not None and "=" in s:
            k, v = s.split("=", 1)
            k = k.strip()
            if k in ("name", "version", "source", "checksum"):
                pkg[k] = v.strip().strip('"')
    if pkg:
        out.append(pkg)
    return sorted(out, key=lambda p: (p.get("name", ""), p.get("version", "")))


def main() -> int:
    packages = parse_packages(LOCK.read_text(encoding="utf-8"))
    sbom = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "version": 1,
        "metadata": {
            "component": {"type": "application", "name": "milanime"},
            "properties": [
                {"name": "source", "value": "rust/Cargo.lock"},
                {"name": "vendor-msime-engine-spdx", "value": "MPL-2.0 AND BSD-3-Clause AND BSD-2-Clause AND CC-BY-3.0 AND Unicode-3.0 AND Apache-2.0 AND Apache-2.0 WITH LLVM-exception AND MIT AND WTFPL"},
            ],
        },
        "components": [
            {
                "type": "library",
                "name": p.get("name", ""),
                "version": p.get("version", ""),
                "purl": f"pkg:cargo/{p.get('name','')}@{p.get('version','')}",
                **({"hashes": [{"alg": "SHA-256", "content": p["checksum"]}]} if "checksum" in p else {}),
            }
            for p in packages
        ],
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_bytes((json.dumps(sbom, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))
    print(f"generated {OUT.relative_to(ROOT)} with {len(packages)} crates")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
