# 历史审计归档（v0.9.209–v0.9.217，已压缩）

> 逐版本审计原文已合并为下表；需要细节请查对应 git tag (`v0.9.209`…`v0.9.217`)。

| 版本 | 主题 | 关键结果 |
|---|---|---|
| v0.9.209 | 全仓库工程审计与高置信修复 | Android 13+ 广播补 `RECEIVER_NOT_EXPORTED`、`CrashJournal` API 28 保护、安全兜底 Shift 大写、清理死代码与脚本对齐；APK 41,985,574 B |
| v0.9.211 | 引擎迁移到水杉主仓 + 数字键盘发送键修复 | `msime-engine` 切换为仓库内 patched vendor；纠错掩码统一、宿主补偿归拢、数字键盘动作键修复 |
| v0.9.212 | 更换发布签名证书 | 仅重新签名打包（该证书未沿用，v0.9.213 已撤回） |
| v0.9.213 | 恢复最早发布签名证书 | 切回 `C=US, O=Android, CN=Android Debug`（SHA-256 `e99ca024…cc3ba7`），保证覆盖安装旧版 |
| v0.9.214 | 刷新白霜与 Qwen 词库 | 白霜基线 `e69c8d9` → `bd804bd`；Qwen v0.4.1 校准重跑；词库 2.4.23 |
| v0.9.215 | 词库发布单一真源 + 上游自动升级 | `DICT_VERSION` → 生成 `dict_manifest.json`/`DictManifestData.kt`；Rust 从 `.qj` META 读 version；`update_upstream_lexicon.py` |
| v0.9.216 | 白霜热词/Qwen 校准纳入构建 + 回归门禁 + 宿主策略归拢 | 275 条热词构建期自动识别；Qwen v8~v12 统一管线 + 指纹门禁；`host_policy.rs` 集中宿主策略 |
| v0.9.217 | 白霜热词接入 Qwen 多源共识 | 基线内嵌 `hotword_qwen_signals`；至少 2 源共识才抬权；词库 2.4.26（414,745 条） |

说明：v0.9.209–v0.9.217 的完整审计正文、测试计数与逐项修复细节不再在仓库内保留多份副本，统一以 git 历史为准。
