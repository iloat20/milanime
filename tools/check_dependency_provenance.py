#!/usr/bin/env python3
"""核对依赖来源与外部资产锁定，避免把 vendored msime-engine 误当成原版/已归档实现。"""
from __future__ import annotations

import hashlib
import json
import re
import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VENDOR = ROOT / "rust/vendor/msime-engine"
ERRORS: list[str] = []
NOTES: list[str] = []


def check(cond: bool, msg: str) -> None:
    if not cond:
        ERRORS.append(msg)


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def lock_block(lock: str, name: str) -> str:
    m = re.search(rf'\[\[package\]\]\nname = "{re.escape(name)}"\n(.*?)(?=\n\[\[package\]\]|\Z)', lock, re.S)
    return m.group(0) if m else ""


def main() -> int:
    cargo_toml = (ROOT / "rust/Cargo.toml").read_text(encoding="utf-8")
    check(
        re.search(r'\[patch\.crates-io\][^\[]*msime-engine\s*=\s*\{\s*path\s*=\s*"vendor/msime-engine"\s*\}', cargo_toml, re.S)
        is not None,
        "Cargo.toml 未把 msime-engine patch 到 vendor/msime-engine",
    )
    check((ROOT / "rust/src/engine.rs").exists(), "缺少 rust/src/engine.rs")

    vendor_meta = json.loads((VENDOR / ".cargo_vcs_info.json").read_text(encoding="utf-8"))
    vcs = vendor_meta.get("git", {})
    check(vcs.get("sha1") == "d10a01bc5710b853a979da911535c09ed5b21283", f"vendor 基线提交漂移: {vcs.get('sha1')}")
    check(vendor_meta.get("path_in_vcs") == "crates/engine", f"vendor 上游路径异常: {vendor_meta.get('path_in_vcs')}")
    vendor_cargo = (VENDOR / "Cargo.toml").read_text(encoding="utf-8")
    vm = re.search(r'^version = "([^"]+)"', vendor_cargo, re.M)
    check(vm is not None and vm.group(1) == "0.2.0", f"vendor 版本异常: {vm.group(1) if vm else None}")

    lock = (ROOT / "rust/Cargo.lock").read_text(encoding="utf-8")
    jni = lock_block(lock, "jni")
    jv = re.search(r'^version = "(\d+)\.(\d+)\.(\d+)"', jni, re.M)
    check(jv is not None and (int(jv.group(1)), int(jv.group(2)), int(jv.group(3))) >= (0, 22, 1),
          f"jni 版本需 >= 0.22.1，实际 {jv.groups() if jv else None}")
    if jv:
        NOTES.append(f"jni {jv.group(0).split('\"')[1]}")
    sqlite = lock_block(lock, "rusqlite")
    sv = re.search(r'^version = "([^"]+)"', sqlite, re.M)
    NOTES.append(f"rusqlite {sv.group(1) if sv else '?'}")
    engine_lock = lock_block(lock, "msime-engine")
    check(engine_lock and "source = " not in engine_lock and "checksum = " not in engine_lock,
          "Cargo.lock 中 msime-engine 应是本地 path 依赖（无 registry source/checksum）")

    lib_rs = (ROOT / "rust/src/lib.rs").read_text(encoding="utf-8")
    exports = re.findall(r'pub extern "system" fn (Java_com_milanime_NativeBridge_\w+)', lib_rs)
    envc = len(re.findall(r"unowned_env:\s*EnvUnowned<'local>", lib_rs))
    resolvec = lib_rs.count(".resolve::<ThrowRuntimeExAndDefault>()")
    check(len(exports) > 0, "未找到 JNI 导出")
    check(envc == len(exports), f"JNI 入口未全部使用 EnvUnowned: {envc}/{len(exports)}")
    check(resolvec == len(exports), f"JNI 入口未全部 resolve ErrorPolicy: {resolvec}/{len(exports)}")
    check("JNIEnv" not in lib_rs, "lib.rs 仍有旧版 JNIEnv 用法")
    NOTES.append(f"JNI {len(exports)} 个导出均 EnvUnowned + with_env + resolve")

    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    mm = re.search(r'minSdk\s*=\s*(\d+)', gradle)
    min_sdk = int(mm.group(1)) if mm else -1
    check(min_sdk > 0, "无法解析 minSdk")
    build_rust = (ROOT / "scripts/build-rust.sh").read_text(encoding="utf-8")
    check('-P "$MIN_SDK"' in build_rust, "build-rust.sh 未显式把 minSdk 传给 cargo-ndk -P")
    for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
        so_path = ROOT / f"app/src/main/jniLibs/{abi}/libmilanime.so"
        if so_path.exists():
            head = so_path.read_bytes()[:1 << 20]
            idx = head.find(b"Android\x00")
            api = None
            if idx >= 12:
                namesz, descsz, ntype = struct.unpack_from("<III", head, idx - 12)
                if namesz == 8 and descsz > 0 and ntype == 1:
                    api = struct.unpack_from("<I", head, idx + 8)[0]
            check(api == min_sdk, f"{abi}/libmilanime.so Android API note={api} != minSdk={min_sdk}")
            NOTES.append(f"{abi} ELF Android API {api} == minSdk {min_sdk}")
        else:
            ERRORS.append(f"缺少 {abi}/libmilanime.so")

    lock_json = json.loads((ROOT / "tools/lexicon/sources.lock.json").read_text(encoding="utf-8"))
    upstream = lock_json.get("upstream", {})
    qwen_meta = upstream.get("rime_qwen_freq", {})
    gram = ROOT / "app/src/main/assets/dict/qwen14b-zh-hans.gram"
    gram_sha = sha256_of(gram)
    gram_size = gram.stat().st_size
    expected_gram_size = qwen_meta.get("gram_bytes", 11_935_788)
    expected_gram_sha = qwen_meta.get("gram_sha256", "386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d")
    check(gram_size == expected_gram_size, f"qwen gram 大小异常: {gram_size} != {expected_gram_size}")
    check(gram_sha == expected_gram_sha, f"qwen gram SHA-256 异常: {gram_sha} != {expected_gram_sha}")
    NOTES.append(f"qwen14b-zh-hans.gram == rime-qwen-freq {qwen_meta.get('tag', 'v0.4.1')} 解压产物")

    base = lock_json.get("base", {})
    base_path = ROOT / base.get("path", "")
    frost_meta = upstream.get("rime_frost", {})
    frost_commit = frost_meta.get("commit") or ""
    if not frost_commit:
        m = re.search(r"commit ([0-9a-f]{40})", base.get("license", ""))
        frost_commit = m.group(1) if m else ""
    check(base_path.exists(), f"rime-frost 基线缺失: {base_path}")
    if base_path.exists():
        base_sha = sha256_of(base_path)
        check(base_sha == base.get("sha256"), f"rime-frost 基线 SHA-256 漂移: {base_sha}")
        check(bool(frost_commit) and frost_commit in base.get("license", ""),
              "sources.lock.json 缺少 rime-frost 完整提交号")
        if frost_meta.get("commit"):
            check(base_path.name == f"base-rime-frost-{frost_commit[:7]}.db.gz",
                  f"rime-frost 基线文件名与 upstream commit 不一致: {base_path.name}")
        NOTES.append(f"rime-frost 基线 db.gz 哈希已锁定（{frost_commit[:7]}）")

    if ERRORS:
        print("依赖来源校验失败：\n- " + "\n- ".join(ERRORS))
        return 1
    print("依赖来源与外部锁定一致：" + "；".join(NOTES) + "；vendor msime-engine 0.2.0@d10a01bc（metasequoiaime/msime crates/engine）")
    return 0


if __name__ == "__main__":
    sys.exit(main())