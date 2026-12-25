#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 rime-qwen-freq v0.4.1 继续扩展高置信补充词表（v9，增量）。

在 v8（294 条）基础上继续扩充：
1. 人工审定 CS/AI 术语扩展集（cs_ai 桶，qwen-curated）；
2. 三百科（zhwiki / zhwiktionary / moegirl）至少两个独立来源共现、原始权重 >=300、
   非碎片、纯汉字 2–4 字、一级字表词条（qwen-bulk）；
3. 少量人工审定中性网络流行语（web_slang，qwen-bulk）。

不整包导入；只输出当前词库缺失且不在 v8 表中的词条。权重保留 qwen 原始校准值，
由 build_clean_lexicon.py 统一做 log-log 尺度映射、zipf 封顶与同键首词保护。

用法：
    python3 tools/lexicon/build_qwen_supplement_v9.py \
        --qwen-dir /tmp/qwen_assets --db /tmp/full_188.db \
        --v8 tools/lexicon/rime_qwen_freq_v8.tsv \
        --out tools/lexicon/rime_qwen_freq_v9.tsv
"""
from __future__ import annotations

import argparse
import gzip
import re
import sqlite3
import sys as _sys
from pathlib import Path as _Path

import jieba
from opencc import OpenCC
from wordfreq import zipf_frequency

_sys.path.insert(0, str(_Path(__file__).resolve().parent.parent))
from build_clean_lexicon import _normalize_key, _project_pinyin_matches, _valid_key  # noqa: E402
from lexicon_clean import load_level1  # noqa: E402

HAN = re.compile(r"^[\u4e00-\u9fff]+$")
BAD_CHARS = set("的了着过吗呢吧啊呀哦嘛矣焉哉乎之")
META_SUFFIXES = ("用户页", "讨论页", "分类", "模板", "条目", "消歧义", "维基", "列表")
SRC_NAMES = ("zhwiki", "zhwiktionary", "moegirl", "web_slang", "cs_ai")

# 通用内容过滤：排除政务、历史运动、宗教、军事与成人/暴力主题，保持词库中性。
EXCLUDE_KEYWORDS = (
    "党", "政府", "人大", "政协", "主席", "总理", "书记", "革命", "运动",
    "宗教", "基督", "天主", "佛", "战争", "军事", "军队", "民族", "独立",
    "解放", "殖民", "帝国", "恐怖", "暴力", "色情", "性交", "性爱", "赌", "毒",
    "枪", "自杀", "裸", "淫",
)

# 明确剔除的碎片/误写/博彩词。
EXCLUDE_WORDS = {"北京赛车", "中功", "心里学", "同意词", "名族", "俄罗斯套", "可结合"}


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



CURATED_WEB_SLANG_V2 = """
车万 主理人 山寨文化 拉影 四老外 太空易 东北币 考瑞亚
""".split()

CURATED_CS_AI_V2 = """
图数据 数据计算 计算设备 先进计算 理论计算 控制流程 数据池 任务流 任务模型 功能图
链接库 监督分类 图分析 数据列 计算分析 节点连接 查询任务 用户流量 源节点 性能特征
查询码 形式模型 显示内存 主进程 性能表 选择算法 搜索图 流分析 列表法 服务模型
排序树 协议层 计算密集 异常中断 元计算 周期图 学习算法 服务中断 条件指令 终止节点
源计算机 重计算 智慧计算 先进算法 开发库 始节点 计算平台 查询点 域特征 流传输
面积图 特征组合 智能模型 计算对象 储备池 水平触发 关键组件 电子计算 概率图 堆分配
特征量 主内存 计算装置 有限表示 优化流程 协作图 转移表 束搜索 伙伴算法 获取锁
预测表 异常概率 固定模型 规则表 核心架构 终止进程 快表 对象图 共识节点 智能查询
定向图 接入节点 读指令 协议套 进程退出 智能图像 堆文件 构建树 计算存储 代码签名
移动代码 定点计算 边缘触发 收益图 特征集 连续计算 空指令 计算层 有根图 策略模型
计算负荷 知识计算 代码重用 强化监督 特征库 响应延迟 故障模型 函数序列 堆优化
代码包 真子图 集体模型 顺序图 跨进程 位序列 双解码 建图 公共库
初始模型 激活扩散 问题表征 训练图像 正向代理 数据带宽 置换表示 负荷分布 激活器
合并计算 延迟参数 语句表 运算数 算法库 读屏障 固定编码 可表达性 诱导表示 权矩阵
反查表 谱表示 共识层 进程通讯 终止序列 复合指令 动作库 运算结果 通用图 仿真计算
转移图 扩充列表 分布器 跳跃列表 指定端口 边缘运算 控制序列 超分辨 激活量化
压力模型 可达图 可缓存 超分 包协议 故障特征 偏回归 边界像素 接口库 交互计算
非代理 函数表示 流量清洗 混合分布 运算力 雾计算 用图表示 指令流 绝对编码 条纹码
提前编译 比特深度 积分图 模型改进 序列识别 块内存 冲突表 分桶 复合运算 分布负载
留出集 图像变换 模型幻觉 参照图 主文件表 文件指针 预缓存 伪共享 音形码 编译类型
屏蔽码 饱和模型 算法化 边界模型 算法实验 运算对象 可表示性 条带图 带宽限制 迷宫算法
保留内存 诱导特征 红外图像 离线算法 原子公式 辛算法 状态图表 检验图 序列估计
信号流图 解码率 算法列表 激活中心 副本数 覆盖索引 变换编码 双缓冲 词法范围 实闭包
剩余内存 解密算法 温度系数 命名表 弹性模型 源编码 容量分布 数据集名 失效节点
零缓存 转义序列 均衡树 进程链 算法论 无缓存 初始分布 运输算法 频率图 早停法
存储图 近似表示 缓存中毒 存储栈 模糊图 机内码 双重图像 运算元素 开源库 编译码
对偶表示 心跳检测 响应表 福特算法 词元化 无中断 提取编码 编译指示 区分图 推理图
编译期 代数规划 算法式 重组协议 算法实体 延迟转移 序列并行 带宽需求 命令库
指向指针 图像标记 算法层 标记清除 按键中断 带宽要求 运算特征 标号图 尾延迟
存储桶 外推能力 有色树 容器实例 出口带宽 轨迹图 词典列表 交错树 延迟修复 原子变量
函数代数 关联表 标记图 导入证书 爆内存 嵌入代码 父容器 零延迟 编码提示 接续图
图形性能 带宽控制 内存序 运算元 密钥流 最小割 量化间隔 延迟率 侦测码 特征点法
概率误差 双内核 分组协议 概率化 术语库 容许分布 命题代数 工作窃取 代数化 重复惩罚
精确中断 源端口 复合代数 专家路由 锁步 矩阵变量 张量核心 推测解码 步序列 集合通信
通信掩盖 混合检索 懒标记 图像翻转 原子组件 写屏障 借用检查 专家并行 制表键
近似积分 纹理梯度 制表位 彩虹图 单点分布 可约表示 云算力 立方图 暗池 原子锁
凸规划 凸组合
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



def load_existing_words(path: str) -> set[str]:
    out: set[str] = set()
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            if not line.strip() or line.startswith("#"):
                continue
            out.add(line.split("\t", 1)[0].strip())
    return out


def has_excluded(word: str) -> bool:
    return any(k in word for k in EXCLUDE_KEYWORDS)



def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--v8", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    jieba.initialize()
    lexicon = load_lexicon_words(args.db)
    existing_v8 = load_existing_words(args.v8)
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
            for n in range(2, min(5, len(word))):
                fragment.add(word[:n])
                fragment.add(word[-n:])

    def acceptable(word: str) -> bool:
        if word in lexicon or word in existing_v8:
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
        return not has_excluded(word) and word not in EXCLUDE_WORDS

    rows: dict[str, tuple[int, str, str]] = {}

    def add(word: str, weight: int, pinyin: str, tag: str) -> None:
        old = rows.get(word)
        if old is None or weight > old[0]:
            rows[word] = (weight, pinyin, tag)

    # 1) 人工审定 CS/AI 术语：不受碎片表限制。
    for word in CURATED_CS_AI_V2:
        item = data["cs_ai"].get(word)
        if item and acceptable(word):
            add(word, item[0], item[1], "qwen-curated")

    # 2) 人工审定中性网络流行语。
    for word in CURATED_WEB_SLANG_V2:
        item = data["web_slang"].get(word)
        if item and acceptable(word):
            add(word, item[0], item[1], "qwen-bulk")

    # 3) 三百科至少两个独立来源共现、原始权重 >=300、非碎片。
    multi_sources = ("zhwiki", "zhwiktionary", "moegirl")
    for word in set().union(*(set(data[s]) for s in multi_sources)):
        present = [s for s in multi_sources if word in data[s]]
        if len(present) < 2 or not acceptable(word) or word in fragment:
            continue
        best = max((data[s][word] for s in present), key=lambda x: x[0])
        if best[0] < 300:
            continue
        add(word, best[0], best[1], "qwen-bulk")

    items = sorted(rows.items(), key=lambda kv: (-kv[1][0], kv[0]))
    with open(args.out, "w", encoding="utf-8") as fh:
        fh.write("# rime-qwen-freq v0.4.1 蒸馏补充词表 v9（增量扩展，工具生成，勿手改）\n")
        fh.write("# 来源：https://github.com/mizorewww/rime-qwen-freq （MIT；见 app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt）\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>原始校准权重(1-300000)<TAB>标签（qwen-curated / qwen-bulk）\n")
        fh.write("# qwen-curated=人工审定 CS/AI 术语扩展集；qwen-bulk=三百科两源共现(>=300) + 中性网络流行语\n")
        for word, (weight, pinyin, tag) in items:
            fh.write(f"{word}\t{pinyin}\t{weight}\t{tag}\n")
    print(f"qwen v9 rows={len(items)} curated={sum(1 for x in rows.values() if x[2]=='qwen-curated')} bulk={sum(1 for x in rows.values() if x[2]=='qwen-bulk')}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
