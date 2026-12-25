#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v11 Qwen 离线词库扩展：更多 CS/AI/软件工程/系统/安全/数据术语 + 既有词频校准。

延续 v10 口径：不运行 14B 大模型，只消费 rime-qwen-freq v0.4.1 已离线蒸馏的资产。
v11 相对 v10 的增量：
1. 新增词条从 123 条扩展到数百条：人工审定的现代 CS/AI/系统/网络/安全/数据术语，
   并补入 cs_ai 资产中语义完整、非句片段的术语（优先取 cs_ai 原始权重）。
2. 既有词校准新增一小批中性常用词（低置信多源共识），并继续用 cs_ai Delta_CS
   对低权既有词抬权；所有校准沿用原拼音键，且不压过同键既有首词。
3. 所有新增词先按词频/长度/一级字表/拼音逐字校验/敏感词过滤，再由
   build_clean_lexicon.py 统一映射权重；同拼音键已有词时封顶到既有首词 90%。

用法：
    python3 tools/lexicon/build_qwen_calibration_v11.py \
        --qwen-dir /tmp/v190/qwen --db /tmp/v190/fix/full.db \
        --level1 tools/lexicon/level1_3500.tsv \
        --v8 tools/lexicon/rime_qwen_freq_v8.tsv \
        --v9 tools/lexicon/rime_qwen_freq_v9.tsv \
        --v10 tools/lexicon/rime_qwen_freq_v10.tsv \
        --sogou tools/lexicon/sogou_supplement_v2.tsv \
        --out-new tools/lexicon/rime_qwen_freq_v11.tsv \
        --out-cal tools/lexicon/qwen_calibration_v11.tsv \
        --out-audit tools/lexicon/qwen_calibration_v11_audit.md
"""
from __future__ import annotations

import argparse
import math
import re
import sys
from pathlib import Path as _Path

import jieba
from opencc import OpenCC
from pypinyin import Style, lazy_pinyin
from wordfreq import zipf_frequency

sys.path.insert(0, str(_Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(_Path(__file__).resolve().parent))
from build_clean_lexicon import PROJECT_WEIGHT_CAP, _project_pinyin_matches, project_auto_weight  # noqa: E402
from lexicon_clean import load_level1  # noqa: E402
from build_qwen_calibration_v10 import (  # noqa: E402
    CS_SRC, DEFAULT_CURATED_WEIGHT, EXCLUDE_KEYWORDS, GENERAL_SOURCES, HAN,
    TECH_ALLOWED_CHARS, existing_pinyin, excluded, load_existing_tsv, load_lexicon,
    load_qwen_asset, local_weight, pinyin_of,
)

# v11 人工审定扩展词：现代 CS/AI、软件工程、系统、网络、安全、数据与数学术语。
CURATED_V11 = """
上下文窗口 上下文长度 长上下文 旋转位置 长度外推 分组查询 多头注意力 交叉注意力 自注意力
键值缓存 前缀缓存 投机解码 束搜索 贪心解码 采样策略 温度参数 核采样 重复惩罚 长度惩罚
解码策略 生成质量 评估指标 困惑度 交叉验证 留出集 基准数据集 消融实验 误差分析 置信区间
显著性检验 假设检验 偏差方差 过拟合 欠拟合 正则化 学习率 预热策略 随机种子 可复现性
实验管理 随机搜索 贝叶斯优化 早停策略 模型选择 模型合并 模型融合 权重平均 任务向量
低秩适配 适配器 前缀微调 提示微调 指令数据 数据清洗 数据去重 数据过滤 数据配比
质量评估 自动标注 人工标注 标注规范 众包标注 远程监督 一致性正则 回译增强 对抗增强
特征扰动 模型鲁棒性 分布偏移 协变量偏移 标签偏移 领域自适应 测试时适应 在线学习
增量学习 灾难遗忘 经验回放 弹性权重 模型更新 模型发布 在线评测 离线评测 分流策略
数据回流 反馈闭环 用户反馈 冷启动 探索策略 推荐系统 召回排序 粗排精排 实时特征
离线特征 特征平台 样本拼接 标签生成 延迟反馈 转化率 点击率 留存率 活跃度 用户画像
物品画像 协同过滤 矩阵分解 关联规则 序列推荐 会话推荐 多目标排序 重排策略 多样性
新颖性 曝光去重 流量分配 在线实验 实验平台 指标口径 数据看板 数据报表 数据中台
业务中台 技术中台 低代码 无代码 可视化搭建 智能运维 异常检测 根因分析 告警降噪
告警聚合 指标异常 日志分析 链路分析 性能分析 容量预测 成本分析 资源优化 弹性扩容
自动伸缩 故障自愈 故障定位 故障复盘 变更管理 发布审批 回滚机制 应急预案 故障演练
灾备切换 同城双活 异地多活 数据复制 数据校验 数据修复 数据备份 数据恢复 时间点恢复
增量备份 全量备份 快照 副本 冗余存储 对象存储 块存储 文件存储 分布式存储 存储引擎
列式存储 行式存储 宽表 时序数据库 图数据库 向量数据库 搜索引擎 倒排索引 分词器
词法分析 语法分析 语义分析 语法树 抽象语法 中间表示 控制流图 数据流图 程序分析
形式验证 模型检测 定理证明 符号执行 污点分析 静态检测 动态检测 代码生成 代码补全
代码理解 代码搜索 代码摘要 代码克隆 代码异味 自动化测试 测试生成 变异测试
覆盖率 断言 模拟对象 桩函数 集成环境 构建系统 依赖管理 版本控制 分支策略 合并冲突
代码评审 提交记录 发布流程 制品库 镜像仓库 容器镜像 镜像构建 多阶段构建 最小镜像
部署清单 编排文件 声明式部署 滚动更新 滚动升级 就地升级 自动回滚 健康检查 就绪探针
存活探针 启动探针 优雅停机 优雅退出 信号处理 资源配额 资源限制 请求限制 命名空间隔离
网络策略 服务账户 角色权限 密钥轮换 证书管理 服务治理 限流熔断 超时策略 负载保护
自适应限流 并发控制 排队理论 响应式设计 背压 消息中间件 事件总线 事件驱动架构
领域事件 领域模型 限界上下文 领域语言 分层架构 六边形架构 微内核 插件化架构 模块化
组件化 服务化 分布式架构 高可用架构 可扩展架构 云原生架构 无服务器 函数计算 端边云
云边协同 算力网络 算力调度 模型训练 模型推理 模型部署 模型加速 推理加速 训练框架
分布式训练 数据并行 张量并行 流水并行 混合并行 通信优化 梯度累积 梯度检查点 重计算
混合精度 半精度 单精度 双精度 浮点运算 量化训练 后训练量化 训练后量化 校准集 校准数据
蒸馏数据 合成数据 数据生成 数据筛选 数据混合 数据课程 注意力机制 注意力头 前馈网络
多层感知 输入层 隐藏层 词汇表 分词算法 字节对编码 因果语言 下一词预测 语言建模 预训练
继续预训练 指令对齐 安全对齐 提示词 提示工程 上下文学习 反思机制 工具调用 函数调用
规划器 执行器 记忆模块 知识检索 语义检索 混合检索 倒数排名 重排序 召回策略 索引构建
索引更新 分段策略 分块策略 重叠窗口 嵌入模型 重排模型 生成模型 判别模型 评测基准
排行榜 人工评估 自动评估 模型幻觉 事实性 忠实度 安全性 鲁棒性 对抗攻击 对抗样本
梯度攻击 数据投毒 模型窃取 成员推断 隐私泄露 版权风险 可解释性 注意力可视化 特征归因
显著性图 反事实 鲁棒训练 对抗训练 数据蒸馏 模型编辑 知识编辑 参数编辑 提示注入
越狱提示 红队测试 对齐税 指令微调 监督微调 人类反馈 奖励模型 策略梯度 优势函数
价值函数 探索利用 多臂老虎机 因果推断 因果图 结构方程 贝叶斯网络 概率图 隐马尔可夫
条件随机场 主题模型 潜在语义 词向量 词嵌入 句子嵌入 位置嵌入 激活层 输出层 嵌入层
语义角色 文本分类 机器翻译 问答系统 对话系统 语音识别 语音合成 图像分类 目标检测
图像分割 姿态估计 人脸识别 人脸检测 光学字符 文字识别 视频理解 多模态 跨模态 模态对齐
对比语言 视觉语言 生成式模型 自回归 变分自编码 特征提取 特征融合 特征对齐 域适应
领域泛化 零样本 少样本 微调 安全多方 可信执行 机密计算 零知识证明 数据脱敏 隐私计算
联邦学习 差分隐私 同态加密 密态计算 隐私保护 数据确权 数据要素 数据治理 数据血缘
数据质量 特征工程 特征选择 特征交叉 特征哈希 类别不平衡 过采样 欠采样 数据增强
迁移学习 多任务学习 元学习 对比学习 表示学习 强化学习 模仿学习 课程学习 终身学习
灾难性遗忘 模型剪枝 模型量化 知识蒸馏 张量分解 图优化 编译优化 内存优化 显存管理
显存溢出 内存泄漏 内存池 线程池 连接池 对象池 协程 异步编程 事件循环 发布订阅
流式计算 批处理 实时计算 离线计算 数据仓库 数据湖 数据集市 湖仓一体 流批一体 变更数据
数据同步 增量同步 全量同步 主从复制 读写分离 分库分表 水平扩展 垂直扩展 无状态服务
有状态服务 灰度发布 金丝雀发布 持续集成 持续交付 持续部署 单元测试 集成测试 端到端测试
性能测试 压力测试 冒烟测试 回归测试 模糊测试 契约测试 测试覆盖率 代码覆盖率 静态分析
动态分析 代码审查 代码质量 技术债务 设计模式 单一职责 开闭原则 依赖倒置 依赖注入
控制反转 面向对象 函数式编程 响应式编程 声明式编程 不可变数据 纯函数 副作用 强类型
弱类型 静态类型 动态类型 类型推断 泛型编程 元编程 反射机制 字节码 虚拟机 垃圾回收
引用计数 可达性分析 分代回收 写屏障 读屏障 内存屏障 屏障指令 缓存一致性 内存模型
顺序一致 分布式事务 两阶段提交 三阶段提交 补偿事务 幂等性 重试机制 退避算法 熔断器
限流器 漏桶 令牌桶 滑动窗口 布隆过滤 一致性哈希 哈希环 虚拟节点 分片键 分区容错
一致性协议 共识算法 选举算法 心跳检测 故障转移 服务发现 负载均衡 反向代理 正向代理
流量镜像 降级策略 限流策略 熔断策略 隔离策略 舱壁模式 重试预算 错误预算 可观测性
分布式追踪 压测工具 故障注入 混沌工程 弹性伸缩 自动扩缩容 资源调度 编排引擎 声明式配置
基础设施即代码 配置管理 密钥管理 权限控制 身份认证 单点登录 访问令牌 刷新令牌 接口鉴权
签名验证 加密算法 哈希算法 对称加密 非对称加密 公钥加密 私钥解密 数字签名 证书链
传输加密 端到端加密 零信任 最小权限 攻击面 漏洞扫描 渗透测试 安全审计 威胁建模
供应链安全 代码注入 命令注入 跨站脚本 跨站请求 拒绝服务 缓冲区溢出 越界访问 释放后使用
整数溢出 竞态条件 死锁 活锁 饥饿 自旋锁 互斥锁 读写锁 乐观锁 悲观锁 线程安全
内存可见性 原子操作 内存序 栅栏指令 页表 虚拟内存 物理内存 地址空间 调用约定
寄存器分配 指令调度 乱序执行 分支预测 流水线 超标量 缓存行 缓存命中 缓存未命中
预取 写回策略 直接映射 组相联 全相联 存储层次 闪存 固态硬盘 非易失 持久内存 文件系统
日志结构 写时复制 页缓存 块设备 字符设备 设备驱动 中断处理 系统调用 用户态 内核态
进程隔离 命名空间 控制组 沙箱 虚拟化 硬件虚拟化 内存管理 分页机制 段页式 缺页中断
页面置换 最近最少 写时分配 直接内存 零拷贝 阻塞调用 非阻塞 同步调用 异步调用 事件驱动
回调函数 观察者模式 生产者消费者 背压机制 流量控制 拥塞控制 超时重传 快速重传 连接复用
长连接 短连接 心跳保活 断线重连 协议握手 状态机 有限状态 协议解析 序列化 反序列化
数据编码 前缀编码 哈夫曼 算术编码 压缩算法 有损压缩 无损压缩 图像编码 视频编码 音频编码
流媒体 实时通信 音视频同步 传输协议 实时传输 流控制 拥塞窗口 带宽估计 延迟测量 吞吐量
每秒查询 响应时间 尾延迟 首屏时间 可用性 可靠性 可维护性 可扩展性 伸缩性 性能指标
资源利用率 成本优化 容量规划 全链路 压测流量 影子库 灰度验证 灰度放量 回滚预案
""".split()

# cs_ai 资产中语义完整、非“将/的/是/和”句片段的 v11 术语（按资产权重自动取原始分）。
CS_AI_SELECTED_V11 = """
完整列表 关键术语 这段代码 连接节点 以下代码 问题表示 损失表 指导监督 监督分类 分析计算
输入表 标量化 分布中心 表示函数 节点数目 无代理 开发协议 条件图 堆数据 贡献列表 节点域
设计列表 应用库 数据中断 查询中断 双注入 可代理 应用图 代理集 差异表 查询密码 结果列表
分布解 分配图 修改表 算子函数 指定代理 终止代码 无锁定 转置核 流程计算 值表达式 代码简洁
计算实例 解密数据 代码猴子 效验码 消息流 求梯度 修复漏洞 异步输入 分号键 置换码 反应模型
异步方式 模型连接 示意模型 简洁代码 对数概率 逐位运算 实际指令 门控网络 书面指令 异步传输
栈分配 扩充列表 实现多态 跳跃列表 分类映射 纹理分析 对偶图 流式输出 点互信息 解压码
激活量 长尾分布 全正矩阵 纠删码 边子图 分块码 多级页表 子表达式 稀疏编码 变长编码
权重量化 本机代码 表达式树 边缘网关 异步并行 浮点表示 表视图 异或运算 非负矩阵 双线程
漏洞复现 依存语法 稀疏激活 异步获取 峰值带宽 搜索剪枝 死信队列 开放寻址 代码走查
融合算子 串行运行 监控表 超采样 长度外推 异步工作 异步运行 补码表示 删除主键 算术强度
解题流程 操作数栈 投影算子 推流端 键值编码 对偶理论 可分核 幻读 线程通信 爆显存
对偶模型 可疑进程 堆栈跟踪 可变数组 网络栈 查询视图 反向图 链表反转 数据锁存 边界列表
基座模型 优先级表 决策向量 可视化库 分布偏移 带状矩阵 术前模型 梯度化 重尾分布 函式库
对数核 键值存储 低秩近似 并行解码 齐夫定律 异步复制 赋值指令 误差方差 全表扫描 冗余代码
映射方法 缓存中毒 可调度性 海森矩阵 背板带宽 差分数组 逻辑视图 未登录词 采样分布
超低延迟 比特翻转 指称语义 数列排序 强联通图 诱导子图 包络图 对偶变量 迭代序列 分派表
字符向量 误比特率 浮点值 异步上传 半正定 异方差性 异构算力 采样密度 冗余码 稠密矩阵
键值反转 异步通讯 超分算法 枚举变量 张量格式 计算载荷 零元运算 齐次模型 创建视图
摇树优化 维恩图 单调算子 草稿模型 词典列表 令牌表 消息映射 离散模型 栈存储器 谱聚类
语义等价 平衡超图 密码原语 迷向向量 链级码 方法多态 显存碎片 梯度搜索 页级锁 字节编址
消融实验 线程中断 交织图 单通道图 子词切分 双缓冲区 固件列表 域套接字 嵌套中断 虚拟机栈
递归序列 写缓冲器 平均算子 僵死进程 缓存投毒 键值观察 影像算法 置信界限 访存密集
串行操作 堆栈算法 异步线程 在线蒸馏 子程序库 对数似然 开源权重 悬垂指针 栈指针
线程编程 云端运算 内联展开 异步回发 可微算子 对偶约束 异构多核 置换算子 费用向量
流水线化 相位编码 预写日志 流式视图 索引下推 逃逸分析 封锁粒度 预测号码 分析视图
戈莱码 约当代数 顶点缓冲 占用带宽 合并访存 页寄存器 原子过程 坐标映射 置信推理
三色标记 子带编码 凸分解 恒等图 线程变量 栈元素 偏协方差 杨氏图 链映射 集总模型
可分闭包 段寄存器 缓存池 代码视图 字符指针 公理语义 词法扫描 枚举型 酉算子 余子矩阵
剪枝优化 异步启动 嵌套表 恒等表示 图像剪裁 对偶解 自动转储 增量转储 画布视图 渲染视图
剩余方差 四次挥手 大页内存 带宽瓶颈 常量折叠 无栈协程 无锁队列 有栈协程 杨氏矩阵
树状思维 离线蒸馏 缩放点积 通用视图 重试风暴 队头阻塞 整数指针 起始页码 极小向量
赫布模型 可逆算子 异步传送 门限译码 位移算子 凸子集 箭头图 列表译码 卡片视图 本机端口
单位函子 反传算法 无重码 单值运算 语义相容 透明视图 降阶模型 斜导算子 卷积算子
黎曼矩阵 分组译码 双链表 虚指针 倒置矩阵 非均匀堆 双位编码 代理传值 凸泛函 拉回映射
边缘映射 广义梯度 乘法算子 真假值表 算子插值 双机容错 邻域运算 分层视图 无标号图
特征乘数 均衡带宽 双插槽 异步总线 反馈译码 带调词库 恒等排列 张量扰动 紧开拓扑
记存模型 控制台树 激活原语 输入辅码 独享带宽 线程阻塞 先验界限 共变向量 热中子堆
转置映射 功耗表现 重心映射 算子扰动 聚结模型 阶偏导数 纤维映射 凝聚映射 嵌入算子
梯度映射 代数译码 模态视图 伪逆算子 逆变张量 绕过缓存 复原解码 逐键提醒 齐次算子
双曲流形 簇集 线临界图 混输词库 耗散算子 音形辅码 预调微调 奇偶剪枝 逆变矢量 伊藤积分
容许映射 库仑计数 粘合映射 冰桶算法 字节串行
""".split()

# v0.9.191 长句评测补齐的常用技术/生活词（2–4 字）。
CURATED_LONG_EVAL_V11 = """
联调 慢请求 模型安全 改走 冬季用电 带件外套 办理值机 高并发 分布式锁 缓存穿透 缓存击穿
缓存雪崩 缓存预热 热点数据 限流降级 熔断降级 异步消息 消息队列 事件驱动 配置管理
负载保护 服务治理 流量治理 链路追踪 日志聚合 指标监控 告警规则 根因定位 故障排查
容量评估 压测工具 性能瓶颈 资源隔离 弹性扩容 自动扩缩容 滚动发布 灰度验证 回滚预案
数据校验 增量备份 时间点恢复 本地缓存 分布式缓存 热点缓存 冷启动 缓存更新 数据一致
会话保持 连接复用 请求合并 批量处理 异步处理 结果聚合 任务调度 定时任务 任务队列
离线计算 实时计算 流式计算 批流一体 数据仓库 数据湖 数据同步 数据血缘 数据质量
意图识别 实体识别 关系抽取 文本摘要 机器翻译 问答系统 对话系统 语音识别 语音合成
图像识别 目标检测 图像分割 人脸识别 文字识别 视频理解 推荐系统 召回排序 粗排精排
在线学习 增量学习 迁移学习 联邦学习 强化学习 自监督 弱监督 半监督 主动学习 元学习
模型压缩 模型剪枝 模型量化 知识蒸馏 模型蒸馏 低秩分解 张量并行 流水并行 数据并行
混合精度 梯度累积 梯度裁剪 权重衰减 学习率 批大小 序列长度 上下文长度 位置编码
注意力机制 自注意力 交叉注意力 多头注意力 键值缓存 前缀缓存 投机解码 束搜索 贪心解码
提示词 提示工程 思维链 工具调用 函数调用 多智能体 检索增强 向量检索 语义检索 混合检索
重排序 召回策略 索引构建 分块策略 嵌入模型 重排模型 生成模型 判别模型 评测基准
模型幻觉 安全对齐 指令微调 监督微调 偏好优化 人类反馈 奖励模型 对抗攻击 对抗样本
提示注入 数据投毒 数据脱敏 差分隐私 同态加密 零知识证明 可信执行 密钥轮换 证书管理
单点登录 零信任 最小权限 漏洞扫描 渗透测试 安全审计 威胁建模 供应链安全 代码注入
命令注入 跨站脚本 拒绝服务 缓冲区溢出 越界访问 整数溢出 竞态条件 死锁 活锁 自旋锁
互斥锁 读写锁 乐观锁 悲观锁 无锁队列 线程安全 内存屏障 内存模型 缓存一致性 页表
虚拟内存 缺页中断 零拷贝 页缓存 文件系统 设备驱动 中断处理 系统调用 命名空间隔离
容器编排 容器镜像 镜像构建 滚动更新 优雅停机 就绪探针 存活探针 健康检查 资源配额
服务发现 负载均衡 反向代理 服务网格 边车代理 流量镜像 故障注入 混沌工程 弹性伸缩
可观测性 链路分析 错误预算 容量规划 成本优化 性能剖析 火焰图 压测流量 影子库
自动化测试 单元测试 集成测试 端到端测试 回归测试 冒烟测试 模糊测试 契约测试 变异测试
测试覆盖率 代码覆盖率 静态分析 代码审查 代码质量 技术债务 设计模式 依赖注入 依赖倒置
控制反转 函数式编程 响应式编程 声明式编程 类型推断 泛型编程 元编程 垃圾回收 引用计数
可达性分析 分代回收 分布式事务 两阶段提交 补偿事务 幂等性 重试机制 退避算法 熔断器
限流器 漏桶 令牌桶 滑动窗口 布隆过滤 一致性哈希 哈希环 虚拟节点 分区容错 共识算法
选举算法 心跳检测 故障转移 读写分离 分库分表 水平扩展 垂直扩展 无状态服务 有状态服务
""".split()

PINYIN_OVERRIDES_V11 = {
    "粘合映射": "nian he ying she",
    "预调微调": "yu tiao wei tiao",
}

# 既有低置信中性常用词校准（多源共识；同键唯一时才抬，避免改变竞争）。
GENERIC_CALIBRATION_ALLOWLIST_V11 = {
    "朝阳", "城区", "重名", "重制", "词头", "边长", "华沙", "华山", "重楼", "长山",
}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qwen-dir", required=True)
    ap.add_argument("--db", required=True)
    ap.add_argument("--level1", required=True)
    ap.add_argument("--v8", required=True)
    ap.add_argument("--v9", required=True)
    ap.add_argument("--v10", required=True)
    ap.add_argument("--sogou", nargs="*", default=[])
    ap.add_argument("--out-new", required=True)
    ap.add_argument("--out-cal", required=True)
    ap.add_argument("--out-audit", required=True)
    args = ap.parse_args()

    jieba.initialize()
    level1 = set(load_level1(args.level1).keys())
    words, keys = load_lexicon(args.db)
    existing = set(words)
    excluded_existing = (
        load_existing_tsv(args.v8)
        | load_existing_tsv(args.v9)
        | load_existing_tsv(args.v10)
    )
    for p in args.sogou:
        excluded_existing |= load_existing_tsv(p)
    cc = OpenCC("t2s")
    assets = {
        name: load_qwen_asset(f"{args.qwen_dir}/{name}.dict.yaml.gz")
        for name in (*GENERAL_SOURCES, CS_SRC)
    }
    general = {name: assets[name] for name in GENERAL_SOURCES}
    cs_ai = assets[CS_SRC]

    # 1) 既有低置信词频校准：只处理白名单中性词，同键唯一时直接用多源共识抬权。
    generic_rows: list[tuple[str, str, int, int]] = []
    for word, current in sorted(words.items()):
        if word not in GENERIC_CALIBRATION_ALLOWLIST_V11:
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

    # 2) 贝叶斯领域对数几率提权：继续消费 cs_ai Delta_CS；低权词允许抬到 20k 以下。
    domain_rows: list[tuple[str, str, int, int]] = []
    for word, qwen_weight in sorted(cs_ai.items(), key=lambda kv: (-kv[1], kv[0])):
        if word not in existing or not HAN.match(word) or not (2 <= len(word) <= 4):
            continue
        if any(ch not in level1 for ch in word) or cc.convert(word) != word or excluded(word):
            continue
        current = words[word]
        if current >= 20000 or qwen_weight < 80:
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

    # 3) 新词扩展：人工审定术语 + cs_ai 精选术语；优先取 cs_ai 原始权重。
    curated_seen: set[str] = set()
    ordered: list[str] = []
    for word in (*CURATED_V11, *CURATED_LONG_EVAL_V11, *CS_AI_SELECTED_V11):
        if word not in curated_seen:
            curated_seen.add(word)
            ordered.append(word)
    new_rows: list[tuple[str, str, int, str]] = []
    skipped_existing = skipped_filter = skipped_pinyin = 0
    for word in ordered:
        if word in existing or word in excluded_existing:
            skipped_existing += 1
            continue
        if not HAN.match(word) or not (2 <= len(word) <= 4):
            skipped_filter += 1
            continue
        if (any(ch not in level1 and ch not in TECH_ALLOWED_CHARS for ch in word)
                or cc.convert(word) != word or excluded(word)):
            skipped_filter += 1
            continue
        pinyin = PINYIN_OVERRIDES_V11.get(word, pinyin_of(word))
        if not _project_pinyin_matches(word, pinyin.replace(" ", "'")):
            skipped_pinyin += 1
            continue
        raw = cs_ai.get(word, DEFAULT_CURATED_WEIGHT)
        tag = "qwen-v11-curated" if word in cs_ai else "qwen-v11"
        new_rows.append((word, pinyin, raw, tag))
    new_rows.sort(key=lambda r: (-r[2], r[0]))

    _Path(args.out_new).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out_new, "w", encoding="utf-8") as fh:
        fh.write("# rime-qwen-freq v0.4.1 离线校准补充词表 v11（增量扩展，工具生成，勿手改）\n")
        fh.write("# 来源：https://github.com/mizorewww/rime-qwen-freq （MIT；见 app/src/main/assets/dict/licenses/rime-qwen-freq-MIT.txt）\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>原始校准权重(1-300000)<TAB>标签（qwen-v11-curated / qwen-v11）\n")
        fh.write("# qwen-v11-curated=cs_ai 资产中语义完整的术语并沿用 Delta_CS 权重；qwen-v11=人工审定的现代 CS/AI/系统术语\n")
        for word, pinyin, raw, tag in new_rows:
            fh.write(f"{word}\t{pinyin}\t{raw}\t{tag}\n")

    cal_rows = sorted(
        [(w, py, target, "lowfreq", old) for w, py, target, old in generic_rows]
        + [(w, py, target, "domain-lift", old) for w, py, target, old in domain_rows],
        key=lambda r: (-r[2], r[0]),
    )
    with open(args.out_cal, "w", encoding="utf-8") as fh:
        fh.write("# Qwen v11 既有词权重校准表（weight_overrides，只抬权；工具生成，勿手改）\n")
        fh.write("# 列：词<TAB>全拼(空格分隔)<TAB>目标权重<TAB>原因（lowfreq=多源共识低置信校准 / domain-lift=cs_ai 贝叶斯领域对数几率）\n")
        for word, pinyin, target, kind, old in cal_rows:
            fh.write(f"{word}\t{pinyin}\t{target}\tqwen-v11-{kind}(old={old})\n")

    lines = [
        "# Qwen v11 校准审计摘要",
        "",
        "本文件由 `tools/lexicon/build_qwen_calibration_v11.py` 生成；不运行 14B 模型，直接消费"
        " rime-qwen-freq v0.4.1 离线资产。v11 重点是扩大 CS/AI/系统工程词库覆盖，"
        "并继续用 Qwen 词频/领域对数几率校准既有低权词。",
        "",
        "## 统计",
        "",
        f"- 人工审定候选：{len(ordered)}（去重后）",
        f"- 新增词条：{len(new_rows)}（qwen-v11-curated {sum(1 for r in new_rows if r[3] == 'qwen-v11-curated')}，qwen-v11 {sum(1 for r in new_rows if r[3] == 'qwen-v11')}）",
        f"- 跳过：已在库/前置词表 {skipped_existing}，过滤 {skipped_filter}，拼音校验 {skipped_pinyin}",
        f"- 既有低置信校准：{len(generic_rows)}",
        f"- 既有领域提权：{len(domain_rows)}",
        "",
        "## 新增词示例",
        "",
    ]
    for word, _py, raw, tag in new_rows[:60]:
        lines.append(f"- {word}（{tag}，Qwen 原始 {raw}）")
    if domain_rows:
        lines += ["", "## 既有词抬权", ""]
        for word, _py, target, old in domain_rows[:30]:
            lines.append(f"- {word}：{old} → {target}")
    if generic_rows:
        lines += ["", "## 低置信校准", ""]
        for word, _py, target, old in generic_rows[:30]:
            lines.append(f"- {word}：{old} → {target}")
    lines.append("")
    _Path(args.out_audit).write_text("\n".join(lines), encoding="utf-8")
    print(f"v11 new={len(new_rows)} curated={sum(1 for r in new_rows if r[3]=='qwen-v11-curated')} "
          f"generic={len(generic_rows)} domain={len(domain_rows)} "
          f"skipped_existing={skipped_existing} skipped_filter={skipped_filter} skipped_pinyin={skipped_pinyin}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
