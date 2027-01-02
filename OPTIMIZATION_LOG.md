# OPTIMIZATION_LOG（已压缩，2026-12-27）

> 原文为 v0.9.x 开发期逐轮（R1~R37+）优化与实测流水，约 330 行；其中大量组件（ONNX Runtime、英文校对/滑行、小 LLM、个人短语等）已移除。完整历史请查 `git log` 及各版本 tag。

当前保留的过程记录入口：

- 版本级变更摘要：`README.md` 的「更新日志（近期）」与最新 `docs/AUDIT_v*.md`（当前 v0.9.287）。
- 词库发布门禁与 diff：`docs/LEXICON_DIFF_*.md`、`docs/LEXICON_REGRESSION_*.md`（由 `scripts/rebuild-lexicon.sh` 生成）。
- 性能与回归：`scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh`（结果不写入本文件，避免漂移）。
- 历史基线文档已压缩为指针：`BENCHMARK.md`、`PERF_BASELINE.md`、`OFFLINE_ARCHITECTURE_AUDIT.md`、`MEMORY_BACKGROUND_AUDIT.md`。
