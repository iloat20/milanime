# 米兰键盘（milanime）真实失败案例评测报告

口径：产品层真实路径（CandidateFilter → CandidateRanker → CandidateSources.enforceQuota → PinyinCorrection probe 合并），全新安装无历史/无隐藏词/无本地联想，候选上限 40；联想数量为常用词首次上屏后引擎返回的候选数。

## 指标总览（产品路径）

| 指标 | 命中/样本 | 结果 | 达标线 | 判定 |
|---|---:|---:|---:|---|
| 准确率（全拼/长句） Top1 | 14/14 | 100.0% | ≥90% | 达标 |
| 准确率（全拼/长句） Top5 | 14/14 | 100.0% | ≥95% | 达标 |
| 简拼命中率（含混合简拼） Top5 | 19/19 | 100.0% | ≥95% | 达标 |
| 简拼命中率（含混合简拼） Top1 | 19/19 | 100.0% | ≥80% | 达标 |
| 纠错命中率（产品路径） Top1 | 13/13 | 100.0% | ≥90% | 达标 |
| 纠错命中率（产品路径） Top5 | 13/13 | 100.0% | ≥95% | 达标 |
| 联想平均数量 | 17 个种子 | 30.1 | ≥25 | 达标 |
| 联想最少数量 | 17 个种子 | 17 | ≥15 | 达标 |
| 联想种子有效上屏 | 17/17 | 100.0% | 100% | 达标 |

## 分类明细

| 类别 | 样本数 | Top1 命中 | Top1% | Top5 命中 | Top5% |
|---|---:|---:|---:|---:|---:|
| 准确率（全拼/长句） | 14 | 14 | 100.0% | 14 | 100.0% |
| 简拼命中率（含混合简拼） | 19 | 19 | 100.0% | 19 | 100.0% |
| 纠错命中率（产品路径） | 13 | 13 | 100.0% | 13 | 100.0% |

## 产品层相对引擎快照变化的样例（8）

- correction ｜ shijiee ｜ expected=世界 ｜ raw=[世界额, 四姐, 四届, 四节, 四街] ｜ prod=[世界, 时节, 世界额, 四姐, 四届]
- correction ｜ wanshanghaoo ｜ expected=晚上好 ｜ raw=[晚上好哦, 腕上好哦, 玩赏好哦, 挽上好哦, 玩上好哦] ｜ prod=[晚上好, 腕上好, 晚上好哦, 腕上好哦, 玩赏好哦]
- correction ｜ jintiantianqizhenhaoo ｜ expected=今天天气真好 ｜ raw=[今天天气真好哦, 今天天启真好哦, 今天天齐真好哦, 今天田七真好哦, 今天天琪真好哦] ｜ prod=[今天天气真好, 今天天启真好, 今天天气真好哦, 今天天启真好哦, 今天天齐真好哦]
- correction ｜ zhongguoo ｜ expected=中国 ｜ raw=[中国哦, 中国, 种过, 种果, 中果] ｜ prod=[中国, 种过, 中国哦, 种果, 中果]
- correction ｜ zhonggou ｜ expected=中国 ｜ raw=[中冓, 中够, 准购证, 中, 种] ｜ prod=[中国, 种过, 中冓, 中够, 准购证]
- correction ｜ nihoa ｜ expected=你好 ｜ raw=[李鸿章, 力宏, 李鸿忠, 李厚霖, 李后主] ｜ prod=[你好, 妳好, 李鸿章, 力宏, 李鸿忠]
- correction ｜ nihaoo ｜ expected=你好 ｜ raw=[你好哦, 利好, 立好, 理好, 藜蒿] ｜ prod=[你好, 妳好, 你好哦, 利好, 立好]
- correction ｜ xiexiee ｜ expected=谢谢 ｜ raw=[谢谢额, 谢谢, 写写, 歇歇, 写些] ｜ prod=[谢谢, 写写, 谢谢额, 歇歇, 写些]

## Top5 未命中明细（0）

无

## 联想数量明细

| 输入 | 上屏词 | 实际提交 | 联想数 | prediction 标记 |
|---|---|---|---:|---|
| duibuqi | 对不起 | 对不起 | 21 | true |
| meiguanxi | 没关系 | 没关系 | 17 | true |
| gongxi | 恭喜 | 恭喜 | 17 | true |
| zaoshang | 早上 | 早上 | 17 | true |
| qichuang | 起床 | 起床 | 21 | true |
| shunli | 顺利 | 顺利 | 23 | true |
| qingwen | 请问 | 请问 | 24 | true |
| zhufu | 祝福 | 祝福 | 24 | true |
| wanshang | 晚上 | 晚上 | 36 | true |
| shuijiao | 睡觉 | 睡觉 | 34 | true |
| haode | 好的 | 好的 | 38 | true |
| chifan | 吃饭 | 吃饭 | 40 | true |
| suoyi | 所以 | 所以 | 40 | true |
| wo | 我 | 我 | 40 | true |
| jintian | 今天 | 今天 | 40 | true |
| gongzuo | 工作 | 工作 | 40 | true |
| zhongguo | 中国 | 中国 | 40 | true |

> 评测集来源：用户真实反馈 + 历史评测失败样例 + 防回归守卫；不含真实用户隐私数据。
