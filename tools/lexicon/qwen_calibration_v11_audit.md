# Qwen v11 校准审计摘要

本文件由 `tools/lexicon/build_qwen_calibration_v11.py` 生成；不运行 14B 模型，直接消费 rime-qwen-freq v0.4.1 离线资产。v11 重点是扩大 CS/AI/系统工程词库覆盖，并继续用 Qwen 词频/领域对数几率校准既有低权词。

## 统计

- 人工审定候选：1242（去重后）
- 新增词条：763（qwen-v11-curated 405，qwen-v11 358）
- 跳过：已在库/前置词表 411，过滤 68，拼音校验 0
- 既有低置信校准：1
- 既有领域提权：1

## 新增词示例

- 完整列表（qwen-v11-curated，Qwen 原始 9215）
- 业务中台（qwen-v11，Qwen 原始 4000）
- 事件总线（qwen-v11，Qwen 原始 4000）
- 云边协同（qwen-v11，Qwen 原始 4000）
- 人工评估（qwen-v11，Qwen 原始 4000）
- 人类反馈（qwen-v11，Qwen 原始 4000）
- 代码克隆（qwen-v11，Qwen 原始 4000）
- 代码异味（qwen-v11，Qwen 原始 4000）
- 代码搜索（qwen-v11，Qwen 原始 4000）
- 代码摘要（qwen-v11，Qwen 原始 4000）
- 代码理解（qwen-v11，Qwen 原始 4000）
- 任务向量（qwen-v11，Qwen 原始 4000）
- 众包标注（qwen-v11，Qwen 原始 4000）
- 优雅停机（qwen-v11，Qwen 原始 4000）
- 优雅退出（qwen-v11，Qwen 原始 4000）
- 会话保持（qwen-v11，Qwen 原始 4000）
- 会话推荐（qwen-v11，Qwen 原始 4000）
- 传输加密（qwen-v11，Qwen 原始 4000）
- 位置嵌入（qwen-v11，Qwen 原始 4000）
- 低秩适配（qwen-v11，Qwen 原始 4000）
- 依赖倒置（qwen-v11，Qwen 原始 4000）
- 倒数排名（qwen-v11，Qwen 原始 4000）
- 偏差方差（qwen-v11，Qwen 原始 4000）
- 光学字符（qwen-v11，Qwen 原始 4000）
- 全相联（qwen-v11，Qwen 原始 4000）
- 全量同步（qwen-v11，Qwen 原始 4000）
- 全量备份（qwen-v11，Qwen 原始 4000）
- 全链路（qwen-v11，Qwen 原始 4000）
- 冗余存储（qwen-v11，Qwen 原始 4000）
- 写回策略（qwen-v11，Qwen 原始 4000）
- 写时分配（qwen-v11，Qwen 原始 4000）
- 冬季用电（qwen-v11，Qwen 原始 4000）
- 函数计算（qwen-v11，Qwen 原始 4000）
- 分区容错（qwen-v11，Qwen 原始 4000）
- 分块策略（qwen-v11，Qwen 原始 4000）
- 分层架构（qwen-v11，Qwen 原始 4000）
- 分支策略（qwen-v11，Qwen 原始 4000）
- 分段策略（qwen-v11，Qwen 原始 4000）
- 分流策略（qwen-v11，Qwen 原始 4000）
- 分片键（qwen-v11，Qwen 原始 4000）
- 分词算法（qwen-v11，Qwen 原始 4000）
- 制品库（qwen-v11，Qwen 原始 4000）
- 刷新令牌（qwen-v11，Qwen 原始 4000）
- 前缀微调（qwen-v11，Qwen 原始 4000）
- 前缀编码（qwen-v11，Qwen 原始 4000）
- 办理值机（qwen-v11，Qwen 原始 4000）
- 动态检测（qwen-v11，Qwen 原始 4000）
- 半监督（qwen-v11，Qwen 原始 4000）
- 协议握手（qwen-v11，Qwen 原始 4000）
- 压测工具（qwen-v11，Qwen 原始 4000）
- 压测流量（qwen-v11，Qwen 原始 4000）
- 参数编辑（qwen-v11，Qwen 原始 4000）
- 反事实（qwen-v11，Qwen 原始 4000）
- 反思机制（qwen-v11，Qwen 原始 4000）
- 反馈闭环（qwen-v11，Qwen 原始 4000）
- 发布审批（qwen-v11，Qwen 原始 4000）
- 发布流程（qwen-v11，Qwen 原始 4000）
- 变异测试（qwen-v11，Qwen 原始 4000）
- 变更数据（qwen-v11，Qwen 原始 4000）
- 变更管理（qwen-v11，Qwen 原始 4000）

## 既有词抬权

- 量化：10786 → 56508

## 低置信校准

- 重楼：270 → 1606
