#!/usr/bin/env python3
"""解析 `adb shell dumpsys gfxinfo <pkg>` 文本，输出稳定 JSON 供真机基线比较。"""
import json
import re
import sys


def parse(text):
    out = {
        "total_frames": None,
        "janky_frames": None,
        "janky_percent": None,
        "p50_ms": None,
        "p90_ms": None,
        "p95_ms": None,
        "p99_ms": None,
        "jank_types": {},
    }
    m = re.search(r"Total frames rendered:\s*(\d+)", text)
    if m:
        out["total_frames"] = int(m.group(1))
    m = re.search(r"Janky frames:\s*(\d+)\s*\(([\d.]+)%\)", text)
    if m:
        out["janky_frames"] = int(m.group(1))
        out["janky_percent"] = float(m.group(2))
    for p in (50, 90, 95, 99):
        m = re.search(rf"{p}(?:st|nd|rd|th) percentile:\s*(\d+(?:\.\d+)?)\s*ms", text)
        if m:
            out[f"p{p}_ms"] = float(m.group(1))
    for key in (
        "Number Missed Vsync",
        "Number High input latency",
        "Number Slow UI thread",
        "Number Slow bitmap uploads",
        "Number Slow issue draw commands",
        "Number Frame deadline missed",
    ):
        m = re.search(re.escape(key) + r":\s*(\d+)", text)
        if m:
            out["jank_types"][key] = int(m.group(1))
    return out


def main():
    if len(sys.argv) < 2:
        print("usage: parse-gfxinfo.py <gfxinfo.txt>", file=sys.stderr)
        return 2
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        print(json.dumps(parse(f.read()), ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
