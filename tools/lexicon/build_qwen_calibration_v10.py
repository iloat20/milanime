#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用 rime-qwen-freq v0.4.1 资产生成 v10 词库校准与领域补充表。

本脚本不运行 14B 大模型，而是直接消费 rime-qwen-freq 已经离线蒸馏好的资产：
1. 低置信既有词频校准：对当前词库里权重 <2000、在 zhwiki/zhwiktionary/moegirl/web_slang
   至少两个来源共现、Qwen 原始权重 >=1000、jieba 收录、wordfreq zipf >=3.6 的既有词，
   用 Qwen 权重映射回本地尺度；仅处理同拼音键无其他词的条目，确保不会改变既有同键排序。
2. 贝叶斯领域对数几率提权：消费 cs_ai 的 Delta_CS 预计算权重（Qwen3-14B-Base 的目标域
   相对通用域对数几率差已编码在权重中），对当前 CS/AI 词条抬权，替换拍脑袋固定倍数；
   同键若有其他既有首词，目标权重不超过首词的 90%，避免抢走日常候选。
3. 扩展 Qwen 领域/日常词表：人工审定的 2-4 字 CS/AI 术语 + 轻量日常变体；权重优先取
   cs_ai 原始权重，缺失时用项目默认 4000，由 build_clean_lexicon.py 统一映射并做同键保护。

输出：
  - rime_qwen_freq_v10.tsv：新增词条（calibrated_sources，标签 qwen-curated / qwen-v10）
  - qwen_calibration_v10.tsv：既有词条抬权（weight_overrides）
  - qwen_calibration_v10_audit.md：可复现的统计摘要

用法：
  python3 tools/lexicon/build_qwen_calibration_v10.py \
      --qwen-dir /tmp/v190/qwen --db /tmp/v190/full_189.db \
      --level1 tools/lexicon/level1_3500.tsv \
      --v8 tools/lexicon/rime_qwen_freq_v8.tsv --v9 tools/lexicon/rime_qwen_freq_v9.tsv \
      --out-new tools/lexicon/rime_qwen_freq_v10.tsv \
      --out-cal tools/lexicon/qwen_calibration_v10.tsv \
      --out-audit tools/lexicon/qwen_calibration_v10_audit.md
"""
from __future__ import annotations

import argparse
import gzip
import math
import re
import sqlite3
import sys
from pathlib import Path as _Path

import jieba
from opencc import OpenCC
from pypinyin import Style, lazy_pinyin
from wordfreq import zipf_frequency

sys.path.insert(0, str(_Path(__file__).resolve().parent.parent))
from build_clean_lexicon import PROJECT_WEIGHT_CAP, _project_pinyin_matches, project_auto_weight  # noqa: E402
from lexicon_clean import load_level1  # noqa: E402

HAN = re.compile(r"^[\u4e00-\u9fff]+$")
GENERAL_SOURCES = ("zhwiki", "zhwiktionary", "moegirl", "web_slang")
CS_SRC = "cs_ai"
# 通用内容过滤：与 v9 补充词表保持同一中性口径。
EXCLUDE_KEYWORDS = (
    "党", "政府", "人大", "政协", "主席", "总理", "书记", "革命", "运动",
    "宗教", "基督", "天主", "佛", "战争", "军事", "军队", "民族", "独立",
    "解放", "殖民", "帝国", "恐怖", "暴力", "色情", "性交", "性爱", "赌", "毒",
    "枪", "自杀", "裸", "淫", "袁世凯", "陈独秀",
)
# 只对语义中性的既有常用词/地名做低权重校准；避免人名、译名碎片与政治历史专名。
GENERIC_CALIBRATION_ALLOWLIST = {
    "开发区", "白云", "温泉", "火车站", "张家口", "黑龙江省", "安宁", "矿区", "周口",
    "自治县", "长白", "尼泊尔", "林肯", "马赛", "佛罗里达", "穆罕默德", "马其顿",
    "日本航空", "孟加拉", "乌克兰人",
}

# 人工审定 CS/AI/软件工程词表 v10（只补充当前词库与 v8/v9 均缺失的 2-4 字词）。
CURATED_CS_AI_V10 = """
栈帧 交叉熵 幂律 动量法 流匹配 异步消息 节点数 节点号 初始化表 删除列 访问表 核心库
数据转储 用户流失 设计协议 特征分 酉矩阵 幅移键控 脉码调制 帧封装 余切向量 可分张量 分子图
向量检索 检索增强 微调数据 对齐训练 偏好优化 直接偏好 推理引擎 推理框架 推理服务 量化感知
低秩分解 参数高效 模型蒸馏 蒸馏损失 对比损失 排序损失 边界损失 焦点损失 标签平滑 特征缩放
归一化层 批归一化 层归一化 残差块 注意力头 词嵌入 上下文化 嵌入层 输出层 激活层 空洞卷积
转置卷积 池化窗口 批大小 余弦退火 权重衰减 梯度裁剪 早停 模型集成 投票集成 堆叠集成 梯度提升
极端梯度 支持向量 核方法 超参搜索 网格搜索 元启发式 推理机 语义解析 依存句法 命名实体 实体链接
事件抽取 文本匹配 文本摘要 语义分割 实例分割 数据标注 标注工具 主动学习 弱监督 自训练 伪标签
生成对抗 流模型 自监督 掩码语言 词表裁剪 子词 序列长度 位置插值 因果掩码 填充掩码 批次大小
显存占用 显存优化 模型并行 张量并行 流水并行 梯度同步 环形通信 通信开销 容错机制 断点续训
模型服务 推理延迟 首字延迟 缓存复用 前缀缓存 键值缓存 键值压缩 算子融合 内核优化 显存池
异步执行 分代回收 悬空指针 指针算术 代数类型 注册中心 配置中心 熔断降级 限流算法 漏桶算法
重试策略 最终一致 强一致 分片路由 副本同步 前缀索引 哈希索引 正排索引 缓存穿透 缓存击穿
缓存雪崩 缓存预热 蓝绿部署 回滚策略 性能剖析 火焰图 链路追踪 日志聚合 指标监控 告警规则
远程过程 接口描述 服务契约 面向切面 领域驱动 事件溯源 读写模型 命令查询 目标代码 链接器
容器编排 服务网格 边车代理 网关路由 流量治理 灰度流量 影子流量
""".split()
DEFAULT_CURATED_WEIGHT = 4000
# 一级字表未收但 CS/AI 领域常用的技术字；只对人工审定新词放行，校准/提权既有词仍按一级字表。
TECH_ALLOWED_CHARS = {"帧", "熵", "幂"}


def load_qwen_asset(path: str) -> dict[str, int]:
    out: dict[str, int] = {}
    with gzip.open(path, "rt", encoding="utf-8") as fh:
        started = False
        for line in fh:
            line = line.rstrip("\n")
            if line == "...":
                started = True
                continue
            if not started or not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            try:
                weight = int(float(parts[2]))
            except ValueError:
                continue
            if weight > 0:
                out[parts[0]] = max(out.get(parts[0], 0), weight)
    return out


def load_lexicon(db_path: str) -> tuple[dict[str, int], dict[str, dict[str, int]]]:
    con = sqlite3.connect(db_path)
    try:
        tables = [r[0] for r in con.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )]
        words: dict[str, int] = {}
        keys: dict[str, dict[str, int]] = {}
        for table in tables:
            for key, value, weight in con.execute(
                f'select key, value, weight from "{table}"'
            ):
                weight = int(weight or 0)
                words[value] = max(words.get(value, 0), weight)
                bucket = keys.setdefault(key, {})
                if value not in bucket or weight > bucket[value]:
                    bucket[value] = weight
        return words, keys
    finally:
        con.close()


def load_existing_tsv(path: str) -> set[str]:
    out: set[str] = set()
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if line and not line.startswith("#"):
                out.add(line.split("\t", 1)[0].strip())
    return out


def pinyin_of(word: str) -> str:
    return " ".join(lazy_pinyin(word, style=Style.NORMAL))


def existing_pinyin(holding: list[str], keys: dict[str, dict[str, int]]) -> str:
    """既有词抬权必须落在词库原有拼音键上，禁止用 pypinyin 另造重音/异读重复条目。"""
    best_key = max(holding, key=lambda key: max(keys[key].values()))
    return best_key.replace("'", " ")


def excluded(word: str) -> bool:
    return any(keyword in word for keyword in EXCLUDE_KEYWORDS)


def local_weight(raw: int, word: str) -> int:
    """与 build_clean_lexicon.py 的校准补充词映射完全一致：log-log 映射 + zipf 封顶。"""
    mapped = math.exp((math.log(float(max(1, raw))) - 2.043864) / 0.825259)
    zipf = max(0.0, float(zipf_frequency(word, "zh")))
    zipf_cap = project_auto_weight(word, zipf, "常用词", "") * 2
    return max(1, min(int(round(mapped)), int(zipf_cap), PROJECT_WEIGHT_CAP))


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--v8", required=True)
    ap.add_argument("--v9", required=True)
    ap.add_argument("--out-new", required=True)
    ap.add_argument("--out-cal", required=True)
    ap.add_argument("--out-audit", required=True)
    args = ap.parse_args()

    jieba.initialize()
    level1 = set(load_level1(args.level1).keys())
    words, keys = load_lexicon(args.db)
    existing = set(words)
    excluded_existing = load_existing_tsv(args.v8) | load_existing_tsv(args.v9)
    cc = OpenCC("t2s")
    assets = {
        name: load_qwen_asset(f"{args.qwen_dir}/{name}.dict.yaml.gz")
        for name in (*GENERAL_SOURCES, CS_SRC)
    }
    general = {name: assets[name] for name in GENERAL_SOURCES}
    cs_ai = assets[CS_SRC]

    # 1) 既有低置信词频校准：同键唯一，只用 Qwen 多源共识抬权，绝不改动同键竞争关系。
    generic_rows: list[tuple[str, str, int, int]] = []
    for word, current in sorted(words.items()):
        if word not in GENERIC_CALIBRATION_ALLOWLIST:
            continue
        if current >= 2000 or not HAN.match(word) or not (2 <= len(word) <= 4):
            continue
        if any(ch not in level1 for ch in word) or cc.convert(word) != word or excluded(word):
            continue
        holding = [key for key, bucket in keys.items() if word in bucket]
        if not holding or any(len(keys[key]) != 1 for key in holding):
            continue
        present = [general[name].get(word, 0) for name in GENERAL_SOURCES]
        qwen_weight = max(present)
        if sum(v > 0 for v in present) < 2 or qwen_weight < 1000:
            continue
        target = local_weight(qwen_weight, word)
        if target > current:
            generic_rows.append((word, existing_pinyin(holding, keys), target, current))

    # 2) 贝叶斯领域对数几率提权：直接消费 cs_ai 的 Delta_CS 权重。
    #    cs_ai 权重本身即 Qwen3-14B-Base 的目标域/通用域对数几率差；不做固定倍数放大。
    domain_rows: list[tuple[str, str, int, int]] = []
    for word, qwen_weight in sorted(cs_ai.items(), key=lambda kv: (-kv[1], kv[0])):
        if word not in existing or not HAN.match(word) or not (2 <= len(word) <= 4):
            continue
        if any(ch not in level1 for ch in word) or cc.convert(word) != word or excluded(word):
            continue
        current = words[word]
        # 领域词允许覆盖 2k-10k 的低置信段（如 分布式 2164、源代码 1373），高权常用词保持不动。
        if current >= 10000 or qwen_weight < 100:
            continue
        target = local_weight(qwen_weight, word)
        if target <= current:
            continue
        holding = [key for key, bucket in keys.items() if word in bucket]
        for key in holding:
            bucket = keys[key]
            top_word, top_weight = max(bucket.items(), key=lambda kv: kv[1])
            if top_word != word:
                target = min(target, int(top_weight * 0.9))
        if target > current and target >= current * 1.15 and target >= current + 10:
            domain_rows.append((word, existing_pinyin(holding, keys), target, current))

    # 3) 新词扩展：人工审定 CS/AI 术语，优先用 cs_ai 原始权重，缺失用项目默认。
    new_rows: list[tuple[str, str, int, str]] = []
    for word in CURATED_CS_AI_V10:
        if word in existing or word in excluded_existing:
            continue
        if not HAN.match(word) or not (2 <= len(word) <= 4):
            continue
        if (any(ch not in level1 and ch not in TECH_ALLOWED_CHARS for ch in word)
                or cc.convert(word) != word or excluded(word)):
            continue
        pinyin = pinyin_of(word)
        if not _project_pinyin_matches(word, pinyin.replace(" ", "'")):
            continue
        raw = cs_ai.get(word, DEFAULT_CURATED_WEIGHT)
        tag = "qwen-curated" if word in cs_ai else "qwen-v10"
        new_rows.append((word, pinyin, raw, tag))
    new_rows.sort(key=lambda r: (-r[2], r[0]))

    _Path(args.out_new).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out_new, "w", encoding="utf-8") as fh:
        fh.write("# rime-qwen-freq v0.4.1 离线校准补充词表 v10（增量扩展，工具生成，勿手改）\n")
        fh.write("# 来源：https://github.com/mizorewww/rime-qwen-freq （MIT；见 app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt）\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>原始校准权重(1-300000)<TAB>标签（qwen-curated / qwen-v10）\n")
        fh.write("# qwen-curated=cs_ai 资产中已带 Qwen 贝叶斯领域对数几率提权权重的缺失术语；qwen-v10=人工审定的 CS/AI 术语\n")
        for word, pinyin, raw, tag in new_rows:
            fh.write(f"{word}\t{pinyin}\t{raw}\t{tag}\n")

    cal_rows = sorted(
        [(w, py, target, "lowfreq", old) for w, py, target, old in generic_rows]
        + [(w, py, target, "domain-lift", old) for w, py, target, old in domain_rows],
        key=lambda r: (-r[2], r[0]),
    )
    with open(args.out_cal, "w", encoding="utf-8") as fh:
        fh.write("# Qwen v10 既有词权重校准表（weight_overrides，只抬权；工具生成，勿手改）\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>目标权重<TAB>原因（lowfreq=多源共识低置信校准 / domain-lift=cs_ai 贝叶斯领域对数几率）\n")
        for word, pinyin, target, kind, old in cal_rows:
            fh.write(f"{word}\t{pinyin}\t{target}\tqwen-v10-{kind}(old={old})\n")

    old_by_word = {w: old for w, _py, _t, _k, old in cal_rows}
    lines = [
        "# Qwen v10 校准审计摘要",
        "",
        "本文件由 `tools/lexicon/build_qwen_calibration_v10.py` 生成；不运行 14B 模型，直接消费"
        " rime-qwen-freq v0.4.1 已离线蒸馏的 Qwen3-14B-Base 权重资产。",
        "既有词抬权一律沿用词库原有拼音键（`existing_pinyin`），不使用 pypinyin 另造异读键，"
        "避免为 尼泊尔 / 微调 / 长白 / 代码行 / 长连接 / 重排序 等词生成重复条目。",
        "",
        "## 统计",
        "",
        f"- 新增词条：{len(new_rows)}（qwen-curated {sum(1 for r in new_rows if r[3] == 'qwen-curated')}，qwen-v10 {sum(1 for r in new_rows if r[3] == 'qwen-v10')}）",
        f"- 既有低置信校准（同键唯一，通用多源共识）：{len(generic_rows)}",
        f"- 既有领域提权（cs_ai Delta_CS）：{len(domain_rows)}",
        f"- 既有词总抬权：{len(cal_rows)}",
        "",
        "## 低置信校准示例（旧权重 → 目标权重）",
        "",
    ]
    for word, _py, target, old in sorted(generic_rows, key=lambda r: -r[2])[:15]:
        lines.append(f"- {word}：{old} → {target}")
    lines += ["", "## 领域提权示例（旧权重 → 目标权重）", ""]
    for word, _py, target, old in sorted(domain_rows, key=lambda r: -r[2])[:20]:
        lines.append(f"- {word}：{old} → {target}")
    lines += ["", "## 新增词示例", ""]
    for word, _py, raw, tag in new_rows[:30]:
        lines.append(f"- {word}（{tag}，Qwen 原始 {raw}）")
    lines.append("")
    _Path(args.out_audit).write_text("\n".join(lines), encoding="utf-8")

    print(
        f"v10 new={len(new_rows)} generic={len(generic_rows)} domain={len(domain_rows)} "
        f"cal={len(cal_rows)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
