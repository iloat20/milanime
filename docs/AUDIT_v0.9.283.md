# v0.9.283 审计：离线拼音纠错小模型重训

## 范围

仅升级离线 Seq2Seq 拼音纠错模型与训练脚本，不改模型结构、TFLite 输入输出协议（`int32[1,16]` → `float32[1,48,27]`）、Kotlin/Rust 推理路径、词库或依赖。

- 模型：`app/src/main/assets/models/pinyin_seq2seq.tflite`
  - 大小：271,648 B（动态范围 int8，约 5.3M MACs，与 v0.9.282 相同）
  - SHA-256：`7a5edd467302d3b178942b87f47d38de15285f25506661148989475b3a4dc43c`
- 训练脚本：`tools/train_pinyin_seq2seq.py`

## 训练脚本修复与数据分布升级

1. **修复训练集静默为空**：运行时壳库 `app/src/main/assets/dict/msime-pinyin.db` 的 `tbl_%` 表为空（只保留 `metadata`/`quick_parases`），旧脚本 `load_keys()` 返回 0 条导致后续评估除零。现在 `load_keys()` 支持直接读取 `.db.gz`，并在默认库读不到拼音 key 时回退到完整基线库 `tools/lexicon/sources/base-rime-frost-bd804bd.db.gz`；仍为空则显式报错退出。
2. **改用 26 键真实手误权重**：`dup` 16%（其中一半偏向尾键连按）、`del` 14%（含尾字母漏打）、`swap` 22%（相邻换位）、`sub` 30%（QWERTY 邻键表 `NEIGHBORS` 替换）、`ins` 8%（锚点邻键插入）；68% 单处编辑、32% 两处编辑，保持 `MAX_IN=16`、`limit=40000`、`seed=20261218`。
3. **移除标签冲突样本**：不再把模糊音（zh/z、an/ang 等）与干净恒等输入混进转录任务——模糊音由引擎 10 组规则与词典处理，Seq2Seq 只负责把切不成合法全拼的含噪串转录回正确拼音，避免同一输入串出现冲突目标。
4. 默认 `epochs` 5 → 6，与本次产出模型配置一致；训练 `targets train=36000 val=2000 test=2000`，最终 `val_loss=0.1409`。

复现命令：

```bash
python3 tools/train_pinyin_seq2seq.py --limit 40000 --epochs 6 --seed 20261218
```

## 评测结果

### 留出合成手误集（同一批 2000 条，seed 20261218，留出目标 2000 个）

| 模型 | Exact-match |
|---|---:|
| v0.9.282 旧模型 | 657 / 2000 = 32.85% |
| v0.9.283 新模型 | 785 / 2000 = 39.25% |

典型串转录（新模型）：

- `zhonngguo → zhongguo`
- `nihoa → nihao`
- `shijiee → shijie`
- `pengyo → pengyou`
- `haoo → haoo`
- `xiexe → xiexe`

注：`MAX_IN=16` 未变，超过 16 字母的超长串仍由 Rust 规则纠错与词频试算兜底，模型不作为唯一纠错来源。

### 纠错引擎双评测（`scripts/run-correction-eval.sh`）

- 纠错开：`corr_n=18 found5=18 found8=18 found40=18 top1=16 layers_ok=18 clean_n=79 clean_hit=63 clean_layers_ok=79`，`p50=60.8ms p95=137.9ms`（与 v0.9.282 完全一致）
- 干净输入 79 条被纠错改坏：0 条 / 0.00%
- 无任何引擎指标回退；端侧推理尺寸、线程与缓存策略不变。

## 回退方式

将 `app/src/main/assets/models/pinyin_seq2seq.tflite` 回退到 v0.9.282 资产（或重跑旧脚本配置）即可；Rust/Kotlin 无需改动。后续可用 `MILANIME_NO_ASYNC_SENTENCE=1`、`MILANIME_NO_AUTOCORRECT=1` 做离线对照。
