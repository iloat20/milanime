#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""一键同步上游白霜拼音 / rime-qwen-freq，并刷新版本、清单与运行时词库。

流程（任一上游输入变化才递增 DICT_VERSION 并重建）：
  1. 解析最新 rime-frost master commit 与 rime-qwen-freq 最新 Release；
  2. 下载并校验上游 tar.gz / Release 资产 SHA256SUMS；
  3. 重建白霜不可变基线 base-rime-frost-<short>.db.gz（同一 commit 复用旧基线）；
  4. 抽取全部「知乎热榜缺词」→ tools/lexicon/rime_frost_hotwords.tsv；
  5. 用新基线构建不含旧 v12 校准的临时库，重跑 build_qwen_calibration_v12.py；
  6. 更新 sources.lock.json（含 upstream 状态）并 bump DICT_VERSION patch；
  7. 调 scripts/rebuild-lexicon.sh 重建 .qj/壳库/full.db.gz/nextword + dict_manifest.json + DictManifestData.kt。

用法：
  python3 tools/update_upstream_lexicon.py --check-only
  python3 tools/update_upstream_lexicon.py
  python3 tools/update_upstream_lexicon.py --frost-source-dir /tmp/... --qwen-dir /tmp/... --frost-commit ... --qwen-tag v0.4.1
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCK_PATH = ROOT / "tools/lexicon/sources.lock.json"
VERSION_FILE = ROOT / "tools/lexicon/DICT_VERSION"
HOTWORDS_PATH = ROOT / "tools/lexicon/rime_frost_hotwords.tsv"
QWEN_CAL = ROOT / "tools/lexicon/qwen_calibration_v12.tsv"
QWEN_AUDIT = ROOT / "tools/lexicon/qwen_calibration_v12_audit.md"
GRAM_PATH = ROOT / "app/src/main/assets/dict/qwen14b-zh-hans.gram"

FROST_REPO = "gaboolic/rime-frost"
QWEN_REPO = "mizorewww/rime-qwen-freq"
QWEN_ASSETS = (
    "zhwiki.dict.yaml.gz",
    "zhwiktionary.dict.yaml.gz",
    "moegirl.dict.yaml.gz",
    "web_slang.dict.yaml.gz",
    "qwen14b-zh-hans.gram.gz",
)
GRAM_GZ = "qwen14b-zh-hans.gram.gz"


def log(msg: str) -> None:
    print(f"[upstream] {msg}", flush=True)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def http_get(url: str, timeout: int = 60) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "milanime-lexicon-updater/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def resolve_frost_commit(ref: str | None) -> str:
    if ref:
        if re.fullmatch(r"[0-9a-f]{40}", ref):
            return ref
        out = subprocess.check_output(
            ["git", "ls-remote", f"https://github.com/{FROST_REPO}.git", ref], text=True
        ).strip()
        commit = out.split()[0]
        if not re.fullmatch(r"[0-9a-f]{40}", commit):
            raise RuntimeError(f"无法解析 rime-frost 引用 {ref!r}: {out!r}")
        return commit
    try:
        out = subprocess.check_output(
            ["git", "ls-remote", f"https://github.com/{FROST_REPO}.git", "refs/heads/master"],
            text=True, timeout=60,
        ).strip()
        if out:
            return out.split()[0]
    except Exception as exc:  # noqa: BLE001
        log(f"git ls-remote 失败，回退 GitHub API: {exc}")
    data = json.loads(http_get(f"https://api.github.com/repos/{FROST_REPO}/commits/master").decode())
    return data["sha"]


def resolve_qwen_tag(tag: str | None) -> str:
    if tag:
        return tag
    try:
        data = json.loads(http_get(f"https://api.github.com/repos/{QWEN_REPO}/releases/latest").decode())
        if data.get("tag_name"):
            return data["tag_name"]
    except Exception as exc:  # noqa: BLE001
        log(f"GitHub API 获取最新 Release 失败，回退跳转解析: {exc}")
    opener = urllib.request.build_opener(NoRedirect)
    req = urllib.request.Request(
        f"https://github.com/{QWEN_REPO}/releases/latest",
        headers={"User-Agent": "milanime-lexicon-updater/1.0"},
    )
    try:
        opener.open(req, timeout=30)
    except urllib.error.HTTPError as e:
        if e.code in (301, 302, 303, 307, 308):
            loc = e.headers.get("Location", "")
            m = re.search(r"/releases/tag/([^/?#]+)", loc)
            if m:
                return m.group(1)
    raise RuntimeError("无法解析 rime-qwen-freq 最新 Release tag")


def download_frost_source(commit: str, dest_root: Path) -> Path:
    tar_path = dest_root / f"rime-frost-{commit}.tar.gz"
    url = f"https://codeload.github.com/{FROST_REPO}/tar.gz/{commit}"
    log(f"下载 rime-frost {commit[:7]}…")
    data = http_get(url, timeout=300)
    tar_path.write_bytes(data)
    log(f"下载完成 {len(data)} B")
    with tarfile.open(tar_path, "r:gz") as tf:
        tf.extractall(dest_root, filter="data")
    return dest_root / f"rime-frost-{commit}"


def verify_exists_source(src: Path) -> None:
    if not (src / "cn_dicts" / "others.dict.yaml").is_file():
        raise RuntimeError(f"rime-frost 源码目录不完整: {src}")


def prepare_qwen_assets(tag: str, qwen_dir: Path | None, work: Path) -> tuple[Path, dict[str, str]]:
    base_url = f"https://github.com/{QWEN_REPO}/releases/download/{tag}"
    if qwen_dir is not None:
        dest = qwen_dir
    else:
        dest = work / "qwen"
        dest.mkdir(parents=True, exist_ok=True)
    sums_path = dest / "SHA256SUMS.txt"
    if not sums_path.is_file():
        log(f"下载 rime-qwen-freq {tag} SHA256SUMS.txt…")
        sums_path.write_bytes(http_get(f"{base_url}/SHA256SUMS.txt"))
    sums: dict[str, str] = {}
    for line in sums_path.read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) == 2:
            sums[parts[1]] = parts[0]
    for name in QWEN_ASSETS:
        if name not in sums:
            raise RuntimeError(f"SHA256SUMS.txt 缺少 {name}")
        p = dest / name
        if not p.is_file():
            log(f"下载 {name}…")
            p.write_bytes(http_get(f"{base_url}/{name}", timeout=300))
        actual = sha256_file(p)
        if actual != sums[name]:
            raise RuntimeError(f"{name} SHA256 校验失败: {actual} != {sums[name]}")
    log(f"rime-qwen-freq {tag} 资产校验通过（{len(QWEN_ASSETS)} 项）")
    return dest, {name: sums[name] for name in QWEN_ASSETS}


def bump_patch(version: str) -> str:
    parts = version.split(".")
    if not parts or not parts[-1].isdigit():
        raise RuntimeError(f"DICT_VERSION 无法递增: {version!r}")
    parts[-1] = str(int(parts[-1]) + 1)
    return ".".join(parts)


def write_lock(lock: dict) -> None:
    LOCK_PATH.write_text(json.dumps(lock, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--check-only", action="store_true", help="只检查上游是否有新版本，不修改文件")
    ap.add_argument("--frost-ref", default=None)
    ap.add_argument("--frost-commit", default=None, help="已知完整 commit（配合 --frost-source-dir 免下载）")
    ap.add_argument("--frost-source-dir", default=None)
    ap.add_argument("--qwen-tag", default=None)
    ap.add_argument("--qwen-dir", default=None)
    ap.add_argument("--no-build", action="store_true", help="只更新词源/锁/版本，不执行 rebuild-lexicon.sh")
    ap.add_argument("--bump", action="store_true", help="即使上游无变化也强制递增版本并重建")
    args = ap.parse_args()

    lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
    upstream = lock.setdefault("upstream", {})
    old_frost = upstream.get("rime_frost", {}).get("commit")
    if not old_frost:
        m = re.search(r"commit ([0-9a-f]{40})", lock.get("base", {}).get("license", ""))
        old_frost = m.group(1) if m else None
    old_qwen_tag = upstream.get("rime_qwen_freq", {}).get("tag")

    if args.frost_commit:
        frost_commit = args.frost_commit
    elif args.frost_ref:
        frost_commit = resolve_frost_commit(args.frost_ref)
    else:
        frost_commit = resolve_frost_commit(None)
    qwen_tag = args.qwen_tag or resolve_qwen_tag(None)
    log(f"上游：rime-frost={frost_commit[:12]}（本地 {old_frost[:12] if old_frost else '未知'}），rime-qwen-freq={qwen_tag}（本地 {old_qwen_tag or '未知'}）")

    if args.check_only:
        updates = (frost_commit != old_frost) or (qwen_tag != old_qwen_tag)
        log("有上游更新可用" if updates else "已是最新上游版本")
        return 0 if not updates else 0

    with tempfile.TemporaryDirectory(prefix="milanime-upstream-") as td:
        work = Path(td)
        if args.frost_source_dir:
            frost_src = Path(args.frost_source_dir)
        else:
            frost_src = download_frost_source(frost_commit, work)
        verify_exists_source(frost_src)

        qwen_dir, qwen_sums = prepare_qwen_assets(qwen_tag, Path(args.qwen_dir) if args.qwen_dir else None, work)

        old_base = lock["base"]
        old_base_path = ROOT / old_base["path"]
        old_base_sha = old_base.get("sha256")
        short = frost_commit[:7]

        # 1) 白霜不可变基线：同 commit 复用已有压缩基线，不重复构建
        if old_frost == frost_commit and old_base_path.is_file() and sha256_file(old_base_path) == old_base_sha:
            base_path = old_base_path
            base_sha = old_base_sha
            log(f"白霜基线未变，复用 {base_path.name}（{base_sha[:12]}）")
        else:
            base_out = work / f"base-rime-frost-{short}.db.gz"
            log("重建白霜不可变基线…")
            subprocess.run([
                sys.executable, str(ROOT / "tools/build_rime_frost_base.py"),
                "--source-dir", str(frost_src),
                "--quick-parases", str(ROOT / "tools/lexicon/quick_parases.tsv"),
                "--out-db", str(base_out),
                "--source-commit", frost_commit,
                "--revision", f"rime-frost-{short}",
            ], check=True)
            base_path = ROOT / f"tools/lexicon/sources/base-rime-frost-{short}.db.gz"
            base_path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(base_out, base_path)
            base_sha = sha256_file(base_path)
            log(f"新白霜基线 {base_path.name}: {base_path.stat().st_size} B / {base_sha}")

        # 2) 热词校准：抽取全部知乎热榜缺词
        tmp_hot = work / "rime_frost_hotwords.tsv"
        subprocess.run([
            sys.executable, str(ROOT / "tools/extract_rime_frost_hotwords.py"),
            "--others-file", str(frost_src / "cn_dicts/others.dict.yaml"),
            "--source-commit", frost_commit,
            "--out", str(tmp_hot),
        ], check=True)
        new_hot_sha = sha256_file(tmp_hot)
        old_hot_sha = sha256_file(HOTWORDS_PATH) if HOTWORDS_PATH.is_file() else None
        hot_changed = new_hot_sha != old_hot_sha

        # 3) 先用候选 base + 新热词构造临时 lock（剔除旧 qwen-calibration-v12），生成 pre-qwen 库
        candidate_lock = json.loads(json.dumps(lock))
        candidate_lock["base"] = dict(old_base)
        candidate_lock["base"]["path"] = str(base_path.relative_to(ROOT))
        candidate_lock["base"]["sha256"] = base_sha
        candidate_lock["base"]["license"] = (
            f"GPL-3.0（gaboolic/rime-frost 上游 commit {frost_commit}；"
            "核心表 8105/base/ext/others + 21 个领域细胞词库 weight>0，"
            "排除 corrections/composite/luna/tencent/41448/GB18030-2022）"
        )
        hotwords_rel = str(HOTWORDS_PATH.relative_to(ROOT))
        hotwords_entry = {
            "id": "rime-frost-hotwords",
            "path": hotwords_rel,
            "license": f"GPL-3.0 (gaboolic/rime-frost {short}); generated by tools/extract_rime_frost_hotwords.py",
        }
        calibrated = [c for c in candidate_lock.get("calibrated_sources", [])
                      if c.get("id") not in ("rime-frost-hotwords", "rime-frost-hot-v1")]
        # 保持旧顺序：热词表放在最后（与原来一致）
        calibrated.append(hotwords_entry)
        candidate_lock["calibrated_sources"] = calibrated

        # 写临时文件前先把新热词表落盘，否则 load_source_lock 找不到
        HOTWORDS_PATH.write_bytes(tmp_hot.read_bytes())
        tmp_lock_path = ROOT / "tools/lexicon/.tmp-upstream-sources.lock.json"
        no_qwen = json.loads(json.dumps(candidate_lock))
        # qwen-calibration-v12 位于 weight_overrides：生成 pre-qwen 库时必须剔除旧表，
        # 否则旧权重已抬高会让校准器选不出任何条目（自锁死）。
        no_qwen["calibrated_sources"] = [c for c in no_qwen.get("calibrated_sources", [])
                                         if c.get("id") != "qwen-calibration-v12"]
        no_qwen["weight_overrides"] = [c for c in no_qwen.get("weight_overrides", [])
                                       if c.get("id") != "qwen-calibration-v12"]
        tmp_lock_path.write_text(json.dumps(no_qwen, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        pre_qwen_db = work / "full-pre-qwen.db"
        try:
            log("构建不含旧 v12 校准的临时全量库…")
            subprocess.run([
                sys.executable, str(ROOT / "tools/build_clean_lexicon.py"),
                "--lock", str(tmp_lock_path),
                "--level1", str(ROOT / "tools/lexicon/level1_3500.tsv"),
                "--stoplist", str(ROOT / "tools/lexicon/stoplist.tsv"),
                "--syllables", str(ROOT / "tools/lexicon/syllables_413.txt"),
                "--overrides", str(ROOT / "tools/lexicon/polyphone_overrides.tsv"),
                "--out-db", str(pre_qwen_db),
                "--revision", "upstream-pre-qwen",
            ], check=True)
        finally:
            tmp_lock_path.unlink(missing_ok=True)

        old_qcal_sha = sha256_file(QWEN_CAL) if QWEN_CAL.is_file() else None
        tmp_qcal = work / "qwen_calibration_v12.tsv"
        tmp_qaudit = work / "qwen_calibration_v12_audit.md"
        log("重跑 Qwen v12 校准…")
        subprocess.run([
            sys.executable, str(ROOT / "tools/lexicon/build_qwen_calibration_v12.py"),
            "--qwen-dir", str(qwen_dir),
            "--db", str(pre_qwen_db),
            "--level1", str(ROOT / "tools/lexicon/level1_3500.tsv"),
            "--out-cal", str(tmp_qcal),
            "--out-audit", str(tmp_qaudit),
        ], check=True)
        QWEN_CAL.write_bytes(tmp_qcal.read_bytes())
        QWEN_AUDIT.write_bytes(tmp_qaudit.read_bytes())
        new_qcal_sha = sha256_file(QWEN_CAL)
        qcal_changed = new_qcal_sha != old_qcal_sha

        # 4) 对比 Qwen .gram（若上游发布新 gram 则更新随包资产）
        with gzip.open(qwen_dir / GRAM_GZ, "rb") as fh:
            gram_bytes = fh.read()
        gram_sha = sha256_bytes(gram_bytes)
        old_gram_sha = sha256_file(GRAM_PATH) if GRAM_PATH.is_file() else None
        gram_changed = gram_sha != old_gram_sha
        if gram_changed:
            log(f"Qwen .gram 更新: {old_gram_sha} -> {gram_sha}")
            GRAM_PATH.write_bytes(gram_bytes)

        base_changed = base_sha != old_base_sha or old_frost != frost_commit
        changed = base_changed or hot_changed or qcal_changed or gram_changed or (old_qwen_tag != qwen_tag)
        log(
            "变化摘要：base={}（{}→{}），hotwords={}，qwen_cal={}，gram={}，qwen_tag={}→{}".format(
                base_changed, (old_frost or "")[:7], short, hot_changed, qcal_changed, gram_changed,
                old_qwen_tag, qwen_tag,
            )
        )

        # 5) 更新锁与 upstream 状态（即使无变化也确保 lock 结构/新热词表路径是最新）
        candidate_lock["upstream"] = {
            "rime_frost": {
                "repo": FROST_REPO,
                "commit": frost_commit,
                "short": short,
            },
            "rime_qwen_freq": {
                "repo": QWEN_REPO,
                "tag": qwen_tag,
                "assets_sha256": qwen_sums,
                "gram_sha256": gram_sha,
                "gram_bytes": len(gram_bytes),
            },
        }
        if not changed and not args.bump:
            write_lock(candidate_lock)
            log("上游词源无实质变化；未递增 DICT_VERSION")
            return 0

        old_version = VERSION_FILE.read_text(encoding="utf-8").strip()
        new_version = bump_patch(old_version)
        VERSION_FILE.write_text(new_version + "\n", encoding="utf-8")
        write_lock(candidate_lock)
        log(f"DICT_VERSION: {old_version} -> {new_version}")

        # 旧基线清理（新文件已落盘后）
        if old_base_path != base_path and old_base_path.is_file() and str(old_base_path.relative_to(ROOT)) != str(base_path.relative_to(ROOT)):
            try:
                subprocess.run(["git", "rm", "-q", str(old_base_path.relative_to(ROOT))], cwd=ROOT, check=False)
            except Exception:  # noqa: BLE001
                pass
            if old_base_path.exists():
                old_base_path.unlink()
            log(f"已移除旧基线 {old_base_path.name}")

        if args.no_build:
            log("--no-build：跳过 rebuild-lexicon.sh")
            return 0
        log("执行 scripts/rebuild-lexicon.sh（重建运行时词库 + 生成清单/Kotlin）…")
        subprocess.run(["bash", str(ROOT / "scripts/rebuild-lexicon.sh")], check=True)
        log("上游词库同步完成")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
