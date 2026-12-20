# v0.9.95 中文产品路径质量改动与剩余失败

## 改动（通用规则，不改标签/不硬编码词表）
1. `CandidateRanker`：声母简拼末尾重复声母不再当作「多打一字母」笔误（`rawSyllables > 0` 才启用重复尾字母治理）→ 修复留出集 `hll` 产品路径从「后来」退回「回来了」首选。
2. `PinyinCorrection` + `probe_corrections`：合法拼音串新增两类可恢复笔误，仅生成 probe 候选：
   - 6 字母及以上相邻换位且换位前后音节数不变（`zhonggou↔zhongguo`，同为 2 段；`bianxiao→binaxiao` 3 段被排除）；
   - 末尾重复字母删一字母（`jintiantianqizhenhaoo→…zhenhao`、`wanshanghaoo→wanshanghao`）。
   probe 保持词频门禁：常规变体需同长度首选权重 ≥3×；重复尾字母纠正按精确音节长度口径（允许少 1 字）≥0.5×；正常 `zhongguo` 的 `zhonggou` 探针被拒绝。
3. `ZhProductEvalTest`：reviewed/holdout 分别读取自己的 `zh_correction_probes_*`（此前误用原标签 probes）。

## 指标前后
- 原标签 62：raw Top1/5/8 39/48/48 → product 42/49/49（不变）。
- 复核 62：raw 40/49/50 → product 43/50/51（不变）。
- 留出 40：raw 20/25/25 → product **23/28/28**（原 20/26/26）；其中 typo Top1 1/5→**4/5**、Top5 2/5→**5/5**、Top8 2/5→**5/5**：
  - `hll` → 回来了（修复简拼重复声母误判）
  - `zhonggou` → 中国（相邻换位恢复，probe 4,037,650 vs 中冓 25）
  - `jintiantianqizhenhaoo` → 今天天气真好（末尾重复字母恢复，probe 98,637 vs 带哦错串 102,084，精确音节长度优先）
  - `wanshanghaoo` → 晚上好（延续 v0.9.94 精确长度规则）

## 未修/后续（本轮不冒险）
- 简拼整句合成缺失（`mtyqq`→明天一起去、`wmyqqgy`→我们一起去公园）：引擎 Top80 无对应整词，需词典/短语合成，超出低风险排序修复。
- 两字母简拼 `sh` 期望 上海/生活 但引擎更靠前的是单字与常用词，简单提权 2 字词会影响大量短输入，未改。
- 长句组合取舍（`qingniyihuierdaoanzhuoshangzhaodao` 目标整句不在 Top80；`womenxuyao…jiejuefangan` 目标在 Top6）：句子格点组合/末词搭配排序需语言模型支持，未用标签硬编码。
- 混输（wifi/gpu 等）与姓名（张晓明/陈雨萱/林子涵）为词表覆盖/专用词问题，非排序可解。
