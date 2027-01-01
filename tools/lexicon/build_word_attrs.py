#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从项目词表来源生成词条领域/语体属性位只读表（v0.9.279）。

输出 TSV（UTF-8，按词字节序升序）：`词<TAB>属性位十进制`。
属性位与 rust/src/word_attrs.rs 保持一致：
  1 口语 | 2 网络 | 4 书面/正式 | 8 人名 | 16 地名 | 32 机构 | 64 科技 | 128 金融 | 256 医疗
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LOCK_PATH = ROOT / "tools/lexicon/sources.lock.json"

ATTR_COLLOQUIAL = 1
ATTR_INTERNET = 2
ATTR_FORMAL = 4
ATTR_PERSON = 8
ATTR_PLACE = 16
ATTR_ORG = 32
ATTR_TECH = 64
ATTR_FINANCE = 128
ATTR_MEDICAL = 256

CATEGORY_RULES = [
    (("网络", "流行", "热梗", "社交", "表情", "弹幕"), ATTR_INTERNET | ATTR_COLLOQUIAL),
    (("口语", "日常", "聊天", "生活", "日常口语"), ATTR_COLLOQUIAL),
    (("金融", "股票", "证券", "基金", "财经", "财报", "股市", "宏观", "商品", "投资", "银行"), ATTR_FINANCE),
    (("科技", "AI", "人工智能", "工程", "编程", "软件", "互联网", "数码", "计算机", "芯片", "研发"), ATTR_TECH),
    (("医疗", "健康", "医学", "药物", "疾病", "临床"), ATTR_MEDICAL),
    (("人名", "姓氏", "姓名", "称呼", "人名地名"), ATTR_PERSON),
    (("地名", "地区", "城市", "地点", "行政区", "省名"), ATTR_PLACE),
    (("机构", "公司", "组织", "学校", "品牌", "政务", "机关"), ATTR_ORG),
    (("法律", "合同", "公文", "正式", "书面", "文书", "书面语"), ATTR_FORMAL),
]

# 不依赖类别名的少量词面补充（与项目词表同源，避免把网络热词/领域词漏标）。
WORD_HINTS: dict[str, int] = {
    "键值": ATTR_TECH, "键值缓存": ATTR_TECH, "分布式追踪": ATTR_TECH, "慢请求": ATTR_TECH,
    "人工智能": ATTR_TECH, "大模型": ATTR_TECH, "算法": ATTR_TECH, "数据库": ATTR_TECH,
    "服务器": ATTR_TECH, "接口": ATTR_TECH, "编译": ATTR_TECH, "芯片": ATTR_TECH,
    "股票": ATTR_FINANCE, "基金": ATTR_FINANCE, "证券": ATTR_FINANCE, "债券": ATTR_FINANCE,
    "汇率": ATTR_FINANCE, "利率": ATTR_FINANCE, "财报": ATTR_FINANCE, "涨停": ATTR_FINANCE,
    "医院": ATTR_MEDICAL | ATTR_ORG, "医生": ATTR_MEDICAL, "处方": ATTR_MEDICAL, "门诊": ATTR_MEDICAL,
    "合同": ATTR_FORMAL, "方案": ATTR_FORMAL, "报告": ATTR_FORMAL, "申请": ATTR_FORMAL,
}


def flags_for_category(category: str) -> int:
    flags = 0
    for keywords, bits in CATEGORY_RULES:
        if any(k in category for k in keywords):
            flags |= bits
    return flags


def collect_attrs(lock_path: Path = LOCK_PATH) -> dict[str, int]:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    attrs: dict[str, int] = {}
    sources = list(lock.get("tsv_sources", [])) + list(lock.get("calibrated_sources", []))
    for src in sources:
        path = ROOT / src["path"]
        if not path.is_file():
            continue
        has_category = src.get("id") in {"finance", "internet_v6", "tech_v11", "domain_v11", "daily_v3", "daily_v6"}
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            word = cols[0].strip()
            if not word:
                continue
            flags = 0
            if len(cols) >= 3:
                category = cols[2].strip()
                flags |= flags_for_category(category)
            if has_category and src.get("id") in {"internet_v6"}:
                flags |= ATTR_INTERNET | ATTR_COLLOQUIAL
            if has_category and src.get("id") in {"daily_v3", "daily_v6"}:
                flags |= ATTR_COLLOQUIAL
            flags |= WORD_HINTS.get(word, 0)
            if flags:
                attrs[word] = attrs.get(word, 0) | flags
    return attrs


def write_attrs(attrs: dict[str, int], out_path: Path) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    lines = ["# v0.9.279 词条领域/语体属性位（工具生成勿手改；位定义见 rust/src/word_attrs.rs）"]
    for word in sorted(attrs, key=lambda w: w.encode("utf-8")):
        if attrs[word]:
            lines.append(f"{word}\t{attrs[word]}")
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="tools/lexicon/word_style_attrs.tsv")
    ap.add_argument("--asset", default=None, help="同时写出到运行时资产路径")
    args = ap.parse_args()
    attrs = collect_attrs()
    out = ROOT / args.out
    write_attrs(attrs, out)
    if args.asset:
        write_attrs(attrs, ROOT / args.asset)
    print(f"word attrs: {len(attrs)} words -> {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
