# v0.9.90 固定评测失败样本归因（数据驱动，不修改评测答案）

口径：中文主表为 `eval_report_zh.txt`（Rust 原始引擎快照，不含 Kotlin CandidateFilter/CandidateRanker/PinyinCorrection）；另用 `eval_report_engine_{on,off}.txt`（产品同一全局引擎路径，含 mixed_candidates 与 rerank 开关）交叉核对。所有样例均为合成数据。

## 1. 中文低分桶逐例归因

| 分桶 | 失败样例 | 现象 | 根因分类 | 处理 |
|---|---|---|---|---|
| daily (11/12) | qingbangwokaiyixiachuang | Top1「请帮我开议下床」 vs「请帮我开一下窗」 | 长句整句解码/词典搭配缺口（yi'xia'chuang 同音切分错，开一下窗未成词） | 通用长句语义排序能力限制；无低风险通用修复，保留基线 |
| long (3/8) | jintiantianqizhenhaowomenyiqiqukuaiba | 「快把」vs「快吧」 | 同音 ba 选字；期望句「一起去快吧」本身不自然 | 评测期望可复核（不改答案） |
| long | qingniyihuierdaoanzhuoshangzhaodao | 「一会而」vs 期望「一回儿」（拼音 yi'hui'er） | 标签用字与拼音不一致（应为 一会儿），另有 会而/会儿 歧义 | 标签待人工复核，不改答案 |
| long | womenxuyaoyigerenqingxidejiejuefangan | 拼音是 yi'ge'ren=一个人，期望是「更清晰」 | **明确标签错误**：更=geng，拼音写成 ren | 标记待复核，不改答案；当前 Top1/Top2 均按「一个人」解码 |
| long | bangzhuwanchengyijiankunnanrenwu | 「意见」vs「一件」 | yi'jian 同音歧义 + 「完成一件任务」搭配偏人造 | 通用语言模型/语料歧义，不调 vendor |
| long | zhongwenshurufadedifangzhishi | 「地方只是」vs「地方知识」 | zhi'shi 同音歧义，原句语义不自然 | 评测期望可复核；通用 LM 能力 |
| jianpin (8/12) | wn → 期望「我们」 | Top8 无「我们」 | **明确标签错误**：我们=women 首字母是 wm，不是 wn；Top1 无奈/为你/我能才是合法 wn | 标记待复核，不改答案 |
| jianpin | sh → 期望 上海/生活 | Top8 是/上/说/时间… | 歧义简拼；上海/生活原始排名 90/19，Top8 期望过窄；候选未丢失 | 评测标签期望过严；不改排序 |
| jianpin | wmyqqgy → 期望 我们一起去公园 | Top1 我们一起 | 长简拼整句组合能力缺失（引擎只出前词/短句） | 通用简拼长句能力限制，非低风险修复 |
| typo (3/7) | nihkao → 你好 | 原始引擎 auto-correct 成低质量「您靠」 | 引擎纠错未触发/错纠；Kotlin `PinyinCorrection.variants` 已有 nihao，probe 校验权重更高 | **本轮修复**：3..8 字母短非法错拼经 probe 确认更优后前 2 条纠错提到首位（test `probe_prefers_common_correction_for_short_typo`、`shortInvalidPreeditPromotionPolicyIsBounded`）；原始引擎表不变，产品层生效 |
| typo | niko → 你好 | 引擎按 nik'o 出「你哦」 | niko→nihao 需 2 处编辑（k→h + 插 a），超出单层变体；niko 亦可是人名/Nikon | 评测期望偏苛刻，不改算法 |
| typo Top5 项 | zhongguoo / shijiee | 原始 Top1 中国哦/世界额，中国/世界第 3 | 尾字母重复被引擎当语气词；Kotlin `CandidateRanker` 重复字母折叠已把 中国/世界 提到首位（`CandidatePipelineTest.rankerCorrectsRepeatedLetterTypo`） | Kotlin 层已覆盖；原始引擎表不变 |
| mix (0/6) | wo'yao'meeting/wifi/abc/python/ai/ipo | 原始引擎把英文当拼音切 | 原始引擎只对整串英文做 mixed 查询，不支持中文拼音后的英文尾词；Kotlin `CandidateRanker.englishTail` 仅补热词/短允许词（wifi/ipo 可合成 我要wifi/我要IPO），长普通英文词按 v0.9.89 产品决策禁止注入；ai 是合法拼音音节且长度<3 | 口径差异 + 既定产品策略；不改标签、不放开长英文注入 |
| protect (1/4 Top1) | rq/xq/tq（sj 通过） | rq Top1 人群（人气/日期 3/4）；xq Top1 需求（心情 4、星期 13）；tq Top1 提前（天气/提起 3/4） | `sj/rq/xq/tq` 是歧义声母简拼，protect 期望只列 2 个词导致 Top1 过窄；Top5 全部 4/4 命中；v0.9.88 展示下标→引擎下标映射测试全过 | 评测期望过严；非保护功能回归；xq 星期排名 13 属简拼排序长尾 |

## 2. 英文失败样本归因（v0.9.90 基线）

| 分桶 | 失败样例 | 现象 | 根因 | v0.9.91 结果 |
|---|---|---|---|---|
| prefix (5/8) | comp / int / goo | 低频精确词 comp/int/goo 被强制钉首，压过高频 company/into/good 等补全 | 规则缺口：只要精确命中就无条件置顶，且词频项仅 2 分量级，无法与纠错比较 | 统一 30 分制词频 + 精确词仅在词频 ≥ 最高频补全 25% 时钉首；prefix **8/8**；留出集 **6/12→12/12**；normal 4/4 保持 |
| typo (11/12) | wich | Top1 wichita，which 第 3 | 1 条低频前缀 wichita（base 100）压过 1 编辑高频纠错；修正后 Top1 with、which 第 2、wichita 第 6 | `wich` 同时距 with/which 为 1 编辑，with 词频更高，期望只列 which 偏严；typo Top1 仍 **11/12**，Top5/Top8 12/12 |
| 回归防护 | thier | 首版频权调整曾使 2 编辑 the 超过 1 编辑 their（Top1 掉到 the） | 编辑距离惩罚 11 分/级 > the 与 their 的频差 10.05 分 | `thier` 仍 Top1 their；整体 Top1 **29/33(87.9%)→32/33(97.0%)**，Top5/Top8 100% |

## 3. P3-1 rerank A/B 结论（62 例产品路径）

- 指标：rerank ON 与 OFF 的 Top1/Top5/Top8 完全一致（39/45/45），Top8 命中 MRR 均 0.6586、命中平均排名口径一致；62 例中仅 8 例尾部顺序变化（如 cd/woxihuan/li'na/zhang'wei/sj），无 Top 指标收益，且 woxihuan ON 把「我喜欢」从第 2 挪到末尾属主观退化。
- 延迟（host_bench，同机同词典）：`nihao` ON avg 205.5us / p50 228us vs OFF avg 126.5us / p50 134us（+79us/键，+62%）；37 字母长句 ON avg 251.3us / p50 257us vs OFF 184.8us / p50 187us（+66.5us/键，+36%），rerank p50 84–93us。
- 决定：默认关闭（`Prefs.neuralRerankEnabled` 与 Rust `NEURAL_ENABLED` 默认 false，设置页仍可手动开启）；`eval_engine` 保留 on/off A/B 入口。权重文件不删除，用户手动开启仍可用。

## 4. 需要人工二次复核的标签（本轮未修改 `*.tsv`）

1. `long womenxuyaoyigerenqingxidejiejuefangan`：拼音 `ren` 与期望「更(geng)」不符，明确错误。
2. `long qingniyihuierdaoanzhuoshangzhaodao`：期望「一回儿」与拼音 `yi'hui'er`/常用词「一会儿」不一致。
3. `jianpin wn → 我们`：我们首字母为 wm，不是 wn。
4. `long jintiantianqizhenhaowomenyiqiqukuaiba`（一起去快吧）、`zhongwenshurufadedifangzhishi`（地方知识）、`bangzhu...`（一件困难任务）：期望句自然度/歧义需复核。
5. `protect rq/xq/tq`、`jianpin sh`：候选有效但 Top1 期望只列 2 词，建议改为 Top5 或扩展期望集合后再作为门禁。
6. 英文 `typo wich`：with/which 同为 1 编辑，期望只列 which 建议扩展为 which|with。
