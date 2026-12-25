#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 rime-qwen-freq v0.4.1 资产蒸馏可安全合入的补充词表。

原始 zhwiki/moegirl 词表含大量标题碎片（乌克/澳大/坐月/是模型），不能整包导入。
本脚本只保留三类高置信词条：
1. 人工审定的 CS/AI 专业术语（cs_ai 桶，qwen-curated）；
2. 人工审定的网络流行语（web_slang 桶，qwen-bulk，低于同键既有首词）；
3. 在 zhwiki / zhwiktionary / moegirl 至少两个独立来源同时出现、且不是任何既有词或
   qwen 词条前后缀碎片的百科词（qwen-bulk）。
仅输出当前词库缺失的 2–4 字纯汉字词条；权重保留 qwen 原始校准值（1–300000），由
build_clean_lexicon.py 统一做 log-log 尺度映射、zipf 封顶与首词保护。

用法：
    python3 tools/lexicon/build_qwen_supplement_v8.py \
        --qwen-dir /tmp/qwen_assets --db /tmp/cur_full.db \
        --out tools/lexicon/rime_qwen_freq_v8.tsv
"""
from __future__ import annotations

import argparse
import gzip
import re
import sqlite3
from opencc import OpenCC

import sys as _sys
from pathlib import Path as _Path
_sys.path.insert(0, str(_Path(__file__).resolve().parent.parent))
from build_clean_lexicon import _normalize_key, _project_pinyin_matches, _valid_key  # noqa: E402
from lexicon_clean import load_level1  # noqa: E402

HAN = re.compile(r"^[\u4e00-\u9fff]+$")
BAD_CHARS = set("的了着过吗呢吧啊呀哦嘛矣焉哉乎之")
META_SUFFIXES = ("用户页", "讨论页", "分类", "模板", "条目", "消歧义", "维基", "列表")
SRC_NAMES = ("zhwiki", "zhwiktionary", "moegirl", "web_slang", "cs_ai")

# 人工审定的 CS/AI 术语（仅当 cs_ai 资产中确实存在且当前词库缺失时输出）。
CURATED_CS_AI = """
验证集 持续学习 元学习 纯函数 测试集 自注意力 计算图 计算资源 边缘计算 知识图谱
资源池 表示学习 预计算 查询表 服务发现 多智能体 价值函数 智能代理 扩散模型 思维链
逻辑回归 异常流量 前向传播 路径压缩 软计算 最大堆 流数据 对比学习 世界模型 位置编码
稳定分布 设备树 流密码 数据泄漏 训练集 先验知识 令牌桶 局部最优 自编码器 优势函数
活锁 程序中断 图优化 去量化 共识算法 半精度 数据溢出 表示论 故障注入 代码注入
缓存命中 注入攻击 平稳分布 自动微分 认知计算 微代码 联邦学习 奖励模型 分析树
中间表示 客户端库 状态价值 自动编码 全局最优 动作价值 特征图 分类编码 共识协议
软标签 属性注入 分布外 主模型 分支指令 动态数组 量化误差 梯度爆炸 叶节点 类型推导
即时编译 命令注入 主外键 零样本 距离矩阵 混合专家 普适计算 控制流图 硬件中断 均匀量化
对数几率 支配树 前沿模型 图遍历 列表解析 总算力 辅助损失 伪分布式 算法语言 全局内存
符号表示 软件堆栈 软件栈 知识蒸馏 混合精度 稀疏表示 链地址法 泛化能力 线程束 流式数据
困惑度 梯度累积 异步函数 虚拟节点 容器技术 概率逻辑 指令微调 缓存行 分片链
前馈网络 原子命题 元语法 完成端口 工具调用 投机执行 长上下文 低秩 模型缩放 僵尸进程
线程块 子采样 延迟确认 依存树 状态向量 关联矩阵 基线模型 区间图 信念分布 策略梯度
词表大小 引用透明 安全内核 内存对齐 拒绝采样 内存池 行式存储 划分树 残差连接 跨线程
缓存失效 教师模型 击键记录 硬中断 延迟隐藏 技术堆栈 聚合模型 伪分布 定点运算 指数退避
归纳偏置 联合主键 树状结构 计算卸载 张量表示 整闭包 功能框图 独热编码 概率向量 逻辑框图
学生模型 泛化误差 指令集 编译器 解释器 虚拟机 分布式系统 哈希表 红黑树 平衡树 前缀树
后缀树 并查集 拓扑排序 最短路径 最小生成树 动态规划 贪心算法 回溯算法 分治算法
神经网络 注意力机制 词向量 嵌入向量 损失函数 激活函数 梯度下降 反向传播 正则化
过拟合 欠拟合 交叉验证 特征工程 数据预处理 数据清洗 数据标注 监督学习 无监督学习
半监督学习 迁移学习 强化学习 自监督学习 生成模型 判别模型 大语言模型 预训练 微调
提示工程 向量数据库 知识表示 知识推理 本体论 语义网络 图神经网络 对比解码
""".split()

# 人工审定的中性网络流行语；避开具体人物/地域黑称与政治相关昵称。
CURATED_WEB_SLANG = """
精神小伙 哈基米 牢大 洗具 搞抽象 吸猫 精罗 黑人问号 梨花体 爱老虎油
网路用语 木油 科目四 我伙惊 内牛满面 蛋定 弓虽 小魔仙 索粉 木仓
节操社 知音体
""".split()


def load_lexicon_words(db_path: str) -> dict[str, int]:
    con = sqlite3.connect(db_path)
    words: dict[str, int] = {}
    try:
        tables = [r[0] for r in con.execute(
            "select name from sqlite_master where type='table' and name like 'tbl_%'"
        )]
        for t in tables:
            for v, wt in con.execute(f'select value, weight from "{t}"'):
                words[v] = max(words.get(v, 0), int(wt or 0))
    finally:
        con.close()
    return words


def load_qwen_asset(path: str, han_entries: set[str]) -> dict[str, tuple[int, str]]:
    out: dict[str, tuple[int, str]] = {}
    body = False
    with gzip.open(path, "rt", encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not body:
                if line == "...":
                    body = True
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            word = parts[0]
            if not HAN.match(word):
                continue
            han_entries.add(word)
            if not (2 <= len(word) <= 4):
                continue
            try:
                weight = int(parts[2])
            except ValueError:
                continue
            key = _normalize_key(parts[1])
            if not key or not _valid_key(key, len(word), None):
                continue
            if not _project_pinyin_matches(word, key):
                continue
            prev = out.get(word)
            if prev is None or weight > prev[0]:
                out[word] = (weight, parts[1])
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    lexicon = load_lexicon_words(args.db)
    level1 = set(load_level1("tools/lexicon/level1_3500.tsv").keys())
    cc = OpenCC("t2s")
    all_han = set(lexicon)
    data = {
        name: load_qwen_asset(f"{args.qwen_dir}/{name}.dict.yaml.gz", all_han)
        for name in SRC_NAMES
    }
    # 任何既有/qwen 长词的前后缀都视为标题碎片（乌克→乌克兰、坐月→坐月子）。
    fragment = set()
    for word in all_han:
        if len(word) >= 3:
            for n in range(2, min(4, len(word))):
                fragment.add(word[:n])
                fragment.add(word[-n:])

    def acceptable(word: str) -> bool:
        if word in lexicon:
            return False
        if not HAN.match(word) or not (2 <= len(word) <= 4):
            return False
        if any(ch in BAD_CHARS for ch in word) or word[0] in "在把被将于而":
            return False
        if cc.convert(word) != word:
            return False
        if any(ch not in level1 for ch in word):
            return False
        if any(word.endswith(m) for m in META_SUFFIXES):
            return False
        return True

    rows: dict[str, tuple[int, str, str]] = {}

    def add(word: str, weight: int, pinyin: str, tag: str) -> None:
        old = rows.get(word)
        if old is None or weight > old[0]:
            rows[word] = (weight, pinyin, tag)

    # 1) 人工审定 CS/AI 术语：不受碎片表限制（如“计算图”本身是独立术语）。
    for word in CURATED_CS_AI:
        item = data["cs_ai"].get(word)
        if item and word not in lexicon and HAN.match(word) and 2 <= len(word) <= 4:
            add(word, item[0], item[1], "qwen-curated")

    # 2) 人工审定网络流行语。
    for word in CURATED_WEB_SLANG:
        item = data["web_slang"].get(word)
        if item and acceptable(word):
            add(word, item[0], item[1], "qwen-bulk")

    # 3) 百科/词典至少两个独立来源共现、高权、非碎片词条。
    multi_sources = ("zhwiki", "zhwiktionary", "moegirl")
    for word in set().union(*(set(data[s]) for s in multi_sources)):
        present = [s for s in multi_sources if word in data[s]]
        if len(present) < 2 or not acceptable(word) or word in fragment:
            continue
        best = max((data[s][word] for s in present), key=lambda x: x[0])
        if best[0] < 1000:
            continue
        add(word, best[0], best[1], "qwen-bulk")

    items = sorted(rows.items(), key=lambda kv: (-kv[1][0], kv[0]))
    with open(args.out, "w", encoding="utf-8") as fh:
        fh.write("# rime-qwen-freq v0.4.1 蒸馏补充词表（工具生成，勿手改）\n")
        fh.write("# 来源：https://github.com/mizorewww/rime-qwen-freq （MIT；见 app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt）\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>原始校准权重(1-300000)<TAB>标签（qwen-curated / qwen-bulk）\n")
        fh.write("# qwen-curated=人工审定 CS/AI 术语；qwen-bulk=人工审定流行语 + 三百科至少两源共现且非碎片词条\n")
        for word, (weight, pinyin, tag) in items:
            fh.write(f"{word}\t{pinyin}\t{weight}\t{tag}\n")
    print(f"qwen supplement rows={len(items)} curated={sum(1 for x in rows.values() if x[2]=='qwen-curated')} bulk={sum(1 for x in rows.values() if x[2]=='qwen-bulk')}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
