# Rust 历史性能报告归档（v0.9.84–v0.9.86）

> 原 `PERF_V0984/0985/0986.md`、`INPUTX_EVAL_V0984.md`、`CORRECTION_REGRESSION_V0985.md` 共 773 行，记录当时的 JNI 核验、长句解码拆分与纠错回归；其中 `LlmNative`、`pushSequenceSnapshot`、`InputX` 等接口已在后续版本移除。完整正文见 git tag `v0.9.84`–`v0.9.86`。

现行基准请用 `scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh`；当前状态见 `BENCHMARK.md` 与 `README.md`。
