# v0.9.277 审计：液态玻璃 P0 升级（官方 API 优先）

## 范围
在 v0.9.276 基础上按「最新液态玻璃技术」差距清单实施 P0 三项 + P1 自适应 tint；
不引入任何第三方依赖（Haze / Cloudy 均为 Compose 库，本项目为原生 View + Canvas 自绘且依赖白名单门禁保留原样），
全部基于官方 Android 17 QPR2 原生 Backdrop（`View.setBackdropRenderEffect`）+ AGSL `RuntimeShader` + Canvas 自绘。

## 改动

### 1. 透镜前级模糊与面板模糊解耦（P0）
- `GlassSettingsPolicy`：新增 `LENS_MAX_BLUR_DP = 12f`、`LENS_BAND_FRACTION = 0.06f`、`lensBlurPx(radiusPx, density)`、`lensBandPx(w, h, density, dpBand)`。
- `NativeBackdrop.applyLiquidGlass`：Backdrop 链模糊半径改用 `GlassSettingsPolicy.lensBlurPx(radiusPx, dm.density)`（用户设置最高 150px≈50dp 不再把折射细节糊成色块）；折射带宽度改用 `lensBandPx`（10dp 与视图短边 6% 取大）；`GlassPerfBridge.register` 登记轻模糊半径，降级重放使用同一半径。

### 2. 真透镜位移 + 凸透镜放大（P0）
- `LiquidGlassShader`：
  - 新增 uniform `lensMagnify`；
  - 折射剖面 `bandProfile = band * band`，`refrPx = bandWidth * 0.30 * refraction * bandProfile`（边缘最强、向内部二次衰减）；
  - 凸透镜放大 `zoom = 1.0 - lensMagnify * refraction * (0.35 + 0.65 * band)`，采样点 `src = halfSize + p * zoom + refr`，色散围绕原始 `xy` 做 `delta = src - xy` 的三通道偏移；
  - 无分支约束保持（只用 smoothstep/clamp/mix）。
- `GlassEffectParams` 新增 `lensMagnify`：NORMAL 0.035 / REDUCED 0.015 / OFF 0；`LiquidGlassEffect.prewarm` 与 `buildChain` 设置该 uniform。

### 3. 自适应 tint（P1）
- 着色器复用已采到的 `base` 计算亮度 `dot(base, half3(0.299, 0.587, 0.114))`，`adapt = smoothstep(0.30, 0.85, lum)`，`tintA = clamp(tint.a * mix(0.65, 1.45, adapt), 0, 1)`；背景越亮略多压白保证深色候选字对比，背景越暗更通透。不增加采样次数。

### 4. 交互式玻璃高光（P0）
- 新增 `GlassTouchGlow.kt`：`GlassTouchGlowPolicy`（RADIUS_DP 64、DARK_ALPHA 46、LIGHT_ALPHA 34）+ `GlassTouchGlow`（RadialGradient 只创建一次，跟随触点只更新 Matrix 平移与画笔 alpha，零 shader 重建、零渲染链重建）。
- `KeyboardView`：新增 `ptrX/ptrY` 记录每指当前坐标；`drawPressedFeedback` 在按下键帽内裁剪圆角并叠跟随触点的柔光（与按压动画开关无关）；ACITON_MOVE 仅在玻璃模式下刷新按下键脏区。
- `CandidateBar`：新增 `glowX/glowY/glowActive`；展开网格按下候选格与按下工具圆钮内裁剪叠高光；MOVE 只刷新当前按下槽位小矩形。

## 测试
- 更新 `LiquidGlassShaderTest`（新增 `lensMagnify` uniform 必需项与强度项）、`LiquidGlassUpgradeV09276Test`（折射公式改为 `bandProfile`）。
- 新增 `LiquidGlassUpgradeV09277Test`：轻模糊封顶、短边比例折射带、真透镜剖面与放大、自适应 tint、交互高光策略与接线。
