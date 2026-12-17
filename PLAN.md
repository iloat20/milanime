# 通宵优化 PLAN

时间基准：2026-12-18 00:18 CST 开始，停止点 07:00 CST。
循环：读 OPTIMIZATION_LOG/BACKLOG/BLOCKED → 基线 → 单点小改动（<200 行）→ 验证/回滚 → 更新日志 → 每 30 分钟 checkpoint → 连续 2 轮无量化收益换方向、连续 3 轮无实质进展收尾 → MORNING_REPORT.md。

## 基线（00:20）
- assembleDebug：成功，1m23s，debug APK 63,968,618 B
- testDebugUnitTest：BUILD SUCCESSFUL 但 NO-SOURCE（无 app/src/test）
- lintDebug：失败，11 errors（全部 NewApi，GlassBlurWindow.kt）+ 41 warnings
- TODO/FIXME：0
- adb/设备：无 → connected 测试记入 BLOCKED.md

## 轮次计划
1. R1：为 GlassBlurWindow.kt 加 API 26 兼容守卫，消除 11 个 lint error；验证 lintDebug。
2. R2：运行 verify-all.sh / JVM selftest / 隐私检查，确认无回归。
3. R3：整合只读子代理审计；挑选最高价值小改动（日志/泄漏/主线程 IO）。
4. R4+：按 BACKLOG 推进，每轮记录量化指标，无收益回滚/换方向。
5. 收尾：生成 MORNING_REPORT.md（指标对比、保留/回滚清单、BLOCKED、修改文件、设备测试说明）。

## 假设与回滚
- R1 假设：仅加 Build.VERSION.SDK_INT 守卫，不改变 API 31+ 设备行为；验证 lint errors 11→0 且 assembleDebug 成功；失败则 `git checkout --` 回滚该文件。

## 实际完成（约 00:55 收尾）
- R1 lint NewApi 11→0；R2 日志脱敏；R3 LocalPredictor 预热/跳过同版本解析；R4 剪贴板异步加载；R5 移除静态 Context 字段；R6 performClick；R7 旧系统备份排除；R8 文案资源化；R9 cutout API 30 守卫。
- 最终：lint errors 0 / warnings 31；selftest 96/96；privacy 9/9；Rust 4/4；device/connected BLOCKED。
- MORNING_REPORT.md 已生成。
