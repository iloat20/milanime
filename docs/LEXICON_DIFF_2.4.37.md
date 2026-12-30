# 词库 diff 评测报告

- 旧库：`oldfull.db`（415,077 条）
- 新库：`msime-pinyin.full.db.gz`（415,126 条）
- 净变化：+49 条；新增 49，删除 0，权重变化 88
- 同键 Top1 变更：4 / 346,637 keys（0.0012%）
- 高权重 Top1 被更重候选改写（旧 Top1 权重 ≥200）：2
- 降权 >50% 词条（已排除白霜热词重标定）：5
- 门禁结果：**PASS**

## 高权重 Top1 变更（旧 Top1 权重 ≥200）

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| lei'ji | 累计 (5137) | 累积 (8000) |
| xian'cun | 现存 (1902) | 显存 (6000) |

## 新增词条（按权重前 40）

| 键 | 词 | 权重 |
|---|---|---:|
| fen'bu'shi'zhui'zong | 分布式追踪 | 14000 |
| an'jian'tong'dao | 安检通道 | 10000 |
| jing'dian'men'piao | 景点门票 | 10000 |
| ze'shi'feng'xian | 择时风险 | 10000 |
| ke'hu'cheng'gong | 客户成功 | 149 |
| fa'bu'chuang'kou | 发布窗口 | 102 |
| suo'jing'zheng | 锁竞争 | 102 |
| ping'shen'yi'jian | 评审意见 | 96 |
| he'tong'shen'pi | 合同审批 | 93 |
| xing'cheng'bian'geng | 行程变更 | 80 |
| shang'xian'qing'dan | 上线清单 | 78 |
| ti'jian'bao'gao | 体检报告 | 59 |
| jiu'dian'ru'zhu | 酒店入住 | 58 |
| shui'wu'shen'bao | 税务申报 | 58 |
| an'shi'xiu'xi | 按时休息 | 57 |
| jiao'fu'yan'shou | 交付验收 | 56 |
| ku'cun'zhou'zhuan | 库存周转 | 55 |
| xue'ya'jian'ce | 血压监测 | 55 |
| liang'hua'tui'li | 量化推理 | 52 |
| cun'liang'shu'ju | 存量数据 | 51 |
| fa'piao'bao'xiao | 发票报销 | 51 |
| ting'che'jiao'fei | 停车缴费 | 51 |
| yong'hu'liu'cun | 用户留存 | 51 |
| shi'liang'yun'dong | 适量运动 | 50 |
| xiang'mu'pai'qi | 项目排期 | 50 |
| hui'gun'fang'an | 回滚方案 | 49 |
| man'bing'guan'li | 慢病管理 | 49 |
| xin'li'shu'dao | 心理疏导 | 49 |
| xue'tang'kong'zhi | 血糖控制 | 49 |
| die'dai'ji'hua | 迭代计划 | 48 |
| fu'pan'zong'jie | 复盘总结 | 48 |
| yong'yan'wei'sheng | 用眼卫生 | 48 |
| zuo'xi'gui'lv | 作息规律 | 48 |
| gao'su'shou'fei'zhan | 高速收费站 | 47 |
| he'gui'shen'cha | 合规审查 | 47 |
| kuai'zhao'bei'fen | 快照备份 | 47 |
| shi'yong'shi'li | 使用示例 | 47 |
| tui'gai'qian | 退改签 | 47 |
| quan'xian'jiao'yan | 权限校验 | 46 |
| wei'fu'wu'jia'gou | 微服务架构 | 46 |

## 删除词条（按旧权重前 40）

无

## 权重变化（绝对变化前 40）

| 键 | 词 | 旧权重 | 新权重 | 变化 |
|---|---|---:|---:|---:|
| xian'shang'wen'ti | 线上问题 | 25811 | 121 | -25690 |
| sui'shen'xing'li | 随身行李 | 17228 | 47 | -17181 |
| jing'li'lv | 净利率 | 16611 | 221 | -16390 |
| hui'yi'ji'yao | 会议纪要 | 15421 | 220 | -15201 |
| jian'zhi'huan'cun | 键值缓存 | 120 | 14000 | +13880 |
| fang'han'bao'nuan | 防寒保暖 | 25 | 12000 | +11975 |
| zheng'xin'bao'gao | 征信报告 | 105 | 12000 | +11895 |
| jian'zhi | 键值 | 452 | 12000 | +11548 |
| yu'yue'gua'hao | 预约挂号 | 10629 | 48 | -10581 |
| ti'du'lei'ji | 梯度累积 | 427 | 10000 | +9573 |
| chong'pai'xu | 重排序 | 110 | 8000 | +7890 |
| zhui'zong | 追踪 | 3320 | 9000 | +5680 |
| mei'ge | 每隔 | 1648 | 7000 | +5352 |
| xian'cun | 显存 | 708 | 6000 | +5292 |
| an'jian | 安检 | 709 | 6000 | +5291 |
| lei'ji | 累积 | 3026 | 8000 | +4974 |
| bao'nuan | 保暖 | 1480 | 6000 | +4520 |
| fang'han | 防寒 | 138 | 4500 | +4362 |
| ti'du | 梯度 | 1973 | 6000 | +4027 |
| zheng'xin | 征信 | 985 | 5000 | +4015 |
| man'qing'qiu | 慢请求 | 2000 | 6000 | +4000 |
| jing'dian | 景点 | 4274 | 8000 | +3726 |
| ze'shi | 择时 | 1282 | 4500 | +3218 |
| lian'tiao | 联调 | 3000 | 6000 | +3000 |
| shi'li | 示例 | 3296 | 6000 | +2704 |
| bu'shu | 部署 | 3905 | 6000 | +2095 |
| zhuan'hua'lv | 转化率 | 3756 | 2573 | -1183 |
| feng'kong | 风控 | 3365 | 2202 | -1163 |
| you'xian'ji | 优先级 | 2579 | 1540 | -1039 |
| ji'qun | 集群 | 1772 | 1291 | -481 |
| zhun'que'lv | 准确率 | 1299 | 1122 | -177 |
| li'cheng'bei | 里程碑 | 1383 | 1216 | -167 |
| zhi'shi'ku | 知识库 | 1129 | 970 | -159 |
| fu'gou'lv | 复购率 | 414 | 287 | -127 |
| ji'shu'fang'an | 技术方案 | 1028 | 903 | -125 |
| hu'wai'huo'dong | 户外活动 | 569 | 447 | -122 |
| pei'zhi'wen'jian | 配置文件 | 778 | 661 | -117 |
| guo'min'yuan | 过敏原 | 621 | 506 | -115 |
| kang'fu'xun'lian | 康复训练 | 559 | 444 | -115 |
| shui'mian'zhi'liang | 睡眠质量 | 669 | 555 | -114 |

## 同键 Top1 变更（前 40）

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| dai'ma'shi'li | 代码示例 (80) | 代码实例 (72) |
| ji'qun | 集群 (1772) | 肌群 (1630) |
| lei'ji | 累计 (5137) | 累积 (8000) |
| xian'cun | 现存 (1902) | 显存 (6000) |
