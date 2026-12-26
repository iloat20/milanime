# 统一权重校准审计 v2（v0.9.206 / revision 2.4.21）

## 目标与边界

本版本的唯一目标是完成用户三条优先级中的 **① 统一参考尺度**：把
rime-frost 基础权重、wordfreq、Qwen/万象离线校准词、项目类别先验全部折算到
同一条参考 Zipf 轴上再做证据池化，取消旧构建里的类别乘数、类别/长度保底和
`max(base_weight, project_weight)` 混拼。引擎二进制格式、运行时排序融合
（v0.9.205 的 `ln(1+weight)` + Dirichlet 用户证据 + NWX1 上下文证据）保持不变。

## 参考曲线

| 曲线 | 文件 | 拟合方式 | 节点 |
|---|---|---|---:|
| 局部权重 → 参考 Zipf | `tools/lexicon/weight_prior_calibration_v1.tsv` | v0.9.205 全库 `ln(1+weight)` 分箱 PAVA，平台段线性平滑为严格可逆 | 30 |
| wordfreq Zipf → 参考 Zipf | `tools/lexicon/wordfreq_reference_v2.tsv` | 基线全库多字词按 0.05 分箱加权 PAVA | 71 节点（73 行含表头） |
| 项目类别+词长 → 参考 Zipf | `tools/lexicon/project_category_reference_v2.tsv` | 基线全库按 `(category, bucket)` 与 `(category, *)` 以 0.01 分箱 PAVA；排除 `priority=pin` 人工锚点 | 125 条曲线（5,259 行含注释/表头） |

`ReferenceScale` 读取第一张表，将局部权重经 `ln(1+weight)` 映射到参考 Zipf，
反向用分段线性插值回到整数权重；round-trip 误差 <0.5%。`WordfreqReference`
和 `CategoryReference` 再分别把外部 wordfreq Zipf 映射到同一参考 Zipf。
`CategoryReference` 的词长分层为 2 / 3 / 4+ 字，另有 `*` 总体回退。

## 证据池与精度

`tools/build_clean_lexicon.py` 对每个 `(key, word)` 建立统一证据列表：

- rime-frost 基础权重：`ReferenceScale.weight_to_zipf(base_w)`；非项目词精度
  `min(8, base_w/1000)`，项目词精度 `min(2, base_w/100000)`；`base_w<10` 仍裁掉，
  `base_w in {9,100}` 且 wordfreq<1 仍裁掉。
- 非项目词 wordfreq：先经 `WordfreqReference.calibrate`，以 `0.001` 极低精度加入，
  避免外部通用词频推翻已通过评测的基础排序。
- 项目词类别先验：按类别+词长调用 `CategoryReference.calibrate`，以精度 8 加入；
  曲线缺失时才回退到全局 wordfreq 曲线或全局类别中位数。不再乘类别权重、
  不再做长度/类别保底，也不再单独生成 `auto_weight` 后与基础权重取 `max()`。
- Qwen/万象校准补充词：统一走 `ReferenceScale.weight_to_zipf(raw_weight)`，
  精度 1；不再跳过已有词，也不做 log-log 映射、`zipf*2` 封顶或同键 80%/90% 压权。
- 人工 override 表：语义是**只抬不降的下限（left-censored constraint）**。
  先把所有概率型来源池化，再取 `max(z_pooled, z_override_floor)`；同一 pair
  多条 override（如「座位」v1=80,000 / v2=250,000）取最大目标作为唯一锚点。
  这样旧低下限（如「混沌工程」3,000）不会把已有类别先验/基础证据拉低。
- pin：显式参考锚点 400,000，精度 1,000,000，直接作为锚定证据覆盖池。
- 搜狗扩展词：只做缺失词发现。低置信（target<2000）且基础/项目/校准源均无证据的词，不吸收 wordfreq 证据，最终按同键最低权 80% 召回（「搭盖」13、 「大故」33）；高置信词按词频正常竞争。

证据池化函数为精度加权平均 `sum(z_i * p_i) / sum(p_i)`；最终
`ReferenceScale.zipf_to_weight(z_ref)` 写回整数权重。运行时仍使用既有
`ln(1+weight)`，不改变引擎格式。

## 校准误差与产出

基线 v0.9.205 与 v0.9.206 全库逐 `(key, word)` 对照（414,507 条，词形数不变）：

- 参考 Zipf 绝对误差：MAE **0.00943**、中位 **0.00165**、P95 **0.02904**、P99 **0.05108**。
- 权重比值：`|ln(w_cand/w_base)|` 中位 **0.0072**，均值 **0.0469**。
- 偏移 ≥0.1 Zipf 的词条 2,570 条（0.62%），其中 2,546 条为抬升、24 条为下降；
  最大变化来自旧 override 下限首次作用于已有低权基础词（如「高县」8→1,995）。
- 回归样例：`座位` 250,000→250,000、`确认` 250,000→250,000、`体重` 100,000→100,000、
  `辅路` 2,200→2,200、`异步` 4,330→4,330、`混沌工程` 17,545→32,036、
  `生活` 84,154→118,977（类别等渗曲线在 2 字「日常高频」高频段的平滑残差，待后续单独评估）。

## 评测对照（产品路径 `eval_engine`，每轮清理 msime 用户态）

| 评测集 | 基线 Top1/Top5/Top8 | v0.9.206 候选 Top1/Top5/Top8 |
|---|---|---|
| `zh_eval.tsv` | 51/53/53 | 51/53/53 |
| `zh_eval_reviewed.tsv` | 53/55/55 | 53/55/55 |
| `zh_eval_holdout.tsv` | 23/27/28 | 23/27/28 |
| `zh_long_eval_v1.tsv` | 73/87/88 | 73/87/88 |
| `zh_long_eval_v2.tsv` | 7/11/11 | 8/11/11 |
| `zh_long_eval_v3.tsv` | 41/50/53 | 42/51/54 |
| `typing_quality_failures.tsv` | 61/61/61 | 61/61/61 |

静态 `lexicon_quality_v1.tsv`（1000 题）：**Top1 950 / Top5 1000 / Top8 1000**，与基线持平。

验证汇总：Rust **154 项**（28 目标，全通过）、Android 单元测试 **294 项**、Python **47 项**、JVM 自测 41 项、`verify-all.sh` 14 项、词典清单 11 项、隐私体检 7 项、Release 签名校验通过。

## 复现命令

```bash
cd MiniIME
python3 -m unittest discover -s tools -p 'test_*.py'
bash scripts/rebuild-lexicon.sh
python3 tools/check_dict_manifest.py
bash scripts/verify-all.sh

# 基线解压
git show HEAD:tools/lexicon/msime-pinyin.full.db.gz | gzip -dc > /tmp/base.db
# 候选评测前清理用户态
rm -rf app/src/main/assets/msime /tmp/lq/msime
rust/target/release/examples/eval_engine app/src/main/assets/dict eval/zh_eval.tsv /tmp/cand.txt on 0
```

## 产物指纹（v0.9.206 / revision 2.4.21）

- `msime-pinyin.full.db.gz`：13,469,861 B，SHA-256 `9d2c31bc6a40dea03df2ab554d41c21cc6afd9ac1c19f6243a2c07921a0a67c3`
- `msime-pinyin.qj`：19,208,132 B（346,195 keys / 414,507 slots），SHA-256 `56d7d2eec918a606cc01c137dc66b5f0d0255165350070d15a729231d0294ebb`
- `msime-pinyin.db`：2,338,816 B，SHA-256 `041fe652b030136cae2e6b5103321476ea84b4f4f838e3ac541e7dfa00435cea`
- `msime-nextword.bin`：11,413,826 B（405,767 条 / 93,498 前词），SHA-256 `1f94b30ad5603b99bceb32131062c6a1113c3314dbd34184e704ee0d0dd6f029`
- `libmilanime.so`：8,065,880 B，SHA-256 `85c7a830f7fcd74e15298b67e358c5f0d102c7544d145832e5f1f4ddb3efd770`
- Release APK：41,981,970 B，SHA-256 `10dd5ea4c34bcffd9298024bbf182f475f111c61fa40f078d425f709fb263959`