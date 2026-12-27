# 拼音词典覆盖审计与补全报告（已压缩，2026-12-27）

> 原报告记录 v0.9.139–v0.9.147 的补全流水与 140 行明细，审计脚本 `scripts/audit-dict-coverage.py` 已在 v0.9.219 删除；完整历史见 git tag `v0.9.139`–`v0.9.147`。

现行状态（DATA_VERSION 2.4.27）：

- 完整词库 **414,745 条**（单字 3,726 / 多字 411,019），由白霜 `rime-frost` 基线（`bd804bd`）+ 项目原创 TSV + Qwen v8~v12 统一管线构建；基准 `level1_3500.tsv` / `common_words_benchmark.tsv` / `idioms_benchmark.tsv` 仅作为离线覆盖参考，不参与运行时。
- 质量门禁由 `tools/lexicon/lexicon_regression_gate.py` 与 `lexicon_diff_gate.py` 承担：1000 条评测 Top1 950（95.0%）、Top5/Top8 1000/1000（100%）、noise@8 0、生僻字率 0.0304、热词生存集 8/8、同音保护集 8/8、Top1 位移 0（2.4.27 与 2.4.26 差异 0）。
- 历史质量结论（v0.9.147 白霜切换时）：繁体 0、繁简重复组 0、一级表外单字 0、非基本区 0、扩展区 0、wordfreq weight_zero 0；一级字覆盖 3500/3500（100%）。

有意不补的缺口见 `SOURCES.md`（繁体/异体、音译人名碎片、数量短语碎片、生僻书面成语等）。
