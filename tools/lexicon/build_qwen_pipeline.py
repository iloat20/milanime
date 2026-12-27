#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""统一重跑 Qwen v8~v12 补充词表与既有词校准（离线、可复现、带变更报告）。

输入：
  - tools/lexicon/sources.lock.json 的白霜基线 + 项目词源 + 非 Qwen 校准层
  - rime-qwen-freq Release 离线资产目录（zhwiki / zhwiktionary / moegirl /
    web_slang / cs_ai .dict.yaml.gz）
  - tools/lexicon/level1_3500.tsv

流程（每一层都用“只包含前面层”的临时基线库重新计算，避免旧结果自锁死）：
  1. pre-v8 库 → build_qwen_supplement_v8.py        → rime_qwen_freq_v8.tsv
  2. pre-v9 库（+v8） → build_qwen_supplement_v9.py → rime_qwen_freq_v9.tsv
  3. pre-v10 库（+v8/v9） → build_qwen_calibration_v10.py → v10 new/cal/audit
  4. pre-v11 库（+v10） → build_qwen_calibration_v11.py   → v11 new/cal/audit
  5. pre-v12 库（+v10/v11） → build_qwen_calibration_v12.py → v12 cal/audit

输出：
  - --write：将上述生成物写回已提交路径，并写入 qwen_pipeline_fingerprint.json
    （记录基线/资产/脚本/产物 SHA-256，供 rebuild-lexicon.sh 轻量一致性校验）；
  - 默认 --check：不修改已提交文件，只生成变更报告；若与已提交文件不一致退出 2；
  - --report：变更报告（默认 tools/lexicon/qwen_pipeline_report.md）。

用法：
  python3 tools/lexicon/build_qwen_pipeline.py \
      --qwen-dir /tmp/qwen_assets --check
  python3 tools/lexicon/build_qwen_pipeline.py \
      --qwen-dir /tmp/qwen_assets --write
"""
from __future__ import annotations

import argparse
import collections
import copy
import hashlib
import json
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LEX_DIR = ROOT / "tools/lexicon"
LOCK_PATH = LEX_DIR / "sources.lock.json"
LEVEL1_PATH = LEX_DIR / "level1_3500.tsv"
QWEN_ASSETS = ("zhwiki", "zhwiktionary", "moegirl", "web_slang", "cs_ai")
QWEN_CAL_IDS = ("qwen-calibration-v10", "qwen-calibration-v11", "qwen-calibration-v12")

# stage file name -> committed output path(s)
OUTPUTS: dict[str, dict[str, Path]] = {
    "v8": {"tsv": LEX_DIR / "rime_qwen_freq_v8.tsv"},
    "v9": {"tsv": LEX_DIR / "rime_qwen_freq_v9.tsv"},
    "v10": {
        "tsv": LEX_DIR / "rime_qwen_freq_v10.tsv",
        "cal": LEX_DIR / "qwen_calibration_v10.tsv",
        "audit": LEX_DIR / "qwen_calibration_v10_audit.md",
    },
    "v11": {
        "tsv": LEX_DIR / "rime_qwen_freq_v11.tsv",
        "cal": LEX_DIR / "qwen_calibration_v11.tsv",
        "audit": LEX_DIR / "qwen_calibration_v11_audit.md",
    },
    "v12": {
        "cal": LEX_DIR / "qwen_calibration_v12.tsv",
        "audit": LEX_DIR / "qwen_calibration_v12_audit.md",
    },
}
FINGERPRINT_PATH = LEX_DIR / "qwen_pipeline_fingerprint.json"
REPORT_PATH = LEX_DIR / "qwen_pipeline_report.md"


def log(msg: str) -> None:
    print(f"[qwen-pipeline] {msg}", flush=True)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_lock() -> dict:
    return json.loads(LOCK_PATH.read_text(encoding="utf-8"))


def build_stage_lock(
    base_lock: dict,
    *,
    base_db: Path,
    calibrated_map: dict[str, Path],
    override_map: dict[str, Path],
    enabled_calibrated: list[str],
    out_path: Path,
) -> None:
    data = copy.deepcopy(base_lock)
    base_db = base_db.resolve()
    data["base"]["path"] = str(base_db)
    data["base"]["sha256"] = sha256_file(base_db)

    cal_by_id = {c["id"]: c for c in base_lock.get("calibrated_sources", [])}
    cal_sources: list[dict] = []
    for cid in enabled_calibrated:
        item = dict(cal_by_id[cid])
        if cid in calibrated_map:
            item["path"] = str(calibrated_map[cid].resolve())
        cal_sources.append(item)
    data["calibrated_sources"] = cal_sources

    overrides: list[dict] = []
    for item in base_lock.get("weight_overrides", []):
        cid = item["id"]
        if cid in QWEN_CAL_IDS:
            if cid not in override_map:
                continue
            item = dict(item)
            item["path"] = str(override_map[cid].resolve())
        overrides.append(item)
    data["weight_overrides"] = overrides
    out_path.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")


def run_step(label: str, cmd: list[str], log_path: Path) -> None:
    proc = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, check=False)
    log_path.write_text(
        f"$ {' '.join(cmd)}\n{proc.stdout}\n{proc.stderr}\n", encoding="utf-8"
    )
    if proc.returncode != 0:
        raise RuntimeError(f"{label} 失败（exit={proc.returncode}），日志：{log_path}\n{proc.stdout}\n{proc.stderr}")
    tail = [line for line in proc.stdout.strip().splitlines() if line.strip()][-2:]
    for line in tail:
        log(f"{label}: {line}")


def run_pipeline(work: Path, qwen_dir: Path, base_db: Path) -> dict[str, dict[str, Path]]:
    base_lock = load_lock()
    # stage lock 放在本次 work 目录内（临时目录或显式 --work-dir），不再污染 tools/lexicon/；
    # build_clean_lexicon 通过 --root ROOT 解析 lock 中的仓库相对路径。
    stage_lock = work / "sources.lock.json"
    logs = work / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    outputs: dict[str, dict[str, Path]] = {
        key: {role: work / f"{key}.{role}" for role in roles}
        for key, roles in {
            "v8": ("tsv",),
            "v9": ("tsv",),
            "v10": ("tsv", "cal", "audit"),
            "v11": ("tsv", "cal", "audit"),
            "v12": ("cal", "audit"),
        }.items()
    }

    def build_db(name: str, enabled_calibrated: list[str], extra_cal: dict[str, Path], extra_over: dict[str, Path]) -> Path:
        out = work / f"stage-{name}.db"
        build_stage_lock(
            base_lock,
            base_db=base_db,
            calibrated_map=extra_cal,
            override_map=extra_over,
            enabled_calibrated=enabled_calibrated,
            out_path=stage_lock,
        )
        run_step(
            f"build-{name}",
            [
                sys.executable, str(ROOT / "tools/build_clean_lexicon.py"),
                "--lock", str(stage_lock),
                "--root", str(ROOT),
                "--level1", str(LEVEL1_PATH),
                "--stoplist", str(LEX_DIR / "stoplist.tsv"),
                "--syllables", str(LEX_DIR / "syllables_413.txt"),
                "--overrides", str(LEX_DIR / "polyphone_overrides.tsv"),
                "--out-db", str(out),
                "--revision", f"qwen-pipeline-{name}",
            ],
            logs / f"build-{name}.log",
        )
        return out

    try:
        # 1) v8
        pre_v8 = build_db("pre-v8", ["calibrated-v7"], {}, {})
        run_step(
            "v8",
            [
                sys.executable, str(LEX_DIR / "build_qwen_supplement_v8.py"),
                "--qwen-dir", str(qwen_dir), "--db", str(pre_v8),
                "--out", str(outputs["v8"]["tsv"]),
            ],
            logs / "v8.log",
        )

        # 2) v9
        pre_v9 = build_db(
            "pre-v9", ["calibrated-v7", "calibrated-v8"],
            {"calibrated-v8": outputs["v8"]["tsv"]}, {},
        )
        run_step(
            "v9",
            [
                sys.executable, str(LEX_DIR / "build_qwen_supplement_v9.py"),
                "--qwen-dir", str(qwen_dir), "--db", str(pre_v9),
                "--v8", str(outputs["v8"]["tsv"]),
                "--out", str(outputs["v9"]["tsv"]),
            ],
            logs / "v9.log",
        )

        # 3) v10
        pre_v10 = build_db(
            "pre-v10", ["calibrated-v7", "calibrated-v8", "calibrated-v9"],
            {"calibrated-v8": outputs["v8"]["tsv"], "calibrated-v9": outputs["v9"]["tsv"]}, {},
        )
        run_step(
            "v10",
            [
                sys.executable, str(LEX_DIR / "build_qwen_calibration_v10.py"),
                "--qwen-dir", str(qwen_dir), "--db", str(pre_v10),
                "--level1", str(LEVEL1_PATH),
                "--v8", str(outputs["v8"]["tsv"]),
                "--v9", str(outputs["v9"]["tsv"]),
                "--out-new", str(outputs["v10"]["tsv"]),
                "--out-cal", str(outputs["v10"]["cal"]),
                "--out-audit", str(outputs["v10"]["audit"]),
            ],
            logs / "v10.log",
        )

        # 4) v11
        pre_v11 = build_db(
            "pre-v11",
            ["calibrated-v7", "calibrated-v8", "calibrated-v9", "calibrated-v10"],
            {
                "calibrated-v8": outputs["v8"]["tsv"],
                "calibrated-v9": outputs["v9"]["tsv"],
                "calibrated-v10": outputs["v10"]["tsv"],
            },
            {"qwen-calibration-v10": outputs["v10"]["cal"]},
        )
        sogou = [
            str(LEX_DIR / "sogou_supplement_v2.tsv"),
            str(LEX_DIR / "sogou_supplement_v3.tsv"),
        ]
        run_step(
            "v11",
            [
                sys.executable, str(LEX_DIR / "build_qwen_calibration_v11.py"),
                "--qwen-dir", str(qwen_dir), "--db", str(pre_v11),
                "--level1", str(LEVEL1_PATH),
                "--v8", str(outputs["v8"]["tsv"]),
                "--v9", str(outputs["v9"]["tsv"]),
                "--v10", str(outputs["v10"]["tsv"]),
                "--sogou", *[p for p in sogou if Path(p).is_file()],
                "--out-new", str(outputs["v11"]["tsv"]),
                "--out-cal", str(outputs["v11"]["cal"]),
                "--out-audit", str(outputs["v11"]["audit"]),
            ],
            logs / "v11.log",
        )

        # 5) v12
        pre_v12 = build_db(
            "pre-v12",
            ["calibrated-v7", "calibrated-v8", "calibrated-v9", "calibrated-v10", "calibrated-v11"],
            {
                "calibrated-v8": outputs["v8"]["tsv"],
                "calibrated-v9": outputs["v9"]["tsv"],
                "calibrated-v10": outputs["v10"]["tsv"],
                "calibrated-v11": outputs["v11"]["tsv"],
            },
            {
                "qwen-calibration-v10": outputs["v10"]["cal"],
                "qwen-calibration-v11": outputs["v11"]["cal"],
            },
        )
        run_step(
            "v12",
            [
                sys.executable, str(LEX_DIR / "build_qwen_calibration_v12.py"),
                "--qwen-dir", str(qwen_dir), "--db", str(pre_v12),
                "--level1", str(LEVEL1_PATH),
                "--out-cal", str(outputs["v12"]["cal"]),
                "--out-audit", str(outputs["v12"]["audit"]),
            ],
            logs / "v12.log",
        )
    finally:
        stage_lock.unlink(missing_ok=True)
    return outputs


def read_tsv_rows(path: Path) -> dict[str, tuple[str, str, int, str]]:
    rows: dict[str, tuple[str, str, int, str]] = {}
    if not path.is_file():
        return rows
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 4:
            continue
        try:
            weight = int(cols[2])
        except ValueError:
            continue
        rows[cols[0]] = (cols[1], cols[2], weight, cols[3])
    return rows


def diff_tsv(old_path: Path, new_path: Path, limit: int = 25) -> dict:
    old = read_tsv_rows(old_path)
    new = read_tsv_rows(new_path)
    old_keys, new_keys = set(old), set(new)
    added = sorted(new_keys - old_keys)
    removed = sorted(old_keys - new_keys)
    changed = [(w, old[w], new[w]) for w in sorted(old_keys & new_keys) if old[w] != new[w]]
    changed.sort(key=lambda item: (-abs(item[2][2] - item[1][2]), item[0]))
    return {
        "old": len(old), "new": len(new), "added": added, "removed": removed, "changed": changed, "limit": limit,
    }


def render_report(
    base_db: Path,
    qwen_dir: Path,
    results: dict[str, dict[str, Path]],
    *,
    write: bool,
) -> tuple[str, bool]:
    lock = load_lock()
    diffs: dict[tuple[str, str], dict] = {}
    any_diff = False
    for stage, roles in results.items():
        for role, new_path in roles.items():
            old_path = OUTPUTS[stage][role]
            if new_path.suffix == ".tsv":
                d = diff_tsv(old_path, new_path)
                diffs[(stage, role)] = d
                if d["added"] or d["removed"] or d["changed"]:
                    any_diff = True
            else:
                same = old_path.is_file() and old_path.read_bytes() == new_path.read_bytes()
                if not same:
                    any_diff = True
                diffs[(stage, role)] = {"binary_diff": not same}

    lines = [
        "# Qwen v8~v12 统一管线变更报告",
        "",
        f"- 基线库：`{base_db.name}`（SHA-256 `{sha256_file(base_db)}`）",
        f"- Qwen 资产目录：`{qwen_dir}`",
        f"- 运行模式：{'write（已写回提交路径）' if write else 'check（未写回）'}",
        f"- 是否与已提交结果一致：{'**是**' if not any_diff else '**否，存在差异**'}",
        "",
        "## 各层汇总",
        "",
        "| 层 | 产物 | 旧条数 | 新条数 | 新增 | 删除 | 权重/标签变化 | 状态 |",
        "|---|---|---:|---:|---:|---:|---:|---|",
    ]
    for (stage, role), d in diffs.items():
        if "binary_diff" in d:
            lines.append(
                f"| {stage} | {role} | - | - | - | - | - | {'变化' if d['binary_diff'] else '一致'} |"
            )
        else:
            changed_flag = bool(d["added"] or d["removed"] or d["changed"])
            lines.append(
                f"| {stage} | {role} | {d['old']} | {d['new']} | {len(d['added'])} | "
                f"{len(d['removed'])} | {len(d['changed'])} | {'变化' if changed_flag else '一致'} |"
            )
    lines += ["", "## 变更明细（新增/删除各前 25，权重变化前 25）", ""]
    for (stage, role), d in diffs.items():
        if "binary_diff" in d or not (d["added"] or d["removed"] or d["changed"]):
            continue
        lines += [f"### {stage} / {role}", ""]
        if d["added"]:
            lines.append(f"- 新增（{len(d['added'])}）：{'、'.join(d['added'][:d['limit']])}")
        if d["removed"]:
            lines.append(f"- 删除（{len(d['removed'])}）：{'、'.join(d['removed'][:d['limit']])}")
        if d["changed"]:
            lines.append(f"- 权重/标签变化（{len(d['changed'])}，前 {min(len(d['changed']), d['limit'])}）：")
            for word, old, new in d["changed"][:d["limit"]]:
                lines.append(
                    f"  - {word}：{old[2]} → {new[2]}（{old[3]} → {new[3]}）"
                )
        lines.append("")
    if not any_diff:
        lines += ["各层生成结果与已提交文件逐字节/逐行一致。", ""]
    return "\n".join(lines), any_diff


def write_fingerprint(qwen_dir: Path, base_db: Path) -> None:
    lock = load_lock()
    data = {
        "schema": 1,
        "base_sha256": sha256_file(base_db),
        "level1_sha256": sha256_file(LEVEL1_PATH),
        "qwen_assets": {name: sha256_file(qwen_dir / f"{name}.dict.yaml.gz") for name in QWEN_ASSETS},
        "scripts": {
            name: sha256_file(LEX_DIR / name)
            for name in (
                "build_qwen_supplement_v8.py", "build_qwen_supplement_v9.py",
                "build_qwen_calibration_v10.py", "build_qwen_calibration_v11.py",
                "build_qwen_calibration_v12.py", "build_qwen_pipeline.py",
            )
        },
        "outputs": {
            f"{stage}/{role}": sha256_file(path)
            for stage, roles in OUTPUTS.items()
            for role, path in roles.items()
        },
        "upstream_qwen_tag": lock.get("upstream", {}).get("rime_qwen_freq", {}).get("tag"),
    }
    FINGERPRINT_PATH.write_text(
        json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", required=True)
    ap.add_argument("--base-db", default=None, help="覆盖 lock 中的白霜基线（上游更新时用候选基线）")
    ap.add_argument("--report", default=str(REPORT_PATH))
    ap.add_argument("--work-dir", default=None, help="可选持久工作目录（默认临时目录，结束自动清理）")
    ap.add_argument("--write", action="store_true", help="把生成结果写回已提交路径并刷新指纹")
    args = ap.parse_args()

    qwen_dir = Path(args.qwen_dir)
    for name in QWEN_ASSETS:
        p = qwen_dir / f"{name}.dict.yaml.gz"
        if not p.is_file():
            print(f"缺少 Qwen 资产：{p}", file=sys.stderr)
            return 2

    lock = load_lock()
    if args.base_db:
        base_db = Path(args.base_db)
    else:
        base_db = ROOT / lock["base"]["path"]
    if not base_db.is_file():
        print(f"缺少白霜基线：{base_db}", file=sys.stderr)
        return 2

    cleanup = None
    if args.work_dir:
        work = Path(args.work_dir)
        if work.exists():
            shutil.rmtree(work)
        work.mkdir(parents=True)
    else:
        cleanup = tempfile.TemporaryDirectory(prefix="milanime-qwen-pipeline-")
        work = Path(cleanup.name)
    try:
        results = run_pipeline(work, qwen_dir, base_db)
        report_text, any_diff = render_report(base_db, qwen_dir, results, write=args.write)
        report_path = Path(args.report)
        report_path.parent.mkdir(parents=True, exist_ok=True)
        report_path.write_text(report_text, encoding="utf-8")
        log(f"变更报告 -> {report_path}（{'有差异' if any_diff else '一致'}）")
        if args.write:
            for stage, roles in results.items():
                for role, new_path in roles.items():
                    dst = OUTPUTS[stage][role]
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(new_path, dst)
            write_fingerprint(qwen_dir, base_db)
            log(f"已写回 {sum(len(r) for r in results.values())} 个 Qwen 层产物与指纹")
            return 0
        if any_diff:
            log("check 模式：生成结果与已提交文件不一致，退出 2")
            return 2
        log("check 模式：所有产物一致")
        return 0
    finally:
        if cleanup is not None:
            cleanup.cleanup()


if __name__ == "__main__":
    raise SystemExit(main())