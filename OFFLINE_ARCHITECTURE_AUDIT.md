# 离线架构状态（已压缩，2026-12-27）

> 原文为 v0.9.40 蓝图层对照（含已移除的英文校对、滑行、离线语音、小 LLM 等），历史正文见 git；当前架构与收益口径以 `README.md` 为准。

当前架构事实（可由源码/脚本复核）：

- **零网络/零业务权限**：Manifest 无 `INTERNET`/存储/麦克风等权限；`allowBackup=false`、`usesCleartextTraffic=false`；`scripts/check-privacy.sh` 做 APK 权限/依赖/日志/签名体检。
- **全离线**：白霜 + Qwen 词库、bigram/trigram、octagram `.gram`、4.5 MiB 整句重排、36.9 KB int8 神经重排、TFLite 拼音 Seq2Seq 纠错、下一词联想与自学习全部端侧运行。
- **输入内核**：Kotlin 壳层 + 原生 View/Canvas 自绘（无 Compose）；Rust 引擎 `rust/src` 适配 vendor `msime-engine`；JNI 双向协议由快照 `String[]` 承载，错音提示随快照返回；词典/解码/学习调用全部异步在引擎线程，主线程仅保留带 session 校验的轻量 Rust 方案状态机同步 JNI。
- **已移除项**：英文专项/英文校对/英文索引、滑行输入、离线语音、小 LLM 增强包、个人短语表、`msime-english.db` 资产与强制初始化依赖（v0.9.219）。
- **数据与学习**：仅保留自学习词库；密码/`IME_FLAG_NO_PERSONALIZED_LEARNING` 输入框关闭学习/联想/上下文/纠错；学习数据可一键重置。
