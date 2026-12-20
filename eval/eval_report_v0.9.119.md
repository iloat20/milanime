# milanime v0.9.119 纠错硬分层加固与双评测报告

日期：2026-12-20
版本：v0.9.119 / versionCode 160（上一版 v0.9.118 / 159）
范围：拼音纠错子系统（架构地基、规则召回分类、防误纠纪律、可见性、双评测、性能）

## 1. 本轮修复与改动

### 1.1 架构缺陷：神经重排只搬文字不搬来源（关键）
- 原 `Reranker::rerank` 只重排 `snap.candidates`，`snap.sources` 留在旧下标；随后 `enforce_snapshot_layers` 按错位的标签分桶，导致实际产品里纠错候选可能被标成简拼/精确并抢到首位（例如 `nihkao` 的「你好」被标成来源 1、`xiexe` 的「谢谢」被标成来源 1）。
- 修复：新增 `Reranker::rerank_with_sources`，候选重排时同步搬运来源标签；`rerank_snapshot_buf` 改用该入口，再执行 `enforce_snapshot_layers`。纠错/语义模型只能在各自桶内精排，绝不跨桶覆盖精确候选。

### 1.2 纠错来源分类（精确优先，只加不盖）
- 候选读音比输入短（如 `xiexe→谢谢` 只读了 `xie'x`，`zhongguoo→中国` 只读了 `zhong'guo`）时，不再因为供应商把 `pinyin` 标成缩写就归为简拼层 0。
- 仅当候选是成词（≥2 汉字）且整条输入与规范读音只差一次编辑（增/删/改/相邻换位，含重复多打字母）时归入纠错桶（来源 3）；只读了部分音节的单字/残词（`nihkao→您/你还`）保留在最低前缀桶（来源 9）。
- 重复尾字母多打（`zhongguoo` / `shijiee` / `wanshanghaoo`）即使字面串能被切成 `zhong'guo'o` 等合法音节，其去掉重复字母后的词库词（中国/世界/晚上好）仍归纠错桶，字面精确句（中国哦/世界额/晚上好哦）留在精确层 0 首位。

### 1.3 可见性与防误纠纪律
- 疑似错拼（输入不是完整合法拼音，或含连续重复字母）时，精确桶最多占 36/40 席，至少预留 4 席给模糊/纠错桶；层 0 满额后继续扫描低层候选，不再被前 40 条同音整句垃圾挡住后面的纠错词。`wanshanghaoo` 的「晚上好」此前完全不可见，现进入 40 候选池。
- 纠错桶内词库整词（`CandidateSource::Database`）稳定优先于生成猜句（`Generated`）：`nihkao` 由低质量生成句「您靠」改为首选词库词「你好」，同时保留其余纠错候选的相对顺序。
- 精确层/简拼层/模糊层/纠错层的硬分层最终输出全部保持桶号单调不降（评测 18/18、干净集 79/79 校验通过）。
- 逐类诊断开关：在既有 `MILANIME_NO_AUTOCORRECT` 基础上新增 `MILANIME_NO_TRANSPOSE` / `MILANIME_NO_NEIGHBOR` / `MILANIME_NO_DELETION` / `MILANIME_NO_INSERTION`，可独立关闭换位、邻键、漏打、多打规则做消融。

### 1.4 既有规则召回确认（保留）
- 供应商 `pinyin/autocorrect.rs` 的四类规则表（换位/邻键/漏打/多打）、两字母错键表（`wi→wo/wu` 等，`wiaini→我爱你`）、模糊音、typo 整句与 lead margin 防误纠阈值保持启用；本轮修正了这些规则产出的候选在宿主的来源归属与可见性，不再被误分层或来源错位掩盖。

### 1.5 双评测与回归测试
- 新增 `eval/zh_correction_recall.tsv`（18 条：重复多打/漏打/邻键/换位/两字母错键/合法专名保护）。
- 新增 `eval/zh_clean_mischance.tsv`（79 条纯中文拼音干净输入，剔除中英混输；仅测量纠错开关前后 Top1 是否被改坏）。
- 新增 `rust/examples/eval_correction.rs`：一次运行分别启动纠错开/关两个子进程，输出 Found@5/@8/@40、Top1、候选来源层单调性、干净输入误改率（改坏/改好分开统计）。
- 新增回归测试 `correction_visibility_and_hard_layers_v0119`（`rust/tests/correction_probe_regression.rs`）：覆盖 `zhongguoo`/`shijiee`/`wanshanghaoo`/`xiexe`/`nihkao` 及 5 条干净输入的来源层、首选与可见性；Rust 回归测试 8/8 通过。

## 2. 评测结果

### 2.1 主评测集（`eval_engine`，`MILANIME_NO_ASYNC_SENTENCE=1`，rerank=on）
| 数据集 | Top1 | Top5 | Top8 | 对比 v0.9.118 |
|---|---|---|---|---|
| 复核集 `zh_eval_reviewed.tsv`（62） | 44 (71.0%) | 50 (80.6%) | 50 (80.6%) | 持平（无回退） |
| 留出集 `zh_eval_holdout.tsv`（40） | 21 (52.5%) | 25 (62.5%) | 26 (65.0%) | 持平（无回退） |
| 错拼子类（复核集 7） | 4 (57.1%) | 5 (71.4%) | 5 (71.4%) | Top1 持平，分层来源更正 |
| 错拼子类（留出集 5） | 2 (40.0%) | 2 (40.0%) | 2 (40.0%) | 持平 |

### 2.2 主路径性能（host_bench，release，x86_64 开发机，非真机）
- `nihao` 400 轮：keys=2000，avg=52.7µs，**p50=62µs**，p95=71µs，p99=81µs，max=898µs。
- `zhongguoo` 300 轮（含大量纠错候选与神经重排）：keys=2700，avg=54.4µs，**p50=52µs**，p95=75µs，p99=96µs，max=621µs；reranked=640，句模型缓存命中 638。
- 长句 jintiantianqizhenhaowomenyiqichukuaiba 200 轮：keys=7600，avg=22.7µs，p50=22µs，p95=45µs，p99=58µs。
- 纠错层未引入额外热路径分配级：分类只做短串 ASCII 比较，疑似错拼才多扫描候选；仍保持亚毫秒量级。

---

## 3. 纠错双评测明细（eval_correction 原始输出）

- 口径：`MILANIME_NO_ASYNC_SENTENCE=1`（确定性按键线程路径）；纠错开=`request_autocorrect_mask(true,true)`，关=`MILANIME_NO_AUTOCORRECT=1`。
- 硬分层校验：每个输入最终候选来源桶号必须单调不降（精确/简拼→模糊/补全→纠错→辅助）。

## 1. 纠错召回的可见性（纠错开）

- SUMMARY  mode=on  corr_n=18  found5=13  found8=14  found40=16  top1=11  layers_ok=18  clean_n=79  clean_hit=56  clean_layers_ok=79  p50_ms=14.180  p95_ms=59.135

| 输入 | 期望 | 结果 | 位置(0-based) | 首选来源 | 命中来源 | 分层单调 |
|---|---|---|---|---|---|---|
| `zhongguoo` | 中国 | T5 | 1 | 0 | 3 | 1 |
| `shijiee` | 世界 | T40 | 8 | 0 | 3 | 1 |
| `wanshanghaoo` | 晚上好 | T40 | 21 | 0 | 3 | 1 |
| `jintiantianqizhenhaoo` | 今天天气真好 | MISS | 99 | 0 | 255 | 1 |
| `xiexiee` | 谢谢 | T5 | 1 | 0 | 3 | 1 |
| `nihaoo` | 你好 | T8 | 5 | 0 | 3 | 1 |
| `xiexe` | 谢谢 | T1 | 0 | 3 | 3 | 1 |
| `nihkao` | 你好 | T1 | 0 | 3 | 3 | 1 |
| `nihoa` | 你好 | T1 | 0 | 3 | 3 | 1 |
| `zhognguo` | 中国 | T1 | 0 | 3 | 3 | 1 |
| `zhonngguo` | 中国 | T1 | 0 | 3 | 3 | 1 |
| `zhonnguo` | 中国 | T1 | 0 | 3 | 3 | 1 |
| `wiaini` | 我爱你 | T1 | 0 | 3 | 3 | 1 |
| `xiexei` | 谢谢 | T1 | 0 | 3 | 3 | 1 |
| `pengyo` | 朋友 | T1 | 0 | 1 | 1 | 1 |
| `niko` | 你好|尼康 | MISS | 99 | 3 | 255 | 1 |
| `woainii` | 我爱你 | T1 | 0 | 3 | 3 | 1 |
| `zhongguoo` | 中国哦 | T1 | 0 | 0 | 0 | 1 |

## 2. 干净输入误改率（纠错开 vs 关）

- 干净输入集：79 条（仅纯中文拼音/简拼，已剔除中英混输）；Top1 被纠错改变：1 条；其中**把原本正确的首选改坏：0 条 / 0.00%**（硬门槛 ≤ 0.1%），把原错误首选改对 1 条。
- 纠错开：SUMMARY  mode=on  corr_n=18  found5=13  found8=14  found40=16  top1=11  layers_ok=18  clean_n=79  clean_hit=56  clean_layers_ok=79  p50_ms=14.180  p95_ms=59.135
- 纠错关：SUMMARY  mode=off  corr_n=18  found5=10  found8=11  found40=13  top1=8  layers_ok=18  clean_n=79  clean_hit=55  clean_layers_ok=79  p50_ms=1.459  p95_ms=57.399

被改变样例：
- womenxuyaoyigegengqingxidejiejuefangan: 我们需要一个更清晰的解决反感 → 我们需要一个更清晰的解决方案（期望 我们需要一个更清晰的解决方案）

## 3. 结论

- 字面精确候选保持精确桶（层 0）优先，纠错词只进纠错桶（层 2），不再因重复尾字母/神经重排来源错位冒充首位。
- 疑似错拼预留至少 4 个辅助/纠错席位，重复尾字母长句错拼的纠错词可进入候选列表（即使精确字面句仍是首选）。
## 4. 交付与验收

- APK（release）：`milanime-v0.9.119.apk`，37,520,814 B，SHA-256 `39deb6a0c648071f7c5c0f039176af002d0d0b87d76f3bba379f1cbda943f05b`。
- APK（debug）：`milanime-v0.9.119-debug.apk`，43,450,215 B，SHA-256 `8fa6fe3d9ac92b39cad6b911a1d437c22bc5a32d64b9dc288bf6e3bfaa719702`。
- `aapt2 dump badging`：package `com.milanime`，versionCode 160，versionName 0.9.119，minSdk 26，仅 arm64-v8a。
- `zipalign -c 4` 通过；`apksigner verify` 证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`（Android Debug，可覆盖安装）。
- `scripts/check-privacy.sh`：9 项全部 OK，APK 未声明任何权限、原生库只有 arm64-v8a。
- 测试：Rust 全量 29 项通过（含新增 `correction_visibility_and_hard_layers_v0119`）；Kotlin 单测 311 项全部通过（0 失败/0 跳过）。

## 5. 后续改进建议

1. `jintiantianqizhenhaoo` 这类 9 音节长句重复尾字母目前纠错词未进 40 候选（Found@40 MISS）；可在供应商长句 typo 召回上限外，由宿主对重复尾字母变体做一次折叠探针补召。
2. `niko`（两处编辑且「尼康」为合法专名）当前未命中，符合“求准不求全”；如需覆盖两处编辑，建议仅作为纠错桶末尾低权补充并严格保持分差门槛。
3. 目前纠错候选展示标记 `*` 仍未加（可选）；可在候选栏渲染层基于来源 3 追加轻量视觉标记，不影响上屏文字。
