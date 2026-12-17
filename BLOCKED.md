# BLOCKED

- 2026-12-18 00:20 CST：当前执行环境 vm 无 `adb`（`which adb` = no-adb），无 Android 设备/模拟器，`./gradlew :app:connectedDebugAndroidTest` 与真机键盘冒烟无法执行；不伪造通过，待用户提供设备/模拟器后验证。
- 真机 TalkBack、QPR2 Native Backdrop 视觉效果、真机触控延迟/内存受同样限制。
- 任何涉及包名/applicationId/IME ID/签名、联网/云输入、输入内容记录、大版本依赖升级的改动均不执行。
