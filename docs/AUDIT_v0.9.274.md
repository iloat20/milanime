# v0.9.274：玻璃面板 UI 升级与性能优化

## 背景
用户提出「玻璃面板能不能再 UI 升级或者性能提升」。在 v0.9.273（浅色透明磨砂）基础上，本轮同时落两件事：
键帽材质再打磨（受光感）+ 把已有帧耗时降级链真正覆盖到系统背景模糊，并去掉一处无谓的整键盘重烘焙。

## UI 升级
### 键帽顶部镜面高光（`KeyboardView.drawGlassKeySheen`）
- 在原有半透明键帽底之上，叠加一层自键帽上沿向下 55% 键高渐隐到透明的白色顶光：
  深色 `DARK_GLASS_KEY_SHEEN_TOP 0x1FFFFFFF`（约 12% 白），浅色 `LIGHT_GLASS_KEY_SHEEN_TOP 0x4DFFFFFF`（约 30% 白）。
- 半透明键帽因此出现「上亮下透」的受光/厚度层次，而不是一块平涂色；底/顶光都裁在键帽圆角内。
- 普通键在静态玻璃层烘焙时一次画完；动作键（发送/换行）与 Shift 动态绘制前查 `glassSheenShaders`
  缓存命中，热路径零 shader 分配；禁用态动作键保持不加高光。

## 性能提升
### 1. 降级档位联动毛玻璃子窗口（`GlassBlurWindow` + `GlassSettingsPolicy.degradedBlurRadiusPx`）
- 此前 `GlassBlurWindow.setDegradeLevel` 只记录档位，帧耗时超预算时系统跨窗口模糊半径始终不变。
- 现在按 `GlassPerfBridge` 档位缩放有效模糊半径：NORMAL = 用户设置值，REDUCED = 60%，OFF = 35%，
  下限 `MIN_DEGRADED_BLUR_PX (12px)`（0 仍为 0，配置值本身低于下限时不放大）；`apply()` 改设有效半径，
  档位变化立即 `refresh()` 生效。`ImeAppearanceController` 在 init 注册 `GlassPerfBridge.addOnLevelChanged`，
  `dispose()` 注销（`GlassPerfBridge.removeOnLevelChanged`），避免服务重建后监听堆积。

### 2. 去掉透明度滑杆触发的整键盘玻璃层重烘焙（`KeyboardView.ensureGlassLayer`）
- 玻璃层内容只由尺寸/页面/Shift/Caps/自动大写/中英/深浅色决定，与 `glassOpacity` 无关
  （键帽色为 `DARK_GLASS_KEY_FILL` / `LIGHT_GLASS_KEY_FILL` 常量）；移除签名里的 `glassSigOpacity`，
  拖动背景不透明度滑杆不再整键盘 ARGB_8888 位图重绘 + 逐键软投影重算。

### 3. 投影模糊滤镜复用
- `drawGlassBody` 每键原本新建 `BlurMaskFilter(2.2dp)`；改为 `glassShadowFilter` 惰性单例，
  烘焙时仅重复 `setMaskFilter`，减少一次性对象分配。

## 测试
- 新增 `GlassPanelPolishV09274Test`：降级半径映射（NORMAL/REDUCED/OFF/下限/0/封顶）、
  毛玻璃子窗口与外观控制器的监听接线与注销、键帽顶光常量与绘制接线、玻璃层签名不再含 `glassSigOpacity`。
- `TypingSmoothnessV09134SourceTest` 更新：模糊仍不随打字切换，但半径由 `degradedBlurRadiusPx` 计算后传入
  `window.setBackgroundBlurRadius(effective)`。

## 版本
- versionCode `314` → `315`，versionName `0.9.273` → `0.9.274`。
