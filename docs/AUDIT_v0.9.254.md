# v0.9.254 结构化评估报告遗留项深化

针对 2026-12-31 评估报告中 v0.9.253 尚未处理的 P1/P2/P3 项，继续从底层机制收敛：

## 1. 引擎执行器不再阻塞调用线程（P3-3）

- `EngineExecutor.ENGINE_QUEUE_CAPACITY` 256 → 512；队列满时拒绝处理器不再等待 200ms，直接抛 `RejectedExecutionException` 并累计 `rejectedCount()`；同线程嵌套提交仍直接在当前引擎线程执行，避免自我阻塞死锁。
- 保持有界队列、严格 FIFO、任务绝不在调用线程执行；主线程在极端积压时不再被 200ms 自旋拖住。
- `EngineExecutorTest` 改为断言队列满拒绝耗时 <100ms、拒绝计数递增、排空后 FIFO 顺序与线程归属不变。

## 2. 词库代次只读副本硬链接去重（P1-3 存储部分）

- 新增 `GenerationLinker`：在 `NativeBridge.prepare()` 成功后，把 `filesDir/msime/user/dictionaries/<content_id>/` 下的 `msime-pinyin.qj`、`msime-nextword.bin`、`msime-bigram.bin`、`msime-trigram.bin`（合计 45,441,101 B）通过 `Files.createLink` 临时硬链接 + 原子改名替换为指向 `filesDir/dict` 的硬链接。
- 内容、大小与读取路径语义不变；已链接跳过（幂等）；硬链接不可用（ROM/文件系统限制）时静默保留原副本，不影响启动。`DictInstaller` 后续升级按原子替换写新 inode，旧代次硬链接仍保持旧内容直到切代清理。
- 新增 JVM 单测 `GenerationLinkerTest` 锁定白名单、硬链接同 inode、幂等性与主词库不被替换。

## 3. 原子替换降级窗口（P3-3）

- `DictInstaller.replaceAtomically` 在 Java NIO 均失败时，由「删除目标再 rename」改为「旧目标改名 `.bak` → 新文件就位 → 删除 `.bak`」；新文件就位失败或异常时立即把 `.bak` 恢复回目标，避免目标缺失与不可恢复。
- 新增 `DictInstallerReplaceTest` 覆盖正常替换与源文件缺失时旧目标不被破坏。

## 4. 输入法切换声明（P3-1）

- `res/xml/method.xml` 与 `res/xml-v30/method.xml` 的 `android:supportsSwitchingToNextInputMethod` 由 `false` 改为 `true`（此前系统不会向米兰键盘提供切换到下一个输入法的入口）。

## 5. 设置页深浅色适配与错误页脱敏（P3-2 补正）

- 新增 `SettingsPalette` + `values/colors.xml` / `values-night/colors.xml` / `values-night/styles.xml`；设置页全部原硬编码色号改为调色板，跟随系统深浅色；浅色使用浅底深字与浅色系统栏图标，深色保持原外观。
- 修正 v0.9.253 遗漏：`showFallbackError` 不再拼接 `Throwable.message` 与 `stackTrace`，只显示异常类名与可读处理建议；`ImeService` 三处 Toast 也不再直接展示异常 message。

## 6. Native 诊断计数进入诊断 ZIP（P2-4）

- Rust 新增 `engine::diagnostic_lines()` 与 JNI `NativeBridge.diagnosticStats()`（JNI 导出 28→29）：输出快照缓存命中/全量刷新、句模型缓存命中/未命中/入队/丢弃/推理耗时、`usage_write_dropped`、热路径三段耗时与 vendor 11 段累计耗时，全部为 `key=value` 计数，不含输入内容。
- `ImeService` 在引擎线程（init 成功、离开输入框 reset、内存回收、销毁前）刷新 `NativeRuntimeStats`；设置页导出诊断 ZIP 新增 `native-stats.txt` 并更新 README 说明。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P2-3 拆分 `ImeService`/vendor 裁剪、P2-5 仓库历史瘦身、P3-1 多 ABI：本轮未改动，保留为后续架构项。

## 验证

- Rust：`cargo test --offline` 全量通过（新增 `diagnostic_lines_include_cache_drop_and_stage_counters`）；`scripts/build-rust.sh` 重新生成 `libmilanime.so`（8,614,064 B，SHA-256 `e1c5f95cab32be0de9f84b9e605a8bf3b4bb1155b550a6eb05c96d30321898af`），源码指纹一致。
- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（323 个 JVM 单测，新增 `GenerationLinkerTest`、`DictInstallerReplaceTest`，更新 `EngineExecutorTest`）；`scripts/verify-all.sh` 全部 OK（含 41 项 JVM 逻辑自测、78 项 Python 单测）；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 295 / versionName 0.9.254）通过。
- 交付 APK：42,612,956 B，SHA-256 `acf7a2d445c903c78b76c2e0ba11563f86a9eac4370a68910a598052ea00a4f7`。
