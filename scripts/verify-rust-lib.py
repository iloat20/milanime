#!/usr/bin/env python3
"""Cross-platform copy of scripts/verify-rust-lib.sh (used by Gradle on Windows)."""
from __future__ import annotations

import hashlib
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SO = ROOT / "app/src/main/jniLibs/arm64-v8a/libmilanime.so"
STAMP = SO.with_name(SO.name + ".rust-stamp")


def parse_stamp() -> dict[str, str]:
    out = {}
    for line in STAMP.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip()
    return out


def main() -> int:
    if not SO.is_file():
        print(f"ERROR: 缺少 {SO}，请先运行 scripts/build-rust.sh", file=sys.stderr)
        return 1
    if not STAMP.is_file():
        print(f"ERROR: 缺少 {STAMP}，请先运行 scripts/build-rust.sh 生成指纹", file=sys.stderr)
        return 1
    actual_fp = subprocess.check_output([sys.executable, str(ROOT / "scripts/rust_source_fingerprint.py")], text=True).strip()
    st = parse_stamp()
    h = hashlib.sha256()
    data = SO.read_bytes()
    h.update(data)
    actual_so_sha = h.hexdigest()
    actual_bytes = str(len(data))
    if actual_fp != st.get("rust_source_sha256"):
        print(f"ERROR: Rust 源码已变化，但 libmilanime.so 未重新构建（源码指纹 {actual_fp} != 记录 {st.get('rust_source_sha256')}）。请执行 scripts/build-rust.sh", file=sys.stderr)
        return 1
    if actual_so_sha != st.get("lib_sha256") or actual_bytes != st.get("lib_bytes"):
        print("ERROR: libmilanime.so 与指纹记录不一致（sha256 或大小被修改）。请执行 scripts/build-rust.sh", file=sys.stderr)
        return 1
    print(f"OK: libmilanime.so 与 Rust 源码指纹一致（{actual_bytes} B, sha256 {actual_so_sha}）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
