# OPTIMIZATION_LOG

## 基线 2026-12-18 00:20 CST
- 命令：`./gradlew :app:assembleDebug` / `:app:testDebugUnitTest` / `:app:lintDebug`
- assembleDebug：SUCCESS，1m23s，APK 63,968,618 B
- testDebugUnitTest：SUCCESS 但 NO-SOURCE
- lintDebug：FAILED，11 errors + 41 warnings（11 errors 均为 NewApi，位于 GlassBlurWindow.kt）
- TODO/FIXME：0；adb：不可用
- 结论：建立基线，进入 R1 修复 lint 严重错误。

## R1 2026-12-18 00:23–00:26 CST — 修复 lint NewApi 严重错误
- 问题：lintDebug 失败，11 个 NewApi error 全在 GlassBlurWindow.kt（API 28/30/31 调用直接暴露给 minSdk 26）。
- 假设：加 Build.VERSION.SDK_INT 守卫后 lint errors 11→0，API 31+ 毛玻璃行为不变，低版本安全回退透明玻璃。
- 改动：GlassBlurWindow.kt 仅加版本守卫（ensureAvailability/unregisterAvailability/setDecorFitsSystemWindows/layoutInDisplayCutoutMode/setFitInsetsTypes/setBackgroundBlurRadius），+28/-11。
- 验证：`./gradlew :app:lintDebug --console=plain --no-daemon` → BUILD SUCCESSFUL；errors 0，warnings 41。
- 指标：lint errors 11 → 0；lint warnings 41 → 41；未新增依赖/权限。
- 结论：保留。风险：低（API 31+ 原路径不变，低版本此前会潜在崩溃）。
