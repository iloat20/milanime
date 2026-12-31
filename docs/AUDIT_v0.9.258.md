# v0.9.258 结构化评估遗留项：拆分 ImeAppearanceController

## 1. 外观与窗口避让子系统迁出（P2-3 续）

- 新增 `ImeAppearanceController.kt`（ 行），把 `ImeService` 中与输入/引擎无关的外观和窗口避让逻辑整体移出：
  - 深浅色模式 `darkTheme/glassEnabled`、`systemNightMode`、`onConfigurationChanged` 切换皮肤、`panelColor/panelDrawable/applyAppearance`（含 `GlassSettingsPolicy` 与键盘配色）；
  - 真毛玻璃子窗口 `GlassBlurWindow` 的创建、定位、可见性、帧时间降级与全屏防御（`syncGlassBlur`）；键盘显示后延迟同步、隐藏时取消并复位为实色/半透明兜底；
  - 输入视图绑定：insets 监听 + `InsetsRefreshGate` 动画门控 + `ImeInsetsAnimationCompat` + decor 布局监听 + 底部导航栏避让（`bindInputView/updateBottomPadding/legacyNavigationBarHeightPx`）；
  - 外观偏好广播 `ACTION_GLASS_PREFS_CHANGED` 的注册（仅应用内、不导出）与销毁清理、`GlassBlurWindow.dispose()`、监听解绑。
- 通过 `Host` 接口回连服务（Context、销毁态、inputView、imeWindow、刷新偏好缓存、设置剪贴板深色模式、主线程调度、日志）。
- `ImeService` 只保留 `darkTheme` / `syncGlassBlur()` 两个薄委托、`onConfigurationChanged/onWindowShown/onWindowHidden/onDestroy` 生命周期桥接与 `clearCorrectionState` 等既有委托；`ImeService` 3022→ 行（较 v0.9.254 的 3262 行累计减少 3262 行）。

## 2. 测试

- 新增 `ImeAppearanceDelegationSourceTest`：锁定旧字段/方法不再留在 `ImeService`，控制器持有面板策略、毛玻璃子窗口、insets 动画门控、广播注册/注销与销毁释放；生命周期回调仍由服务桥接并委托。
- `Ios27KeyboardPaletteTest` 的 `LIGHT_PLATTER_RGB` 断言迁到外观控制器；`LifecycleCleanupSourceTest` 的隐藏清理断言改为 `appearanceController.cancelGlassSync()` 并检查控制器内的 `removeMainCallbacks`。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（336 个 JVM 单测）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项、aapt2 badging（`com.milanime` versionCode 299 / versionName 0.9.258）通过。
