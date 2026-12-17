# MiniIME 通宵自主优化 BACKLOG

项目：MiniIME（`com.example.miniime` / `.ImeService`），离线拼音 IME。
约束：不改包名/applicationId/IME ID/签名；不新增权限/联网；不记录用户输入；不升级大版本依赖；不改测试来通过；单轮 <200 行、可回滚。

## 状态
- [ ] R1 修复 lint 11 个 NewApi 严重错误（API 26 兼容守卫）
- [ ] R2 基线校验：scripts/verify-all.sh、JVM selftest 96、隐私检查 9/9
- [ ] R3 只读审计子代理结果整合：生命周期泄漏 / 主线程 IO / release 日志
- [ ] R4 日志脱敏与 release 关闭调试日志
- [ ] R5 InputConnection/监听器泄漏清理
- [ ] R6 候选/词典路径主线程 IO 检查与小改动
- [ ] R7 Gradle testDebugUnitTest 从 NO-SOURCE 补强为可执行单元测试（不修改原测试）
- [ ] R8 资源/可访问性/Jetifier 警告清理（ClickableViewAccessibility 等）
- [ ] R9 文档与 MORNING_REPORT.md

## 暂缓/禁止
- ONNX Runtime、mmap 分档、JNI 扁平 ByteArray（既有暂缓项）
- AGP/Gradle/Kotlin/Compose 大版本升级
- 真机 connectedDebugAndroidTest / 键盘冒烟（无 adb/设备，写入 BLOCKED.md）
