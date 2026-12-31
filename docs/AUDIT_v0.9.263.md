# v0.9.263 结构化评估遗留项：Robolectric 平台矩阵测试（P1-1）

## 1. 测试依赖与运行环境

- `app/build.gradle.kts`：新增仅测试期依赖 `testImplementation("org.robolectric:robolectric:4.18.1")`，不进入 APK；开启 `testOptions.unitTests.isIncludeAndroidResources = true`，使 Robolectric 加载真实 manifest/资源。
- `settings.gradle.kts`：依赖仓库顺序调整为 `google()` → `mavenCentral()` → Google Maven Central 镜像；实测共享出口直连 Maven Central 大文件稳定，镜像仅作回退，避免 Robolectric 运行时大包下载长时间无响应。
- `scripts/check-privacy.sh`：主依赖白名单仍只允许 TFLite，Robolectric 归类为测试期依赖（不参与 APK 依赖白名单）；提示文案同步。
- `scripts/verify-all.sh`：新增 Robolectric 版本与矩阵测试接入校验。

## 2. 平台矩阵用例

- 新增 `PlatformMatrixRobolectricTest`（`@RunWith(RobolectricTestRunner)`，`@Config(sdk = [26, 34])`，共 6 个用例）：
  - Android 26（minSdk）与 Android 34（现代系统）两档运行时；
  - `Prefs`：默认值、候选数/高度/底色不透明度/模糊半径边界夹紧、模糊音开关 round-trip；
  - `TypedHistoryStore` / `LocalPredictor`：真实 SharedPreferences 落盘、flush 后新实例重载、连续词对学习按频次排序；
  - `ImeTextController`：在真实 `BaseInputConnection` + `TextView` 上验证 `commitText` 上屏、选区回声预期（cursor/length）、`lastCommittedToken` 与 64 字符上下文维护，以及成对标点按会话代次接受/忽略。

## 3. 未做项

- 真机/模拟器仪器化测试（当前环境无 Android 设备；Robolectric 已覆盖 API 26/34 主线程平台组件与 InputConnection 路径）。
- P1-3 词典直接 mmap APK 资产、P2-3 `ImeService` 其余子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（360 个 JVM/Robolectric 单测，其中平台矩阵 6 项）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 304 / versionName 0.9.263）通过。
