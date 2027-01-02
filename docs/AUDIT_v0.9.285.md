# v0.9.285 审计：黑盒实测修复 AGSL 液态透镜 tint uniform 异常

## 1. 背景与实测发现

- 在 Windows + Android 模拟器（`bbapi34`，API 34，x86_64）对 v0.9.284 release APK 做黑盒测试：安装、设为默认输入法、在 `com.bb.target` 普通输入框唤起键盘并输入拼音，键盘与候选栏功能正常。
- 但 `adb logcat` 每次输入法进程启动都出现：
  `W milanime: 液态玻璃着色器预热失败，回退纯模糊路径`
  `java.lang.IllegalArgumentException: attempting to set a color uniform using the non-color specific APIs: tint 10`
- 根因：`LiquidGlassShader.SOURCE` 中 `uniform half4 tint;` 是普通浮点 uniform（未声明 `layout(color)`），而 `LiquidGlassEffect` 的 `prewarm()` 与 `buildChainHandle()` 都调用 `setColorUniform(UNIFORM_TINT, TINT_COLOR)`。Android 13+ 的 `RuntimeShader` 会直接抛异常，两处 `catch (Throwable)` 均静默降级到 v0.9.84 纯模糊路径——也就是说 AGSL 液态透镜（折射/色散/菲涅尔/sheen/touch 高光）自 v0.9.277 起在所有设备上实际未生效。
- 修复：`LiquidGlassShader` 新增 `TINT_R/G/B/A`（由 `TINT_COLOR` 拆出 0..1 分量），`LiquidGlassEffect.applyTint(shader)` 改用 `setFloatUniform(UNIFORM_TINT, r, g, b, a)`；预热与建链统一调用 `applyTint`，不再调用 `setColorUniform`。着色器源码与混色公式（`tint.rgb` / `tint.a` 自适应权重）保持不变。

## 2. 验证

- 新增 `app/src/test/java/com/milanime/LiquidGlassTintUniformV09285Test.kt`：锁死 `LiquidGlassEffect` 不调用 `setColorUniform`、tint 仍为普通 `uniform half4 tint;` 且不使用 `layout(color)`。
- 模拟器 API 34：重装 v0.9.285 后冷启动输入法，logcat 不再出现“预热失败/回退纯模糊路径”，键盘正常显示；输入 `nihao` 候选与上屏正常，无崩溃。
- 版本：`versionCode 326` / `versionName 0.9.285`；`DICT_VERSION` 仍 2.4.39；无新增权限/依赖/资产。

## 3. 附：PhonoP2C 官方基础词典评估（不随包）

- 下载并解包 HF `afirelily/Phono-P2C` 的 `dictionaries/phono-dict-base-v3-3.zip`（144,688,223 B，SQLite 184,406,016 B，2,066,707 条，`entry(id,surface,reading,codes)`，无词频列，id 按 Unicode 排序，无法按词频直接裁剪）。
- 在 Linux x86_64 用同一 `phono_jni.c` + 真实模型加载整份官方词典（`engine_config.dictionaries=[...]`）复跑 zh_eval：无词典 top1 35/62 → 带完整词典 36/62（+1），reviewed 37→38，holdout 21→21；仍显著低于现有引擎 51/62，且新增体积约 176 MB 解包后（GPL-3.0-only），收益与体积/许可代价不匹配，故不随包、不改变 v0.9.284 的增量候选定位。
