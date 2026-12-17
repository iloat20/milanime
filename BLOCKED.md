# BLOCKED

- 2026-12-18 00:20 CST：当前执行环境 vm 无 `adb`（`which adb` = no-adb），无 Android 设备/模拟器，`./gradlew :app:connectedDebugAndroidTest` 与真机键盘冒烟无法执行；不伪造通过，待用户提供设备/模拟器后验证。
- 真机 TalkBack、QPR2 Native Backdrop 视觉效果、真机触控延迟/内存受同样限制。
- 任何涉及包名/applicationId/IME ID/签名、联网/云输入、输入内容记录、大版本依赖升级的改动均不执行。
- 2026-12-18 00:55 CST：Gradle `testDebugUnitTest` 仍为 NO-SOURCE（app/src/test 缺失，离线缓存无 JUnit 依赖）；未擅自新增 test-only 依赖，需用户决策是否允许补充 JUnit 并将 scripts/selftest 96 项检查迁入 Gradle 单元测试。
- 审计发现 NeuralProofreader.suggest / SwipeDecoder.decode 仍在主线程对最多 12,000 词线性扫描，异步化会改变空格/滑行同步出候选语义，暂缓并待用户确认。
