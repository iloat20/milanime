# v0.9.253 结构化评估报告修复专项

针对外部《milanime 结构化评估报告》（2026-12-31，对象 HEAD a51c941 / v0.9.252）逐项修复。本轮优先处理 P0 与可验证的 P1/P2 项，并保留未完成项的明确说明。

## P0

### P0-1 剪贴板隐私边界

- 新增 `ClipboardCapturePolicy`：默认关闭剪贴板历史（`Prefs.clipboardHistoryEnabled` 默认 `false`），设置页提供开关；仅当开关开启、输入视图可见、非敏感输入框且历史加载完成时才采集。
- `SensitiveInputPolicy` 把所有 `TYPE_CLASS_NUMBER`（含无 password variation 的短信验证码框）已按敏感处理；`ClipboardCapturePolicy.isLikelyOtpOrSecret` 另外过滤纯 4~8 位数字。
- `ImeService`：`onStartInputView`/`onWindowShown` 置可见并同步监听；`onWindowHidden`/`onFinishInput` 注销 `OnPrimaryClipChangedListener` 并复位 `inputViewVisible/privateInput`；不再在后台持续采集。
- 测试：`ClipboardCapturePolicyTest`、更新 `SensitiveInputPolicyTest`。

### P0-2 Windows 换行/清单指纹

- 新增 `.gitattributes`：全仓 `* text=auto eol=lf`，清单/生成 Kotlin/脚本强制 LF，二进制资产 `binary`。
- `tools/generate_dict_manifest.py`：输出显式写 UTF-8 原始字节；`--check` 用 `read_bytes()` 逐字节比对，不再用 `read_text()` 悄悄归一化 CRLF。
- 新增 `scripts/rust_source_fingerprint.py` / `scripts/verify-rust-lib.py`（与 shell 版指纹逐字节一致，已实测同为 `874c6003…`）；`app/build.gradle.kts` 在 Windows 用 Python 校验脚本，避开 WSL stub 与 bash 依赖。

### P0-3 主线程 scheme JNI 与状态机 session

- 明确架构事实并同步 5 处文档/注释：词典/解码/学习调用在专用引擎线程；主线程只保留轻量 Rust 输入方案状态机 `schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit`。
- `schemeReset(session)` 清空状态后绑定新输入会话；`schemeCursorMoved(session)` 只接受当前会话，迟到的旧会话回调直接忽略（Rust 单元测试 `reset_binds_session_and_stale_cursor_move_is_ignored`）。
- `PerformanceMetrics` 新增 `recordSchemeJni` 与 `schemeJniSamples/P50/P99`，`ImeService` 对 4 个同步 scheme JNI 统一计时，便于发现主线程 JNI 回归。
- 说明：方案状态机未整体迁入 `milanime-engine` 队列；本轮采用报告给出的短期方案（session 校验 + 耗时观测 + 文档更正），整体迁移仍列为后续架构项。

## P1 / P2 / P3

- **CI（P1-2）**：显式安装 `ndk;30.0.16248370`；Gradle 去掉 3 次静默重试改为单次；在 `verify-all.sh` 后接入 `perf-regression.sh`、`run-eval.sh`、`run-correction-eval.sh`。
- **冷启动丢键（P1-3 部分）**：64 键暂存队列满时给出一次用户提示（不再静默丢弃）；约 130 MB 双份词典副本与按需加载仍未重构，留作后续。
- **文档事实（P2-1）**：更新 README/BENCHMARK/PERF_BASELINE/OFFLINE_ARCHITECTURE_AUDIT/DEVICE_MATRIX/ENGINE_VENDOR_PROVENANCE/ImeService 注释与 strings 许可口径；新增 `tools/check_docs_consistency.py` 并接入 `verify-all.sh`，校验版本/词典版本/过期表述/许可口径/SBOM。
- **传递依赖与许可（P2-2）**：新增 `tools/generate_rust_sbom.py`，从 `rust/Cargo.lock` 生成 115 crate 的 CycloneDX `THIRD_PARTY_NOTICES/rust-cargo-lock-sbom.json`；README/NOTICE 补全 vendor `Cargo.toml` 的 9 项 SPDX 组合。
- **可观测性与错误处理（P2-4 部分）**：学习库 prune 门禁改为满足条件后才置位、失败可重试；`ClipboardStore.save()` 使用 `commit()` 并返回布尔值，只有成功才 `generation++`；`CrashJournal` 只记录异常类名与脱敏栈帧（不写入 `Throwable.message`），导出旧摘要时也过滤 message；设置页预览失败与 `buildFallbackInputView` 不再展示异常 message/堆栈，改为友好提示 + 异常类型。
- **设置页（P3-2 部分）**：诊断包说明版本号动态读取；失败面板/预览错误去堆栈。设置页仍为固定深色主题，完整浅色主题化留作后续。
- **未做/保留**：P1-1 Robolectric/插桩与真机矩阵（仓库无对应依赖与设备）、P1-3 词典直接 mmap APK 资产、P2-3 拆分 `ImeService`/裁剪 vendor、P2-5 仓库历史瘦身、P3-1 多 ABI/切换属性、P3-3 EngineExecutor 200ms 等待策略。

## 验证

- Rust：新增 scheme session 测试，全量 `cargo test --offline` 通过。
- Python：全量 `unittest discover -s tools -p 'test_*.py'` 通过；`check_dict_manifest.py`、`check_docs_consistency.py` 通过。
- Android：`./gradlew testDebugUnitTest assembleRelease`、`scripts/verify-all.sh`、签名/隐私/aapt2 门禁通过（见交付记录）。
