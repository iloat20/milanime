#!/usr/bin/env python3
"""Cross-platform copy of scripts/rust-source-fingerprint.sh.

Walks rust/ excluding target, takes *.rs, Cargo.toml, Cargo.lock sorted by bytes,
for each prints "./relative\0" then the sha256sum line "<hex>  ./relative\n",
and hashes the whole stream. Must stay byte-identical to the shell implementation.
"""
from __future__ import annotations

import hashlib
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RUST = ROOT / "rust"


def digest_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    import os
    files = []
    # os.walk + 在根处剪枝 target，避免 rglob 先遍历 target/ 里几万个中间产物。
    for dirpath, dirnames, filenames in os.walk(RUST):
        cur = Path(dirpath)
        if cur == RUST and "target" in dirnames:
            dirnames.remove("target")
        for name in filenames:
            if name.endswith(".rs") or name in ("Cargo.toml", "Cargo.lock"):
                p = cur / name
                files.append((p.relative_to(RUST).as_posix(), p))
    files.sort(key=lambda x: x[0].encode("utf-8"))
    stream = hashlib.sha256()
    for rel_posix, p in files:
        rel = "./" + rel_posix
        stream.update(rel.encode("utf-8") + b"\0")
        stream.update(f"{digest_file(p)}  {rel}\n".encode("utf-8"))
    print(stream.hexdigest())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
