# v0.9.217 审计：白霜热词接入 Qwen 多源共识

## 1. 背景与目标

v0.9.216 已把白霜 `others.dict.yaml` 的 275 条 weight=0 热词纳入构建期自动识别，但权重只来自 wordfreq 中文 zipf 单一信号，且 Qwen 侧只用于 v8~v12 补充/校准。本次把 rime-qwen-freq v0.4.1 的四个通用来源（zhwiki / zhwiktionary / moegirl / web_slang）以多源信号形式内嵌进不可变白霜基线，并在热词权重阶段与 wordfreq 共同决策，保持整套流程可复现、可校验、可回归。

## 2. 实现

### 2.1 基线内嵌 `hotword_qwen_signals`
- `tools/build_rime_frost_base.py` 新增可选 `--qwen-dir`：读取 Qwen 四源 gzip 词频文件（跳过 `...` 前头部，正文 `word/pinyin/weight`，同词取最大 weight），只为当前白霜热词收集信号，写入 `hotword_qwen_signals(value PRIMARY KEY, nsrc, raw_max, raw_sum, sources)`，对每条热词都写一行（未命中记 0），按词排序、来源按固定顺序拼接，保证跨机器确定性。
- `tools/lexicon_clean.py` 新增 `HotwordQwenSignal`、`load_hotword_qwen_signals()`、`has_hotword_qwen_signals()`；旧基线/旧测试夹具无表时返回 `None`，构建层记录 `hotword_qwen_table_missing` 并回退纯 wordfreq 策略。
- 现有基线通过与原 `write_full_db` 相同的建表/排序/确定性 gzip 流程重建，补齐信号表后 SHA-256 更新为 `9465d89e49f08c9629f15d42edf03a77273a58a28614c33481924ef6f5395332`（705,303 条 / 23,069,938 B），`sources.lock.json` 同步。
- `tools/update_upstream_lexicon.py` 调用 `build_rime_frost_base.py` 时传 `--qwen-dir`；同 commit 复用旧基线前校验 `hotword_qwen_signals` 存在，否则重建基线（避免升级后缺信号表）。

### 2.2 热词权重多源共识策略
- 常量：`HOTWORD_QWEN_MIN_SOURCES=2`、`HOTWORD_QWEN_MIN_RAW=100`、`HOTWORD_QWEN_STRONG_RAW=1000`。
- 映射：`hotword_qwen_weight(raw_max)` 与 `build_qwen_calibration_v10.local_weight` 同一 log-log 公式 `round(exp((ln(raw)-2.043864)/0.825259))`，并受 `HOTWORD_MAX_WEIGHT=2000` 封顶。
- 规则：
  - `nsrc>=2 && raw_max>=100`：`weight = max(wordfreq_scale(zipf), hotword_qwen_weight(raw_max))`；
  - `nsrc>=2 && raw_max>=1000`：可豁免 `HOTWORD_MIN_ZIPF=2.0` 噪声阈值（仍受 2000 封顶与同键既有非热词 Top1≥200 → 90% cap）；
  - 单源信号（`nsrc=1`）不作为抬权或豁免依据，避免百科孤例进入热词层。
- 构建日志新增 `hotword_qwen_consensus`、`hotword_qwen_lifted`、`hotword_qwen_table_missing`。

### 2.3 一致性门禁
- `tools/lexicon/check_qwen_calibration.py` 新增 `check_hotword_qwen_signals()`：校验基线 `hotword_qwen_signals` 表存在、覆盖全部 `hotword_batches` 去重词形且无多余行；缺表（提示用 `--qwen-dir` 重建）、缺词、非热词行均报错。随 `check_qwen_calibration.py` 接入 `rebuild-lexicon.sh` 开头与 `verify-all.sh`。
- 修改基线后已重跑 `build_qwen_pipeline.py --qwen-dir /home/user/.cache/milanime-lex/qwen-v041 --base-db tools/lexicon/sources/base-rime-frost-bd804bd.db.gz --write`：`qwen_pipeline_fingerprint.json` 刷新基线 SHA，10 个 Qwen 产物内容不变；一致性检查通过。

## 3. 当前实际影响（如实披露）

- 275 条白霜热词中，Qwen 四源命中 24 条（0 源 251、1 源 23、2 源 1、无 3/4 源）；`cs_ai` 不参与热词共识。
- 唯一达到多源共识的是 `镜映`：`zhwiki=104;zhwiktionary=104`、`raw_sum=208`、`nsrc=2`，Qwen 映射权重约 23，wordfreq zipf=2.43 映射约 9，最终 `max` 后 **9→23**。
- 其余 274 条热词权重不变；单源最高 `简文`（zhwiki=1613）等按策略忽略。本次构建 `hotword_qwen_consensus=1 hotword_qwen_lifted=1 hotword_capped=20 hotword_qwen_table_missing=0`，热词保留 240/275；完整词库仍 414,745 条，仅 1 条权重变化。
- 意义在于机制：后续白霜新增热词若在 Qwen 多源中出现（≥2 源且 raw_max≥100），会自动获得抬权；强共识（≥2 源 raw_max≥1000）还能绕过 wordfreq zipf 噪声过滤，不再需要手工补表。

## 4. 词库与回归（revision 2.4.26）

- 完整词库 **414,745 条**（单字 3,726 / 多字 411,019）；diff `docs/LEXICON_DIFF_2.4.26.md`：新增 0、删除 0、权重变化 1（`jing'ying 镜映 9→23`）、Top1 变更 0、高权重抢占 0、dropped50（排除热词）0，PASS。
- 回归 `docs/LEXICON_REGRESSION_2.4.26.md`：1000 例 Top1 950（0.95）、Top5 1000、Top8 1000、noise@8 0、繁体@8 0、生僻字率 0.0304、Top1 位移 0/346,285 keys、高权重位移 0、热词生存集 8/8、同音保护集 8/8，PASS。
- 资产：`.qj` 19,214,684 B / 346,285 keys / SHA-256 `334c7cafe93638153e494cdca47087168f34cefcddab614885bf32ab5cc8ed6e`；壳库 2,338,816 B / `6644636d759d3730ac577447506fe611b854f581febe6e5846877fa4b935e960`；full.db.gz 13,474,974 B / `5cb51def03d8cf21fdc0736de7f7fdce1ce447c73bce45bf600e1af8cc9acb2a`；NWX1 11,413,958 B / `0002a2d2434177a5c432c2f00bbf8e2b21fc94c7056b6ae64ec2cbbdda18b701`；`dict_manifest.json` 1,812 B / `718923035faf4e7577134ccf87d312a8956290085121da0316fb3ea8dc28fb73`；`libmilanime.so` 8,542,256 B / `96bbaeea47730911fead4a319e915ac64c5dd39a23eb74fb57db198812b067bb`（本轮未改 Rust 源码）。

## 5. 测试与发布

- 新增测试：`test_build_rime_frost_base.py` +2（Qwen 四源信号收集、基线内嵌信号表）、`test_build_clean_lexicon.py` +2（多源共识抬权/强共识豁免/单源忽略/Top1 保护、无表回退）、`test_lexicon_pipeline_tools.py` +1（信号表覆盖门禁）；Python 共 **69 项**通过。
- Android 单测 **286 项**、Rust 29 目标 **160 项**、JVM **41 项**、`verify-all.sh` 全部 OK；`zh_eval` OVERALL 51/53/53 持平；隐私体检 9 项通过；Release APK 沿用最早 debug 证书 `e99ca024...3ba7`（v2+v3）签名校验通过。
- Release APK `milanime-v0.9.217.apk` **42,202,477 B** / SHA-256 `5b62d0a45c4230b03d370f0818051c928ed7af2af3cc5a38a2ceabeb7d0a11fc`。
