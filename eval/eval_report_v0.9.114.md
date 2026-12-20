# v0.9.114 候选准确度与打字流畅性优化

日期：2026-12-20。目标：提升长句/多音节候选准确度，同时保持按键路径零模型等待。

## 1. 改动

- **长句句模型重排（`rust/src/engine.rs`）**：原先 4 音节及以上直接跳过 4.5 MiB 句模型，且整句全拼来源被 `trusted_leader` 当作强命中跳过；现对 4–24 音节整句候选启用真实句模型排序。4–6 音节需模型领先当前首选 ≥0.22 才改序（避免误改高频日常短语），7 音节及以上阈值 0.02。
- **按键不等模型**：≥4 音节长句只在用户停顿后由 Kotlin `scheduleSentenceRefill()`（240/650/1200/1900/2800 ms）调用 `snapshot()` 触发后台推理与回填；`pushKeySnapshot` 热路径只消费缓存，不投递长句任务。短键（≤3 音节）保留原行为。
- **后台队列去陈旧 & 降优先级**：句模型 worker 处理前吸收队列中更新的任务并清理过期 pending；Unix/Android 上将 `milanime-sentence-score` 线程 nice 设为 10，避免占用按键解码 CPU。
- **候选评分上限 8 条**：长句最多对前 8 条整音节候选做模型评分，单次长句后台推理在 x86_64 主机约 73–127 ms。

## 2. 离线准确度（`eval_engine`，同步口径用于质量对比）

| 数据集 | 版本 | Top1 | Top5 | Top8 | long Top1 |
| --- | --- | --- | --- | --- | --- |
| 复核集 62 条 | v0.9.113 | 41/62 (66.1%) | 49/62 (79.0%) | 50/62 (80.6%) | 3/8 (37.5%) |
| 复核集 62 条 | v0.9.114 | **44/62 (71.0%)** | **50/62 (80.6%)** | 50/62 (80.6%) | **6/8 (75.0%)** |
| 留出集 40 条 | v0.9.113 | 20/40 (50.0%) | 24/40 (60.0%) | 26/40 (65.0%) | 5/5 (100%) |
| 留出集 40 条 | v0.9.114 | 20/40 (50.0%) | 24/40 (60.0%) | 26/40 (65.0%) | 5/5 (100%) |

复核集新修正的长句首选：
- `jintiantianqizhenhaowomenyiqiqukuaiba` → 今天天气真好我们一起去快吧
- `womenxuyaoyigegengqingxidejiejuefangan` → 我们需要一个更清晰的解决方案
- `bangzhuwanchengyijiankunnanrenwu` → 帮助完成一件困难任务

未命中样例：`qingniyihuierdaoanzhuoshangzhaodao`（期望“请你一会儿到安卓上找到”，候选生成阶段未产出该路径）、`zhongwenshurufadedifangzhishi`（模型对“知识/只是”分差过小）。

## 3. 验证

- Rust release 测试全部通过（含新增长句空闲轮询重排测试 `long_sentence_rerank_applies_after_idle_poll`）。
- Android arm64-v8a `libmilanime.so` 已重新交叉编译并打包。
- Kotlin `testDebugUnitTest`、`assembleRelease`、`assembleDebug` 均通过。
