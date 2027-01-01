# v0.9.278 审计：AGSL 表面级交互高光（官方 RuntimeShader uniform 实时驱动）

## 动机
v0.9.277 的交互式玻璃高光用 Canvas 在每个按下元素内裁剪绘制；展开候选栏是多格共用的整块玻璃面板，
单格裁剪光斑不像「一整块玻璃跟着手指反光」。本轮把展开态交互高光升级到 AGSL 着色器层面：
整块玻璃表面连续受光，且遵循官方 API 的最佳实践——RenderEffect 只构建一次，触控只更新 RuntimeShader uniform。

## 改动

### 1. 着色器（`LiquidGlassShader`）
- 新增 uniform `touchPoint`（float2，视图归一化 UV 0..1）、`touchStrength`（float 0..1）。
- 主体新增：
  - `touchDist = length(uv - touchPoint)`
  - `touchSpot = (1 - smoothstep(0, 0.42, touchDist)) * touchStrength`，再平方收束光斑；
  - 并入最终高光 `fres*0.35 + lip*0.22 + sheenLine*0.5 + touchSpot*0.35`。
- 保持无分支约束；`touchStrength=0` 时完全不贡献。

### 2. 渲染链句柄（`LiquidGlassEffect`）
- 新增 `ChainHandle(effect, shader)` 与 `setTouch(u, v, strength)`：只调用 `setFloatUniform`，不重建 RenderEffect、不重新解析着色器。
- 新增 `buildChainHandle(...)`；旧 `buildChain(...)` 委托为 `buildChainHandle(...)?.effect` 保持签名兼容。
- `prewarm` 与 `buildChainHandle` 默认设置 `touchPoint=(0.5,0.5)`、`touchStrength=0`。

### 3. Backdrop 桥接（`NativeBackdrop`）
- `WeakHashMap<View, ChainHandle>` 保存已挂 shader 链的视图；`applyLiquidGlass` 改用 `buildChainHandle` 并在成功后登记；`clear` 同步移除。
- 新增 `setTouch(view, x, y, strength)`：px → 归一化 UV（clamp 0..1），命中句柄返回 true（调用方 invalidate 生效），无句柄（兜底纯模糊/不支持 QPR2）返回 false。

### 4. 候选栏接线（`CandidateBar`）
- 新增 `updateShaderTouch(x, y, strength, force)`：仅展开 + 玻璃 + Backdrop 已生效时有效；触点移动 ≥ `SHADER_TOUCH_STEP_DP = 8dp` 才写 uniform 并整栏 invalidate（节流）；`force=true` 用于按下点亮（strength=1）与抬手清除（strength=0）。
- ACTION_DOWN / ACTION_MOVE / ACTION_UP / ACTION_CANCEL 接入；`updateNativeBackdrop` 在 APPLY/CLEAR 时重置触点缓存，避免旧坐标残留。
- `drawGridCell` 的 Canvas 格子高光保留为 `!backdropApplied` 时的兜底（老系统 / 兜底纯模糊链）；工具圆钮仍用 Canvas 高光。

## 测试
- 更新 `LiquidGlassShaderTest`（新增 `touchPoint/touchStrength` uniform 必需项）、`LiquidGlassUpgradeV09277Test`（`buildChainHandle` 调用）。
- 新增 `LiquidGlassUpgradeV09278Test`：着色器连续触点高光、ChainHandle 只改 uniform、NativeBackdrop 归一化与句柄清理、候选栏节流与兜底路径。
