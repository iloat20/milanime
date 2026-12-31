#!/usr/bin/env python3
"""Cross-platform copy of scripts/verify-rust-lib.sh (used by Gradle on Windows)."""
from __future__ import annotations

import hashlib
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")


def parse_stamp(stamp: Path) -> dict[str, str]:
    out = {}
    for line in stamp.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip()
    return out


def main() -> int:
    actual_fp = subprocess.check_output([sys.executable, str(ROOT / "scripts/rust_source_fingerprint.py")], text=True).strip()
    failed = False
    for abi in ABIS:
        so = ROOT / f"app/src/main/jniLibs/{abi}/libmilanime.so"
        stamp = so.with_name(so.name + ".rust-stamp")
        if not so.is_file():
            print(f"ERROR: 缺少 {so}，请先运行 scripts/build-rust.sh", file=sys.stderr)
            failed = True
            continue
        if not stamp.is_file():
            print(f"ERROR: 缺少 {stamp}，请先运行 scripts/build-rust.sh 生成指纹", file=sys.stderr)
            failed = True
            continue
        st = parse_stamp(stamp)
        data = so.read_bytes()
        actual_so_sha = hashlib.sha256(data).hexdigest()
        actual_bytes = str(len(data))
        if actual_fp != st.get("rust_source_sha256"):
            print(f"ERROR: Rust 源码已变化，但 {abi}/libmilanime.so 未重新构建（源码指纹 {actual_fp} != 记录 {st.get('rust_source_sha256')}）。请执行 scripts/build-rust.sh", file=sys.stderr)
            failed = True
            continue
        if actual_so_sha != st.get("lib_sha256") or actual_bytes != st.get("lib_bytes"):
            print(f"ERROR: {abi}/libmilanime.so 与指纹记录不一致（sha256 或大小被修改）。请执行 scripts/build-rust.sh", file=sys.stderr)
            failed = True
            continue
        print(f"OK: {abi}/libmilanime.so 与 Rust 源码指纹一致（{actual_bytes} B, sha256 {actual_so_sha}）")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
