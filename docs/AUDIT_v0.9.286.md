# v0.9.286 审计：静默失败与被兜底吞掉的问题

## 1. 背景

v0.9.285 通过模拟器黑盒实测抓到 AGSL 液态透镜因 `tint` uniform 抛异常而被 `catch` 静默降级的问题。随后继续以「静态 `catch` 审计 + 模拟器黑盒」检查同类静默失败。

## 2. 实测发现：零高诊断条误报并顶高面板

- 在 `bbapi34`（API 34 / x86_64）对 v0.9.285 输入 `nihoa` 时，候选栏与键区之间出现一条红底诊断文本：
  **「键盘高度测量异常：键盘被量为 0 高」**，且该行参与 `contentCol` 布局，把键盘整体顶高/下移。
- 根因：`NativeInputView.onMeasure()` 只要某次 `measuredHeight < floor` 且此刻 `keyboard.height == 0`（首次测量/过渡布局的常态），就 `post { showErrorLine(...) }`；随后键盘正常布局，但错误行永久保持 `VISIBLE`，没有恢复路径。
- `SafeInputView.onMeasure()` 存在同样的首帧 `post` 写法（仅兜底键盘出现时触发，风险较低但一并修）。

### 修复

- 新增纯 Kotlin 策略 `KeyboardHeightDiagnosticPolicy`：键盘可见、面板已有高度、且连续观察满 `REQUIRED_STABLE_PROBES=3` 个探针（每 150ms 一次，约 600ms）后仍稳定为 0 才上报；键盘高度 > 0 判为健康；面板自身高度一直为 0 时最多等待 6 次后放弃，不留常驻定时器。
- `NativeInputView` / `SafeInputView` 改为可取消的 `Runnable` 探针：`onMeasure` 健康分支取消探针并异步隐藏旧的零高诊断；`onDetachedFromWindow` 清理回调。

## 3. 静态审计补强的静默失败日志

这些路径原先 `catch (_: Throwable)` 或返回空值，失败后无任何日志，远程/实机排查不可见：

| 位置 | 原行为 | v0.9.286 |
|---|---|---|
| `PhonoBridge.ensureInitialized`（仅 arm64） | 加载库 / 模型安装 / `nativeInit` 失败只写 `lastError`，`generate` 返回空列表，无日志 | `Log.w("MilanimePhono", "PhonoP2C 初始化失败，停用增量候选：…")`，记录原因与异常 |
| `PhonoBridge.generate` | `nativeGenerate` 异常直接返回空 | 首次失败记录一次 `PhonoP2C 推理异常…` |
| `NativeBackdrop.applyLiquidGlass` | `setBackdropRenderEffect` 异常直接返回 false，静默回退纯模糊 | 首次失败记录 `原生 Backdrop 挂载失败，回退纯模糊路径`，成功挂载后复位 |
| `KeyboardView` 基础层 / 玻璃层位图分配 | 分配失败返回 null，键盘该层跳过绘制且无日志 | 首次失败记录尺寸与异常（`键盘基础层/玻璃层位图分配失败`），成功分配后复位 |

说明：非 arm64 设备上 PhonoP2C 按设计静默回退（不在日志里误报为故障）；剪贴板/学习数据持久化等纯兜底 `catch` 仍保持无日志以避免热路径刷屏，未发现可复现的用户可见失败。

## 4. 验证

- 新增 `KeyboardHeightDiagnosticPolicyTest`（健康/等待/稳定上报/放弃）与 `SilentFailureAuditV09286Test`（零高诊断必须经过探针、不得首帧直接 `post`；Phono/Backdrop/位图失败日志存在）。
- 模拟器 API 34 重装 v0.9.286 后输入 `nihao` / `nihoa`：候选正常、无红底诊断条、键盘高度与候选栏位置正常，logcat 无新增 `PhonoP2C 初始化失败`（x86_64 预期静默回退）与液态玻璃警告。
- 版本：`versionCode 327` / `versionName 0.9.286`；`DICT_VERSION` 仍 2.4.39；无新增权限/依赖/资产。
