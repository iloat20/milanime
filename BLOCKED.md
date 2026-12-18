# BLOCKED

- 2026-12-18 00:20 CST：当前执行环境 vm 无 `adb`（`which adb` = no-adb），无 Android 设备/模拟器，`./gradlew :app:connectedDebugAndroidTest` 与真机键盘冒烟无法执行；不伪造通过，待用户提供设备/模拟器后验证。
- 真机 TalkBack、QPR2 Native Backdrop 视觉效果、真机触控延迟/内存受同样限制。
- 任何涉及包名/applicationId/IME ID/签名、联网/云输入、输入内容记录、大版本依赖升级的改动均不执行。

## 已自主决策、不再作为阻塞项
- 不新增 test-only JUnit 依赖（离线缓存无 JUnit）；`testDebugUnitTest` 保持 NO-SOURCE，继续以 scripts/run-selftest.sh 96 项作为 JVM 门禁。
- NeuralProofreader/SwipeDecoder 保持同步语义，不异步化；已通过 R13 消除主线程 lazy 锁等待，未就绪时降级跳过。
- 剪贴板仅在键盘可见时采集，保留应用私有 SharedPreferences（已排除备份），不做加密迁移。
- logv 保持 const false，模板已脱敏；不开启 BuildConfig。
- NativeBridge.pruneLearning/resetNativeLearning 受 Rust thread_local 约束，保持主线程。
