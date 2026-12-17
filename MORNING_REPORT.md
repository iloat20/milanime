# MiniIME 自主优化 MORNING_REPORT

执行时间：2026-12-18 00:18–00:55 CST（Asia/Shanghai）
收尾说明：在约 00:55 达到停止条件「高优先级优化项完成且指标达标」，同时真机相关验证均因无设备 BLOCKED，未继续做高风险改动；未运行到 07:00。
所有改动均未触碰包名/applicationId（`com.example.miniime`）、IME Service（`.ImeService`）、IME ID、签名配置、权限、联网能力、版本号（versionCode 97 / versionName 0.9.55），未升级 AGP/Gradle/Kotlin/Compose 依赖。

## 1. 优化前后关键指标对比

| 指标 | 优化前（基线） | 优化后（最终） | 变化 |
|---|---|---|---|
| `assembleDebug` | BUILD SUCCESSFUL（1m23s） | BUILD SUCCESSFUL（最终联合构建 2m34s，含 debug/release/test） | 保持成功 |
| debug APK 大小 | 63,968,618 B | 64,141,305 B | +172,687 B（未 minify 的 debug 包，代码小幅增加） |
| release APK 大小 | 53,557,743 B | 53,559,435 B | +1,692 B（R8 压缩后几乎不变） |
| `testDebugUnitTest` | BUILD SUCCESSFUL 但 NO-SOURCE | BUILD SUCCESSFUL 但 NO-SOURCE | 无 app/src/test；离线缓存无 JUnit，未改依赖 |
| lintDebug 结果 | FAILED：11 errors，41 warnings | BUILD SUCCESSFUL：0 errors，31 warnings | errors 11 → 0，warnings 41 → 31 |
| JVM 逻辑自测（`scripts/run-selftest.sh`） | 96 checks passed | 96 checks passed | 96/96 保持通过 |
| Rust 单测 (`cargo test --offline`) | 4 passed | 4 passed | 4/4 保持通过 |
| `scripts/check-privacy.sh` | 历史 9/9 | 9/9 全部 OK | 保持通过 |
| `scripts/verify-all.sh` | 全 OK | 全 OK | 保持通过 |
| TODO/FIXME 数量 | 0 | 0 | 无新增 |
| 源码中用户输入内容日志点 | 按键/上屏/剪贴板/未知按键共 4+ 处 | 0（仅记长度/字符数） | 4 → 0 |
| `onCreate` 主线程剪贴板 JSON/SP 读取 | 1 处 | 0（initWorker 后台读取） | 1 → 0 |
| 切输入框时 LocalPredictor 词对解析 | 每次最多 600 条（首次构造+reload 重复） | 同版本 0 条，首次加载移入后台预热 | 600 条/次 → 0 |
| StaticFieldLeak lint 警告 | 1 | 0 | 1 → 0 |
| ClickableViewAccessibility lint 警告 | 2 | 0 | 2 → 0 |
| SetTextI18n lint 警告 | 4 | 0 | 4 → 0 |
| InlinedApi lint 警告 | 2 | 0 | 2 → 0 |
| DataExtractionRules lint 警告 | 1 | 0 | 1 → 0 |

未能量化（无 adb/设备）：输入视图启动耗时、按键到候选刷新耗时、真机内存占用、崩溃/ANR 记录；未伪造数据。

## 2. 保留的改动清单与验证结果

1. **R1 `b7e9650` — GlassBlurWindow minSdk 26 API 守卫**
   - 为 API 28/30/31 调用加 `Build.VERSION.SDK_INT` 守卫，低版本安全回退透明玻璃。
   - 验证：`:app:lintDebug` SUCCESS；lint errors 11 → 0。
2. **R2 `093227d` — 日志脱敏**
   - `ImeService.kt` 按键入队、未知按键、上屏、剪贴板上屏日志只记录长度/字符数，不记录原文。
   - 验证：`assembleDebug` SUCCESS；`verify-all.sh` OK。
3. **R3 `17f3569` — LocalPredictor 后台预热与跳过同版本重复解析**
   - `initWorker` 预热 `localPredictor`；`onStartInput` 仅在已初始化时轻量 reload；版本未变直接清缓存返回。
   - 验证：`assembleDebug` SUCCESS；`verify-all.sh` OK、selftest 96/96。
4. **R4 `5d28c79` — 剪贴板历史异步加载**
   - `ClipboardStore.load` 移到 `initWorker`；加载完成前跳过 `captureClipboard`，避免空列表覆盖旧历史；按 generation 防止设置页清空竞争。
   - 验证：`assembleDebug :app:lintDebug` SUCCESS；lint errors 0。
5. **R5 `226febb` — NeuralProofreader 静态单例不再持有 Context 字段**
   - 构造参数仅用于初始化词表，移除 `private val context` 字段；`loadWords(context)` 使用 applicationContext。
   - 验证：`assembleDebug :app:lintDebug` SUCCESS；warnings 41 → 40，StaticFieldLeak 消失。
6. **R6 `da69b77` — CandidateBar / KeyboardView 可访问性 performClick**
   - 两个自绘 View 实现 `performClick()`，候选栏正常抬起与键盘 `ACTION_UP` 时调用。
   - 验证：`lintDebug` SUCCESS；warnings 40 → 38，ClickableViewAccessibility 2 → 0。
7. **R7 `93782e7` — Android 8–11 备份排除规则**
   - 新增 `res/xml/backup_rules.xml`，Manifest 增加 `android:fullBackupContent`，与 `dataExtractionRules` 对齐，旧系统同样排除全部私有数据备份。
   - 验证：`lintDebug` SUCCESS；warnings 38 → 37，DataExtractionRules 消失。
8. **R8 `498c4dd` — 设置页文案资源化**
   - `strings.xml` 新增 3 条占位符/文案资源，SettingsActivity 4 处 `getString` 替换硬编码拼接。
   - 验证：`lintDebug` SUCCESS；warnings 37 → 33，SetTextI18n 4 → 0。
9. **R9 `5d0e686` — layoutInDisplayCutoutMode 常量守卫提升到 API 30**
   - `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` 要求 API 30，守卫由 P 改为 R。
   - 验证：`lintDebug` SUCCESS；warnings 33 → 31，InlinedApi 2 → 0。
10. **最终验证（R10）**
    - `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease --console=plain --no-daemon` → BUILD SUCCESSFUL（2m34s；testDebugUnitTest NO-SOURCE）。
    - `./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk` → 9 项全部 OK。
    - `./scripts/run-selftest.sh` → 96 checks passed。
    - `./scripts/verify-all.sh` → 全部 OK（零网络门禁、最低权限、无 ONNX、JNI 对齐、SDK37.2 Backdrop、词典版本一致、Rust 4/4、JVM 96/96）。
    - 最终 APK SHA256：debug `5033b82af59241e0b5251d9fa404704936acf2c1f6f6405deca2030d0c89d1bc`；release `4d83fb6cf69ff5e0c449320dd9b01c6ada04b8ed7c6b1dfdb5abb6b8367802ed`。

### 子代理使用
- 通过只读审计子代理并行审计了 ImeService/KeyboardView/CandidateBar/OfflineVoiceInput/ClipboardPanel/SettingsActivity 的生命周期泄漏、主线程 IO 与日志；其结论（LocalPredictor.reload/flush 主线程 SP、ClipboardStore.load 主线程磁盘读取、日志内容风险等）已用于 R2/R3/R4，审计结束后已清理子代理。

## 3. 回滚的改动及原因
- 无已提交后回滚的改动；R1–R9 验证通过后均保留。
- R7 首次编写 `backup_rules.xml` 时误加 `domain="cache"`，触发 lint `FullBackupContent` error；在同一轮提交前修正为合法 domain（root/file/database/sharedpref/external），失败版本未提交、未保留。
- 未通过修改测试来让测试通过；未修改既有测试文件。

## 4. BLOCKED 列表与需要决策的问题
1. **无 adb / Android 设备 / 模拟器**（`which adb` 不可用）：`./gradlew :app:connectedDebugAndroidTest` 与键盘冒烟测试未执行，不伪造通过；真机 TalkBack、QPR2 Native Backdrop 视觉、触控延迟、内存占用同样无法验证。详见 `BLOCKED.md`。
2. **`testDebugUnitTest` 仍为 NO-SOURCE**：项目无 `app/src/test`，且当前离线 Gradle 缓存未发现 JUnit jar；未擅自新增 testImplementation 依赖或改写测试框架。需要你决策：是否允许新增 test-only JUnit 依赖（可能需联网下载）并把 `scripts/selftest/RankerSelfTest.java` 的 96 项检查迁入 Gradle 单元测试。
3. **审计剩余的纯主线程计算项**：`NeuralProofreader.suggest()` 与 `SwipeDecoder.decode()` 在英文空格/滑行时会对最多 12,000 词做线性扫描（已使用有界 DP、复用缓冲、LRU 缓存/预热，但仍在主线程执行）。异步化会改变「空格后立即改写/滑行后立即出候选」的同步语义，需要你确认是否接受异步候选刷新后再做。
4. `LocalPredictor.flush()` 在 `onFinishInput/onDestroy` 仍会在主线程组装最多 600 条词对字符串集并 `apply()` 写 SharedPreferences；影响较小但属于剩余主线程写路径，需权衡是否引入后台持久化队列。

## 5. 风险、未完成项与建议下一步
- 风险：
  - R6 `performClick()` 只发送标准无障碍点击事件，无 OnClickListener，不改变输入逻辑；但真机 TalkBack 体验未验证。
  - R4 剪贴板异步加载期间（通常数毫秒）不捕获新复制内容；加载完成后会 refresh 面板，旧历史不会被空列表覆盖；仍需真机验证「启动后立刻打开剪贴板」场景。
  - R3 LocalPredictor 后台预热与主线程共用 Lazy 锁，首次极短窗口内主线程可能等待后台初始化完成（< 数毫秒级）；学习版本变化仍走完整重载。
  - Debug APK 因未压缩且代码增加略增 172 KB；release 仅 +1.7 KB。
- 未完成项：
  - 真机 connected 测试、键盘冒烟、输入延迟/内存实测、TalkBack/QPR2 视觉验收。
  - Gradle 单元测试从 NO-SOURCE 变为可执行测试。
  - 其余 lint 警告 31 条：UseKtx 23（建议性，需 core-ktx 或手动）、RtlHardcoded 2、InternalInsetResource/DiscouragedApi 2（导航栏反射高度，改 WindowInsets 需真机验证）、GradleDependency 1（按要求不升级）、ChromeOsAbiSupport 1（仅 arm64 设计）、MissingApplicationIcon 1（极简无桌面图标设计）。
- 建议下一步（需设备/你确认后）：
  1. 在真机安装最终 release APK，执行 connectedDebugAndroidTest/键盘冒烟、输入延迟与内存采样、TalkBack 检查。
  2. 决策是否新增 test-only JUnit 依赖，落地 Gradle 可执行单元测试。
  3. 决策是否将 NeuralProofreader/SwipeDecoder 异步化，以及 LocalPredictor flush 后台化。
  4. 若继续 warning 清理，优先评估 WindowInsets 替代 `navigation_bar_height` 反射（需真机验证底部避让不回归）。

## 6. 修改过的文件清单
- 新增文档：`OPTIMIZATION_LOG.md`、`BACKLOG.md`、`BLOCKED.md`、`PLAN.md`、`MORNING_REPORT.md`
- 新增资源：`app/src/main/res/xml/backup_rules.xml`
- 修改：`app/src/main/AndroidManifest.xml`
- 修改：`app/src/main/java/com/example/miniime/GlassBlurWindow.kt`
- 修改：`app/src/main/java/com/example/miniime/ImeService.kt`
- 修改：`app/src/main/java/com/example/miniime/LocalPredictor.kt`
- 修改：`app/src/main/java/com/example/miniime/NeuralProofreader.kt`
- 修改：`app/src/main/java/com/example/miniime/CandidateBar.kt`
- 修改：`app/src/main/java/com/example/miniime/KeyboardView.kt`
- 修改：`app/src/main/java/com/example/miniime/SettingsActivity.kt`
- 修改：`app/src/main/res/values/strings.xml`

未修改：包名/applicationId、IME ID、签名配置、versionCode/versionName、权限声明、Gradle 依赖版本、任何既有测试文件、用户词典/设置/数据库。

## 7. 设备测试与键盘冒烟测试
- `./gradlew :app:connectedDebugAndroidTest`：**未执行**（当前环境无 adb、无设备/模拟器，已写入 `BLOCKED.md`，不伪造通过）。
- 真机键盘冒烟测试：**未执行**（同上，BLOCKED）。
- 仅执行了主机侧验证：assembleDebug、assembleRelease、testDebugUnitTest（NO-SOURCE）、lintDebug、verify-all.sh、JVM selftest 96/96、check-privacy.sh 9/9。
