#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Qwen v8~v12 管线一致性检查（轻量指纹校验 / 可选重算校验）。

1. 默认：校验 tools/lexicon/qwen_pipeline_fingerprint.json 与当前白霜基线、
   sources.lock.json 中的 Qwen 上游资产 SHA、level1、各构建脚本、已提交产物一致；
   任何输入变化但未重跑 build_qwen_pipeline.py --write 都会在这里 fail-fast。
2. 传入 --qwen-dir（或环境变量 QWEN_DIR）：额外调用 build_qwen_pipeline.py --check
   在临时目录完整重算 v8~v12，并逐行/逐字节比对已提交结果；不一致即失败。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sqlite3
import gzip
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LEX_DIR = ROOT / "tools/lexicon"
FINGERPRINT = LEX_DIR / "qwen_pipeline_fingerprint.json"
LOCK_PATH = LEX_DIR / "sources.lock.json"
LEVEL1_PATH = LEX_DIR / "level1_3500.tsv"
PIPELINE = LEX_DIR / "build_qwen_pipeline.py"
QWEN_DICT_ASSETS = ("zhwiki", "zhwiktionary", "moegirl", "web_slang", "cs_ai")
SCRIPT_NAMES = (
    "build_qwen_supplement_v8.py",
    "build_qwen_supplement_v9.py",
    "build_qwen_calibration_v10.py",
    "build_qwen_calibration_v11.py",
    "build_qwen_calibration_v12.py",
    "build_qwen_pipeline.py",
)
OUTPUT_PATHS = {
    "v8/tsv": LEX_DIR / "rime_qwen_freq_v8.tsv",
    "v9/tsv": LEX_DIR / "rime_qwen_freq_v9.tsv",
    "v10/tsv": LEX_DIR / "rime_qwen_freq_v10.tsv",
    "v10/cal": LEX_DIR / "qwen_calibration_v10.tsv",
    "v10/audit": LEX_DIR / "qwen_calibration_v10_audit.md",
    "v11/tsv": LEX_DIR / "rime_qwen_freq_v11.tsv",
    "v11/cal": LEX_DIR / "qwen_calibration_v11.tsv",
    "v11/audit": LEX_DIR / "qwen_calibration_v11_audit.md",
    "v12/cal": LEX_DIR / "qwen_calibration_v12.tsv",
    "v12/audit": LEX_DIR / "qwen_calibration_v12_audit.md",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check_hotword_qwen_signals(base_path: Path) -> list[str]:
    """校验白霜基线内嵌的 hotword_qwen_signals 覆盖全部 hotword_batches。"""
    if not base_path.is_file():
        return []
    tempdir = tempfile.TemporaryDirectory(prefix="milanime-hwqwen-")
    try:
        db_path = Path(tempdir.name) / "base.db"
        if base_path.suffix == ".gz":
            with gzip.open(base_path, "rb") as src, open(db_path, "wb") as dst:
                while True:
                    chunk = src.read(1 << 20)
                    if not chunk:
                        break
                    dst.write(chunk)
        else:
            db_path = base_path
        con = sqlite3.connect(str(db_path))
        try:
            tables = {
                r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")
            }
            if "hotword_batches" not in tables:
                return []
            hotwords = {
                str(r[0]) for r in con.execute("SELECT DISTINCT value FROM hotword_batches")
            }
            if "hotword_qwen_signals" not in tables:
                return [
                    f"白霜基线缺少 hotword_qwen_signals 表（{len(hotwords)} 条热词未接入 Qwen 多源信号，"
                    "请用 build_rime_frost_base.py --qwen-dir 重建基线）"
                ]
            signals = {
                str(r[0]) for r in con.execute("SELECT value FROM hotword_qwen_signals")
            }
            missing = sorted(hotwords - signals)
            extra = sorted(signals - hotwords)
            errors: list[str] = []
            if missing:
                sample = "、".join(missing[:5])
                errors.append(
                    f"白霜基线 hotword_qwen_signals 覆盖不完整：缺少 {len(missing)} 条（{sample}）"
                )
            if extra:
                errors.append(
                    f"白霜基线 hotword_qwen_signals 含非热词行：{len(extra)} 条"
                )
            return errors
        finally:
            con.close()
    finally:
        tempdir.cleanup()


def check_fingerprint() -> list[str]:
    errors: list[str] = []
    if not FINGERPRINT.is_file():
        return [f"缺少 Qwen 管线指纹：{FINGERPRINT}（请运行 build_qwen_pipeline.py --write）"]
    try:
        fp = json.loads(FINGERPRINT.read_text(encoding="utf-8"))
    except Exception as exc:  # noqa: BLE001
        return [f"Qwen 管线指纹 JSON 解析失败：{exc}"]
    lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
    base_path = ROOT / lock["base"]["path"]
    if not base_path.is_file():
        errors.append(f"白霜基线缺失：{base_path}")
    elif sha256_file(base_path) != fp.get("base_sha256"):
        errors.append("Qwen 管线指纹与当前白霜基线不一致（基线已更新，需重跑 build_qwen_pipeline.py --write）")
    if base_path.is_file():
        errors.extend(check_hotword_qwen_signals(base_path))
    if sha256_file(LEVEL1_PATH) != fp.get("level1_sha256"):
        errors.append("Qwen 管线指纹与 level1_3500.tsv 不一致")
    upstream_qwen = lock.get("upstream", {}).get("rime_qwen_freq", {})
    lock_assets = upstream_qwen.get("assets_sha256", {})
    fp_assets = fp.get("qwen_assets", {})
    for name in QWEN_DICT_ASSETS:
        fname = f"{name}.dict.yaml.gz"
        expected = lock_assets.get(fname)
        if expected and fp_assets.get(name) != expected:
            errors.append(f"Qwen 管线指纹资产 SHA 与 lock 不一致：{fname}")
        if not fp_assets.get(name):
            errors.append(f"Qwen 管线指纹缺少资产记录：{fname}")
    if fp.get("upstream_qwen_tag") != upstream_qwen.get("tag"):
        errors.append(
            f"Qwen 上游 tag 变化（{fp.get('upstream_qwen_tag')} -> {upstream_qwen.get('tag')}），需重跑统一管线"
        )
    for name in SCRIPT_NAMES:
        p = LEX_DIR / name
        if not p.is_file():
            errors.append(f"缺少 Qwen 管线脚本：{p}")
        elif sha256_file(p) != fp.get("scripts", {}).get(name):
            errors.append(f"Qwen 管线脚本已变更但未重算产物：{name}")
    for rel, path in OUTPUT_PATHS.items():
        if not path.is_file():
            errors.append(f"Qwen 管线产物缺失：{rel}")
        elif sha256_file(path) != fp.get("outputs", {}).get(rel):
            errors.append(f"Qwen 管线产物指纹不一致：{rel}")
    return errors


def rerun_with_assets(qwen_dir: Path) -> list[str]:
    with tempfile.TemporaryDirectory(prefix="milanime-qwen-recheck-") as td:
        report = Path(td) / "report.md"
        proc = subprocess.run(
            [
                sys.executable, str(PIPELINE),
                "--qwen-dir", str(qwen_dir),
                "--report", str(report),
            ],
            cwd=ROOT, capture_output=True, text=True, check=False,
        )
        if proc.returncode == 0:
            return []
        return [
            f"使用 Qwen 资产重算 v8~v12 与已提交结果不一致（exit={proc.returncode}）；"
            f"详见 {report}；stdout: {proc.stdout[-500:]}"
        ]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", default=os.environ.get("QWEN_DIR") or None)
    args = ap.parse_args()

    errors = check_fingerprint()
    if not errors and args.qwen_dir:
        qdir = Path(args.qwen_dir)
        if not qdir.is_dir():
            errors.append(f"--qwen-dir 不存在：{qdir}")
        else:
            errors.extend(rerun_with_assets(qdir))
    if errors:
        print("Qwen 管线一致性检查失败：\n- " + "\n- ".join(errors))
        return 1
    mode = "指纹 + 资产重算" if args.qwen_dir else "指纹（可选 QWEN_DIR 完整重算）"
    print(f"Qwen 管线一致性检查通过：{mode}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())