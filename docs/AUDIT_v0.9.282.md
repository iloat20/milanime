# 米兰键盘 v0.9.282 审计：拼音联想与拼音纠错升级

## 目标

在不增加 APK 体积、不引入新运行时、不改变离线/零业务权限/词库资产的前提下，把 v0.9.282 的拼音联想与纠错从“已有 4.5 MiB 句模型但只做后台整句重排”升级为：

1. 纠错：精确桶 / 容错桶分离，容错读法必须有校准过的领先优势才允许改判，短串和强精确词库命中加严，避免干净输入被二次编辑误纠。
2. 联想：同一 4.5 MiB 句模型在**空闲刷新**时按最近 64 字上下文重排上屏后下一词候选（最多前 12 条），按总对数概率（逐字平均 × 字数）排序，领先原首选 0.35 nat 才改序；按键线程不推理。
3. 整句重排组合器：用静态词频 + 神经逐字分的单调混合分替代“纯神经分最高者直接前移”，λ 默认 0.7，可用 `MILANIME_SENTENCE_LAMBDA` 扫描。
4. 异步联想快照失效：`Session::poll_prediction()` 回填成功时通知宿主失效 `snapshot_valid`，避免联想就绪后仍返回旧空快照。

## 改动清单

| 文件 | 内容 |
|---|---|
| `rust/src/correction.rs` | 新增 `CorrectionBucket::{Exact,FaultTolerant}`、`DecodeResult::{top_cost,bucket}`；新增 `fault_tolerant_gate` 与 `tolerant_bucket_lead_margin` |
| `rust/src/engine.rs` | `probe_corrections` 先独立查精确桶并应用双桶门控；新增 `full_context`（最近 64 字）；`sentence_keyboard_rerank_buf` 联想态调用 `apply_prediction_neural_scores`；整句重排调用带静态权重的混合组合器；`set_rescoring_context` 重置 `last_sentence_key` |
| `rust/vendor/msime-engine/src/session/{mod.rs,prediction.rs}` | `poll_prediction` / `poll_async` 返回是否回填成功；宿主据此失效旧快照 |
| `rust/tests/v09282_upgrades.rs` | 双桶门控边界、异步联想回填与神经重排稳定性测试 |
| `README.md`、`app/build.gradle.kts` | 版本升至 `0.9.282 / versionCode 323`，能力说明与更新日志同步 |

## 验证基线

- 纠错双评测（`scripts/run-correction-eval.sh`）：修复前后均为 `corr_n=18 found5=18 found8=18 Top1=16 layers_ok=18 clean_n=79 clean_hit=63 干净输入把原本正确首选改坏=0/0.00%`；新增 `niko` 两处编辑高收益放行边界测试。
- 主评测（`scripts/run-eval.sh`）：`OVERALL 62 / Top1 51 / Top5 53 / Top8 53 / Top1 82.3%`；λ ∈ {0.3, 0.5, 0.7, 1.0} 扫描结果一致，默认取 0.7。
- 水杉 0.11.0 回归样本：`OVERALL 12 / Top1 9 / Top5 12 / Top8 12`，与基线一致。

## 与论文/新方案的关系

- 参考 arXiv 2612.23074（2026-12-13）的双桶词格隔离与上下文缓存思路，但在本项目现有 `msime-engine` + `chinese-ime-lm 0.2.1`（4.5 MiB，纯 Rust，Apache-2.0）上落地：
  - 未新增 C++/NEON 推理库，未改模型权重与 `dict_manifest.json`；
  - Prefix-Tree/INT8 权重推理由现有 `chinese-ime-lm` 的 `SentenceReranker`（候选前缀缓存 + 只读权重）承担，本次把使用面从“后台整句异步重排”扩展到“上屏后下一词联想 + 静态/神经混合组合器”；
  - 未引入 Cassotis（GPL-3.0）、PhonoP2C（ExecuTorch）、端侧 0.3B–0.6B LLM 等会改变体积/运行时/许可证边界的方案；论文中的 logZ 回归头需要重训权重，本版本不伪造权重文件。

## 回退

- 环境变量 `MILANIME_NO_ASYNC_SENTENCE=1`：关闭句模型后台推理并走同步语义（离线 A/B 用）；
- `MILANIME_SENTENCE_LAMBDA=1.0`：退回纯神经分排序（忽略静态词频混合）；
- `MILANIME_NO_ASYNC_PREDICTION=1`：关闭异步联想预取（原有诊断开关）。
