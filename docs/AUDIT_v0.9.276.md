# v0.9.276：液态玻璃（原生 Backdrop AGSL 透镜）升级

## 背景
用户问「液态玻璃有没有可以升级的地方」。逐段审计 `LiquidGlassShader` / `LiquidGlassEffect` / `NativeBackdrop` /
`CandidateBar` 展开态 Backdrop 链路，发现 4 个实打实可升级点（其中 2 个是渲染正确性缺陷）：

1. **tint 权重写成了 0xFF**：`TINT_COLOR = 0xFFF5F7FF`，而 `setColorUniform` 把 alpha 原样写入，shader 里
   `color = mix(color, tint.rgb, tint.a)` 等价于 `tint.rgb` —— 在支持 Android 17 QPR2 Backdrop 的设备上，
   展开候选网格的「液态透镜」会把模糊背景整块刷成不透明 #F5F7FF，折射/色散/菲涅尔/sheen 全部白做。
2. **边缘折射带固定 14px**：不随屏幕密度缩放，3x 屏只有 4.6dp（参考面板 19dp 圆角），边缘透镜带过窄。
3. **圆角按 `min(width,height)*0.18` 估算**：展开候选栏是宽扁面板，估算圆角偏大，透镜扭曲形状与面板圆角不符。
4. **展开态 Backdrop 在最终布局前建链**：`setExpanded()` 调 `updateNativeBackdrop()` 时视图还是折叠高度，
   shader 的 `viewSize/cornerRadius/sheen` 全按旧高度算，展开后比例错位；缺少 `onSizeChanged` 重建。

## 修改
### `LiquidGlassShader.kt`
- `TINT_COLOR`：`0xFFF5F7FF` → `0x14F5F7FF`（约 8% 白淡染色，backdrop 保持通透）；
- 新增 uniform `edgeBand`（边缘折射/菲涅尔带宽 px）；折射位移 `bandWidth * 0.30 * refraction * band`，
  取代固定 `7.0`；`band = 1 - smoothstep(0, max(edgeBand,1), -d)` 取代固定 14；
- 新增边缘内侧细高光唇线 `lip = (1 - smoothstep(0, 2.5, abs(d + 2.0))) * fresnel`，叠 `+ lip*0.22`，
  让玻璃边缘出现一条贴着圆角内侧的细亮边；保持全程无分支。

### `LiquidGlassEffect.kt`
- `buildChain` 增加 `cornerRadiusPx`、`edgeBandPx` 参数（缺省值兼容旧调用：短边 18% / max(14px, 短边 6%)）；
  设置 `UNIFORM_EDGE_BAND`；`prewarm` 也喂一次 `edgeBand=24`。

### `NativeBackdrop.kt`
- 按 `resources.displayMetrics.density` 计算 `cornerPx = 19dp * density`、`bandPx = 10dp * density`，
  传给 `buildChain`。

### `CandidateBar.kt`
- 重写 `onSizeChanged`：玻璃 + 展开态且尺寸变化时调用 `updateNativeBackdrop()`，用最终宽高重建 RenderEffect；
  折叠态/非玻璃不触发，避免热路径额外工作。

## 测试
- `LiquidGlassShaderTest`：必需 uniform 增加 `edgeBand`；新增 tint 权重断言（alpha 1..0x30）与 edgeBand 使用断言；
- 新增 `LiquidGlassUpgradeV09276Test`：edgeBand/lip/tint 权重、buildChain 新参数与预热、NativeBackdrop dp 换算、
  CandidateBar `onSizeChanged` 重建条件。

## 版本
- versionCode `316` → `317`，versionName `0.9.275` → `0.9.276`。
