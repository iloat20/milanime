# 米兰键盘（milanime）真实失败案例评测报告

口径：产品层真实路径（CandidateFilter → CandidateRanker → CandidateSources.enforceQuota → PinyinCorrection probe 合并），全新安装无历史/无隐藏词/无本地联想，候选上限 40；联想数量为常用词首次上屏后引擎返回的候选数。

## 指标总览（产品路径）

| 指标 | 命中/样本 | 结果 | 达标线 | 判定 |
|---|---:|---:|---:|---|
| 准确率（全拼/长句） Top1 | 8/14 | 57.1% | ≥90% | 未达标 |
| 准确率（全拼/长句） Top5 | 12/14 | 85.7% | ≥95% | 未达标 |
| 简拼命中率（含混合简拼） Top5 | 15/19 | 78.9% | ≥95% | 未达标 |
| 简拼命中率（含混合简拼） Top1 | 9/19 | 47.4% | ≥80% | 未达标 |
| 纠错命中率（产品路径） Top1 | 6/13 | 46.2% | ≥90% | 未达标 |
| 纠错命中率（产品路径） Top5 | 8/13 | 61.5% | ≥95% | 未达标 |
| 联想平均数量 | 17 个种子 | 22.1 | ≥25 | 未达标 |
| 联想最少数量 | 17 个种子 | 6 | ≥15 | 未达标 |
| 联想种子有效上屏 | 17/17 | 100.0% | 100% | 达标 |

## 分类明细

| 类别 | 样本数 | Top1 命中 | Top1% | Top5 命中 | Top5% |
|---|---:|---:|---:|---:|---:|
| 准确率（全拼/长句） | 14 | 8 | 57.1% | 12 | 85.7% |
| 简拼命中率（含混合简拼） | 19 | 9 | 47.4% | 15 | 78.9% |
| 纠错命中率（产品路径） | 13 | 6 | 46.2% | 8 | 61.5% |

## 产品层相对引擎快照变化的样例（1）

- correction ｜ zhonggou ｜ expected=中国 ｜ raw=[中冓, 中够, 准购证, 中, 种] ｜ prod=[中国, 种过, 中冓, 中够, 准购证]

## Top5 未命中明细（11）

- accuracy ｜ qingbangwokaiyixiachuang ｜ expected=请帮我开一下窗 ｜ prod_top5=[请帮我开议下床, 请帮我凯伊下床, 请帮我开一下床, 青帮我开一下床, 请帮我开议瞎闯] ｜ note=基线失败：Top1=请帮我开议下床，正确词不在 Top40
- accuracy ｜ womenxuyaoyigegengqingxidejiejuefangan ｜ expected=我们需要一个更清晰的解决方案 ｜ prod_top5=[我们需要一个更清晰的解决反感, 我们需要一个更轻戏的解决反感, 我们需要一个更轻洗的解决反感, 我们需要一个更轻习得解决反感, 我们需要一个更轻西德解决反感] ｜ note=基线失败：Top1=我们需要一个更清晰的解决反感，正确词第 7
- jianpin ｜ sgf ｜ expected=神火股份 ｜ prod_top5=[申购费, 施工方, 上高峰, 收购方, 双桂坊] ｜ note=基线失败：用户真实反馈；神火股份 jp=shgf，sgf 需 s/sh 模糊简拼
- jianpin ｜ wmyqqgy ｜ expected=我们一起去公园 ｜ prod_top5=[我们一起去关于, 我们一起青光眼, 我们要求去关于, 我没有全球关于, 我们一起去个月] ｜ note=基线失败：基线第 32，Top8 不可见
- jianpin ｜ payh ｜ expected=平安银行 ｜ prod_top5=[怕影响, 怕痒的, 怕有, 怕要, 爬一爬] ｜ note=基线失败：元音开头音节缩写被切成 pa'y'h，整串 jp 丢失
- jianpin ｜ zgpa ｜ expected=中国平安 ｜ prod_top5=[这个, 中国, 整个, 足够, 最高] ｜ note=基线失败：尾段 pa 被当音节，整串 jp 丢失
- correction ｜ shijiee ｜ expected=世界 ｜ prod_top5=[四姐, 世界额, 四届, 四节, 四街] ｜ note=重复尾字母：基线首选世界额
- correction ｜ wanshanghaoo ｜ expected=晚上好 ｜ prod_top5=[网上好, 晚上好哦, 腕上好哦, 玩赏好哦, 挽上好哦] ｜ note=重复尾字母：基线首选晚上好哦/晚上好第 27
- correction ｜ jintiantianqizhenhaoo ｜ expected=今天天气真好 ｜ prod_top5=[今天天气真好哦, 今天天启真好哦, 今天天齐真好哦, 今天田七真好哦, 今天天琪真好哦] ｜ note=长句重复尾字母：基线首选今天天气真好哦
- correction ｜ nihoa ｜ expected=你好 ｜ prod_top5=[李鸿章, 力宏, 李鸿忠, 李厚霖, 李后主] ｜ note=字母颠倒：基线首选李鸿章，你好第 17
- correction ｜ nihaoo ｜ expected=你好 ｜ prod_top5=[利好, 你好哦, 立好, 理好, 藜蒿] ｜ note=重复尾字母：基线首选你好哦/你好第 7

## 联想数量明细

| 输入 | 上屏词 | 实际提交 | 联想数 | prediction 标记 |
|---|---|---|---:|---|
| duibuqi | 对不起 | 对不起 | 10 | true |
| meiguanxi | 没关系 | 没关系 | 6 | true |
| gongxi | 恭喜 | 恭喜 | 6 | true |
| zaoshang | 早上 | 早上 | 7 | true |
| qichuang | 起床 | 起床 | 9 | true |
| shunli | 顺利 | 顺利 | 12 | true |
| qingwen | 请问 | 请问 | 13 | true |
| zhufu | 祝福 | 祝福 | 13 | true |
| wanshang | 晚上 | 晚上 | 24 | true |
| shuijiao | 睡觉 | 睡觉 | 26 | true |
| haode | 好的 | 好的 | 28 | true |
| chifan | 吃饭 | 吃饭 | 30 | true |
| suoyi | 所以 | 所以 | 31 | true |
| wo | 我 | 我 | 40 | true |
| jintian | 今天 | 今天 | 40 | true |
| gongzuo | 工作 | 工作 | 40 | true |
| zhongguo | 中国 | 中国 | 40 | true |

> 评测集来源：用户真实反馈 + 历史评测失败样例 + 防回归守卫；不含真实用户隐私数据。
