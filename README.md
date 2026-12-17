# MiniIME

极简、小巧、完全离线的安卓拼音输入法 MVP。

- **包名**：`com.example.miniime`
- **技术路线**：极简 Kotlin Android 壳（`InputMethodService` + 自绘 View）+ Rust 拼音引擎（`msime-engine 0.2.0`）+ JNI
- **零权限**：Manifest 不声明任何 `uses-permission`（无网络、无录音、无震动、无存储）
- **无第三方依赖**：Gradle 依赖 0 条，Rust 仅 `jni` 与 `msime-engine`
- **仅 arm64-v8a**：`.so` 只打 `arm64-v8a` 一个 ABI
- **JNI 边界**：只传 `String` / `String[]` / `int` / `boolean`，不传对象
- **行为**：无震动、无音效、无繁体转换、无统计、无联网；候选与上屏固定简体
- **输入方案**：全拼 + 常见模糊音（zh/z、ch/c、sh/s、n/l、an/ang、en/eng、in/ing、ian/iang、uan/uang）

---

## 功能范围（MVP 已实现）

| 能力 | 说明 |
|---|---|
| 全拼输入 | 液态玻璃风格 26 键全键盘（数字角标、Shift、退格、123 符号页、逗号、空格、拼/英、动作键），全拼组字 + 常见模糊音，拼音解析/候选排序/词典查询全部在 Rust 侧 |
| 候选栏 | 两行：上行显示正在输入的拼音（带闪烁光标），下行首选蓝色胶囊 + 其余候选；候选多于 5 个可点「∨」展开 5 列网格（最多 30 个） |
| 上屏 | 点候选上屏；空格 = 首选上屏；未组字时空格 = 半角空格；退格 = 删拼音或删字符（按住连删）；标点自动全角；动作键 = 发送/搜索/完成 |
| 词典解压 | 首次启用时后台把 `assets/dict` 流式拷贝到 `filesDir/dict`，二次启动跳过 |
| 中/英切换 | 点右下角「拼/英」切换：英文模式下字母直接上屏，Shift 出一位大写 |
| 关于页 | 长按空格（或其系统设置齿轮）打开，只显示隐私/行为/词典/许可证说明，无任何开关 |

---

## 目录结构

```
MiniIME/
├── app/
│   ├── build.gradle.kts                      # AGP 9.5.3（内置 Kotlin），compileSdk/targetSdk 37，minSdk 26
│   └── src/main/
│       ├── AndroidManifest.xml               # 零权限；注册 ImeService + SettingsActivity
│       ├── assets/dict/                      # 词典（约 75 MB，见下）
│       │   ├── msime-pinyin.db               # 73.9 MB 核心拼音词典
│       │   ├── msime-english.db              # 4.5 MB 引擎必选资源
│       │   ├── msime-scowl_Copyright.txt
│       │   ├── README.md / licenses/         # 随 APK 保留，仅作许可证合规
│       ├── java/com/example/miniime/
│       │   ├── ImeService.kt                 # 生命周期、按键状态机、JNI 转发
│       │   ├── KeyboardView.kt               # 自绘 26 字母 + 空格 + 退格；长按空格开关于页
│       │   ├── CandidateBar.kt               # 自绘候选栏
│       │   ├── NativeBridge.kt               # JNI 声明与 System.loadLibrary
│       │   ├── DictInstaller.kt              # assets → filesDir 首次解压
│       │   └── SettingsActivity.kt           # 极简关于页
│       └── res/
│           ├── values/strings.xml
│           └── xml/method.xml                # 输入法子类型 zh_CN
├── rust/
│   ├── Cargo.toml                            # crate-type = ["cdylib", "rlib"]；release 体积优先
│   ├── Cargo.lock
│   ├── src/
│   │   ├── lib.rs                            # JNI 导出（只做类型转换 + 转发）
│   │   └── engine.rs                         # msime-engine 适配层（thread_local 单例）
│   └── examples/host_smoke.rs                # 桌面冒烟示例：不依赖 Android 验证引擎
├── scripts/
│   ├── build-rust.sh                         # cargo ndk 交叉编译 → app/src/main/jniLibs/arm64-v8a/
│   └── check-privacy.sh                      # 隐私/行为体检（可传 APK 路径核对打包结果）
├── build.gradle.kts / settings.gradle.kts / gradle.properties
├── gradlew / gradlew.bat / gradle/wrapper/
└── .gitignore
```

---

## 环境要求

| 组件 | 版本（本次构建实测） |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk / targetSdk 37，build-tools 36.0.0 |
| Android NDK | 30.0.16248370 |
| Rust | 1.100.1（edition 2024），`rustup target add aarch64-linux-android` |
| cargo-ndk | 4.1.2（`cargo install cargo-ndk`） |
| AGP / Gradle / Kotlin | 9.5.3 / 9.9.4 / 2.5.0（AGP 内置） |
| Rust crates | `jni 0.22.5`、`msime-engine =0.2.0` |

环境变量（按本机实际路径修改）：

```bash
export PATH="$HOME/.cargo/bin:$PATH"
export JAVA_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
```

---

## 构建

```bash
# 1. 交叉编译 Rust 引擎，产出 app/src/main/jniLibs/arm64-v8a/libminiime.so
./scripts/build-rust.sh

# 2. 构建 APK
./gradlew :app:assembleDebug --console=plain          # 已 debug 签名，可直接安装
./gradlew :app:assembleRelease --console=plain        # 未签名，需自签

# 可选：自签 release
apksigner sign --ks your.keystore --out MiniIME-release.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk

# 3. 隐私体检（源码 + 已构建 APK）
./scripts/check-privacy.sh app/build/outputs/apk/debug/app-debug.apk
```

桌面端验证 Rust 适配层（不需要手机与 NDK）：

```bash
cd rust
cargo run --release --example host_smoke -- /path/to/dict_dir [拼音]
# 例：cargo run --release --example host_smoke -- /path/to/dict_dir nihao
```

---

## 安装与启用

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 方式 A：命令行启用并切换
adb shell ime enable com.example.miniime/.ImeService
adb shell ime set com.example.miniime/.ImeService

# 方式 B：手机「设置 → 系统 → 语言与输入法 → 屏幕键盘 → MiniIME」启用并切换

# 看日志（首次解压、init 耗时、每次按键与上屏）
adb logcat -s MiniIME
```

卸载干净：

```bash
adb uninstall com.example.miniime
```

---

## 验收清单

### 构建与打包
- [ ] `./scripts/build-rust.sh` 成功生成 `libminiime.so`（约 7.4 MB，导出 8 个 `Java_com_example_miniime_NativeBridge_*` 符号）
- [ ] `./gradlew :app:assembleDebug` BUILD SUCCESSFUL
- [ ] `./scripts/check-privacy.sh <apk>` 全部 `[OK]` 且退出码 0

### 首次启用（日志 `adb logcat -s MiniIME`）
- [ ] 出现 `词典解压 ok=true 用时 … ms`
- [ ] 出现 `native init(.../files/dict) -> true 用时 … ms`
- [ ] 键盘正常弹出，无候选栏（空态自动隐藏）

### 最小闭环
- [ ] 依次按 `n i h a o` → 候选栏左侧显示 `ni'hao`，右侧出现「你好 / 你好像 / 你好好 / 你好多 / 拟好」
- [ ] 点「你好」→ 文本框上屏「你好」，候选栏消失，日志出现 `select(0) -> "你好"` 与 `上屏 "你好"`
- [ ] 再按 `n i h a o` 后按空格 → 首选「你好」上屏
- [ ] 输入 `nihaoshijie` 点第 5 个候选「你好」→ 剩余 `shi'jie` 继续组字，候选刷新为「世界 / 时节 / 师姐 / 视界 / 石阶」，再选「世界」→ 上屏「世界」

### 按键与状态
- [ ] 组字中按退格：拼音变短、候选刷新；删光后候选栏隐藏
- [ ] 未组字时按退格：删除输入框光标前一个字符
- [ ] 未组字时按空格：上屏一个半角空格
- [ ] 切换输入框 / 收起键盘再打开：不残留上一次的拼音与候选

### 零权限与无感体验
- [ ] 系统应用信息里 MiniIME 的「权限」为空
- [ ] 按键没有任何声音和震动（系统音效与触感反馈已在 View 上关闭）

### 关于页
- [ ] 键盘上长按空格约 0.45 s 打开「MiniIME 关于」，显示 4 段说明，无任何开关
- [ ] Android 9+ 在系统输入法设置页右上角齿轮也能进入同一页面

### 二次启动
- [ ] 强制停止或重启后再次启用键盘：日志不再出现 `词典解压`，只有 `native init(...) -> true`

---

## 已知数据与限制

### 词典数据
- 来源：`msime-engine-data-quanpin-2.0.41`（水杉输入法数据包）
- 许可证：引擎代码 MPL-2.0；词库数据 GPL-3.0 与 CC-BY-SA-4.0；许可证原文随 APK 在 `assets/dict/licenses/`
- APK 内只打包 3 个运行时文件（pinyin.db / english.db / scowl 版权文本）+ README + licenses。
  数据包里的 `msime-bigram.bin`、`msime-trigram.bin`（各约 12 MB 的整句语言模型）**未打包**：
  对照实验 5 组常用句候选与完整包一致。如需恢复，把两个文件放回 `assets/dict/` 并加入
  `DictInstaller.RUNTIME_FILES`（`DATA_VERSION` 与 Rust 侧 `DICT_CONTENT_ID` 需同步修改）。
- 磁盘占用：首次启用后 `filesDir/dict` 约 75 MiB + 引擎运行时代次目录 `filesDir/msime/user/dictionaries/dict-v2_0_41` 约 76 MB，合计约 150 MB。

### 体积参考（本机实测）
| 项 | 大小 |
|---|---|
| debug APK | 46,131,801 字节（约 44.0 MB） |
| release APK（未签名） | 42,746,577 字节（约 40.8 MB） |
| `libminiime.so` | 7,402,176 字节 |
| assets 未压缩合计 | 78,565,041 字节 |

### 设计限制
- 候选栏只显示前 5 个候选，没有翻页（`CandidateBar.MAX_VISIBLE = 5`）。
- 词典解压期间若立即按键会被忽略（日志 `引擎未就绪，忽略按键`），解压完成自动可用。
- 长按空格 = 打开关于页，不提供长按连续上屏。
- 引擎 0.2.0 本身只产出简体，不做简繁转换。
- 首次 `init` 会把词典再复制一份进 `filesDir/msime/user/dictionaries/dict-v2_0_41`（引擎的“代次目录”行为），因此首次启用耗时 = 解压 + init 内部复制之和。

---

## 版本记录

| 阶段 | 内容 |
|---|---|
| 0 | 计划、依赖与数据包调研（oxpinyin → msime-engine） |
| 1 | Gradle + Manifest + method.xml + 最小 ImeService |
| 2 | KeyboardView 自绘键盘，按键回调到 ImeService |
| 3 | Rust 工程 + cargo-ndk + JNI 空实现（jni 0.22） |
| 4 | msime-engine 适配层（init / pushKey / select / reset / isComposing / shutdown） |
| 5 | 词典 assets 打包、首次解压、后台 init、APK 增量与耗时实测 |
| 6 | CandidateBar 候选栏 + 点击上屏 + 空格首选 + reset；新增 candidates()/preedit() 快照接口 |
| 7 | 移除繁体/震动/音效与 VIBRATE 权限（零权限）；check-privacy.sh；极简关于页 |
| 8 | 液态玻璃 26 键全键盘（Shift/123 符号页/逗号/空格/拼英/动作键、退格连删）、两行候选栏（上拼音下候选、首选胶囊、展开网格）、全拼模糊音、中英切换、动作键 || 9 | 按参考截图一比一复刻微信输入法深色键盘：扁平键帽 #2A2A2A / 底板 #050505 / 圆角 7.5dp / 键高=键宽×1.4118 / 键距 6dp / 行距 11.5dp；键顶居中角标；候选栏改为「拼音行 + 候选行」，首选 37×34dp 浅灰块 + 蓝字 #5C89D2，右侧 1dp 竖线 + 16dp 宽箭头；逗号键带「。」角标；拼/英键按参考图重排 |

---

## 阶段 9：一比一复刻微信输入法（v0.4.0）

视觉参数全部从参考截图（1256×2760，按 411dp 屏宽折算 3.056 px/dp）量出，不是凭感觉调的：

| 元素 | 参考图像素 | 实现值 |
|---|---|---|
| 底板 | `#050505` | `#050505` |
| 键帽 | `#2A2A2A` | `#2A2A2A`（无渐变/描边/投影） |
| 键帽圆角 | 22 px | 7.5 dp |
| 键宽 × 键高 | 104 × 147 px | 1 单位 × 1.4118 单位 |
| 键距 / 行距 | 18 px / 35 px | 6 dp / 11.5 dp |
| 左右留白 | 27 px | 9 dp |
| 字母 / 角标 | 45 px 字高 / 22 px | 0.4375×键高（约 21sp）/ 0.2083×键高（10sp） |
| 角标位置 | 居中，距键顶 29 px | 键顶居中，0.198×键高 |
| 候选字 | 55–58 px 字高 | 19.5sp |
| 首选块 | 113 × 106 px | 37 × 34 dp，圆角 4 dp |
| 首选文字 | `#5C89D2` | `#5C89D2` |
| 候选节距 | 129 px | 42.2 dp |
| 竖线 / 箭头 | 距右 64 dp / 36 dp | 同 |
| 拼音 | 基线距面板顶 48 px | 15.7 dp，15sp，左边距 18 dp |

功能未变：全拼组字、模糊音、首选空格上屏、退格连删、中英切换、动作键跟随输入框、长按空格进关于页；仍为零权限、纯离线、仅 arm64-v8a。

---

## 阶段 10：修「发送/123 与底部图标重叠」（v0.4.1）

**现象**：真机上最后一排键（123 / 发送）上压着灰色图案，看起来像文字被重复绘制。

**原因**：`targetSdk 37` 下输入法窗口是全屏 edge-to-edge 的，系统导航栏（三键导航的返回三角 / 隐藏键盘按钮，或手势条）绘制在键盘之上；我们的键盘只留了 8dp 底部留白，于是最后一排正好落在导航栏区域里。

**修复**：`ImeService.onCreateInputView` 里给根容器加底部内边距 =
- 优先取 `WindowInsets.Type.navigationBars().bottom`（API 30+，API 26–29 用 `systemWindowInsetBottom`）；
- insets 回调之前先用 `navigation_bar_height` 系统资源兜底，避免首帧闪一下仍被压住。

结果：最后一排键被整体抬到导航栏上方，8dp 键内留白保留，观感与参考图一致（参考图键盘下方也留了 64dp 的导航栏区）。

---

## 阶段 11：适配系统 + 联想 + 整块面板液态玻璃（v0.5.0）

三条一起改，互相独立：

### 1) 不再自己硬抬高键盘

阶段 10 用 `navigation_bar_height` 系统资源兜底，等于给面板加了一个**常驻**底部内边距。ColorOS 等系统自带「键盘抬高」设置，会把输入法窗口整体上移，两者叠加就变成键盘过高。

现在底部避让改成自适应（`ImeService.updateBottomPadding()`）：

```
padding = max(窗口底边与屏幕底边的实际重叠量, 窗口 navigationBars 底部 insets)
```

- 窗口确实压在导航栏下面（edge-to-edge 未处理）→ 有重叠量，让开；
- 系统已经抬起键盘 / 窗口不含导航栏 → 两者都是 0，**一个像素都不加**。
- 度量时机：`onStartInputView` 后一帧 + insets 回调，窗口布局变化不会留下过期 padding。

### 2) 联想（下一词预测）

引擎 `msime-engine 0.2.0` 自带，默认关闭：

- `rust/src/engine.rs`：`options.next_word_prediction = true`；
- 新增 JNI `isPrediction()` / `setPredictionAllowed(bool)`（`rust/src/lib.rs` + `NativeBridge.kt`）；
- 语义：上屏后**没有预编辑串但快照 `prediction=true`**，候选栏照常显示预测行（最多 8 个），点哪个就上屏哪个，上屏后继续给出下一轮；
- `ImeService.refreshCandidateBar()`：`composing || predicting` 才显示，拼音行只在组字时出现；
- 空格 / 标点 / 退格后调用 `clearIdlePrediction()` 丢掉过期联想；
- 英文模式 `setPredictionAllowed(false)`。

主机端实测（`cargo run --example host_smoke`）：输入 `nihao` 选「你好」后 → `is_prediction=true`，联想候选 `["像","好","多","吗","呀","了嘛","重","啊"]`。

### 3) 液态玻璃 = 整块面板透明 + 真背景模糊

不是给键帽做渐变，而是把**整个输入法窗口**做成玻璃：依据 Android 官方窗口模糊接口（API 31+），`ImeService.setupGlass()`：

- `isCrossWindowBlurEnabled` 为 false → 直接不启用（省电模式/开发者选项关掉模糊时也走这条）；
- `LayoutParams.FLAG_BLUR_BEHIND` + `setBlurBehindRadius(24dp)`：模糊窗口背后的整屏内容；
- `Window.setBackgroundBlurRadius(24dp)` + 窗口背景透明：让窗口自身也参与模糊；
- `addCrossWindowBlurEnabledListener`：系统随时开关模糊，面板透明度跟着切；
- 观感对齐 iOS Liquid Glass（深色玻璃）：
  - 面板只压 30% 黑（`#4D000000`），背后 App 内容透过模糊清楚可见；
  - 键帽是**透光的深色玻璃体**（`#73000000`，45% 黑）+ 顶部镜面高光渐变（白 25% → 6% → 0）+ 1dp 亮边 `#40FFFFFF`；
  - Shift 按下是实心白玻璃（`#E6FFFFFF`，深色字），按压缩略变实（`#8C000000`）；
  - 候选栏首选胶囊/展开格子同一套玻璃体与亮边；首选字改亮蓝 `#8FC2FF`；
  - 玻璃上所有文字加 1.4dp 淡投影（`#59000000`），键顶角标提亮到 `#D0D0D0`；
  - 拿不到模糊时仍退回 `#050505` / `#2A2A2A` 不透明面板。

API 26–30 没有跨窗口模糊，自动退回不透明面板（零权限、纯离线不变）。

构建：`./scripts/build-rust.sh && ./gradlew :app:assembleDebug`；隐私体检 8 项 OK；`.so` 导出 10 个 JNI 符号。

### 阶段 11c：真透明玻璃 + 键盘抬高 + 机型适配（v0.5.1）

用户反馈三件事：键盘位置没抬高、玻璃只做在键盘上方（键帽仍是深色实心）、要适配 OPPO Find X9 的尺寸。参考开源输入法 HeliBoard（键盘高度、底部留白都做成可缩放项，而不是写死资源值）的做法改：

- **键盘抬高**：`paddingBottom = max(窗口与屏幕底部的实际重叠, navigationBars insets) + LIFT_DP(14dp)`。前一项只负责不被导航栏盖住，后一项才是「抬高」——键盘整体浮在底部之上，空隙里能看见背后的 App。
  ColorOS 的「键盘抬高」只作用于系统/合作输入法，第三方输入法读不到也改不了那个开关，所以这里直接实现同样行为。
- **键帽改成真透明玻璃**：`#26FFFFFF`（15% 白）+ 顶部镜面高光 + 1dp 亮边 `#66FFFFFF`，按下 `#4DFFFFFF`；面板只压 18% 黑（`#2E000000`）、上圆角 18dp，整体是一块悬浮玻璃板。
- **可读性兜底**：玻璃上所有文字加 2.4dp 淡投影（`#99000000`）、键顶角标提到 `#DCDCDC`、首选词亮蓝 `#8FC2FF`。
- **机型适配**：键高在 `42dp..56dp` 之间夹取（原比例 1.4118×键宽），显示大小被调大的机型上不会矮到点不准；其余仍按屏宽比例铺满。

---

## 阶段 12：按 iOS Liquid Glass 的四个光学层重做键帽（v0.6.0）

参考 Apple 对 Liquid Glass 的定义（「实时反射与折射下方内容，并随运动呈现镜面高光」）以及社区对其分解：模糊+饱和的背景、镜面边缘（顶部最亮）、斜向光泽、边缘折射<RichMediaReference>["https://www.apple.com/newsroom/2025/06/apple-introduces-a-delightful-and-elegant-new-software-design/"]</RichMediaReference><RichMediaReference>["https://webtricks.dev/blog/liquid-glass-css"]</RichMediaReference>。

Android 输入法窗口无法只模糊自己那块区域（窗口模糊按整个全屏窗口算，已确认不可用），所以把能在 Canvas 上还原的光学层全部做进键帽，烘焙成一张**软件位图缓存**（`KeyboardView.glassLayer`，尺寸/页面/Shift 变化才重建）：

| 层 | 做法 | 参数 |
|---|---|---|
| 外投影 | BlurMaskFilter 柔化，向下偏移 2dp | `#4D000000`，blur 5dp |
| 玻璃体 | 竖向渐变：上亮 → 中部通透 → 底部回光 | 白 12% / 5% / 3% / 10% |
| 镜面边缘 | **渐变**描边：顶部最亮、两侧淡出、底部回光（不是一圈等亮描边） | 白 62% → 22% → 8% → 28%，1.1dp |
| 斜向光泽 | 左上 → 右中的 sheen，裁剪在圆角内 | 白 15% → 4% → 0 |
| 顶部高光斑 | 模糊椭圆，像水珠上的反光 | 白 24%，blur 4.5dp |

面板改成竖向渐变（`#26000000` → `#47000000`）+ 上圆角 18dp，不是均匀灰膜。按下时整键叠 24% 白提亮；Shift 激活仍是实心白玻璃。


## 阶段 12d（v0.6.3）：尝试真·背景模糊 —— 把输入法窗口裁成键盘大小

Android 12+ 的 `Window.setBackgroundBlurRadius()` 按**窗口矩形**计算模糊区域；Android 15+ 输入法窗口默认铺满全屏，
所以一开就整屏起雾。v0.6.3 在 `ImeService.fitGlassWindow()` 里把窗口 `lp.height` 改成键盘自然高度（`gravity=BOTTOM`），
让窗口矩形 == 键盘区域，模糊只落在键盘背后；随后 `verifyGlassBlur()` 检查 `decorView.height`：
- 窗口确实被缩到键盘高度 → 开启 44dp 背景模糊，面板改半透明磨砂黑（`#52000000→#8A000000`）；
- 系统（IMMS/WM）把窗口拉回全屏 → 立刻 `setBackgroundBlurRadius(0)` 撤回，退回原来的清晰透明玻璃，绝不整屏糊。
每次 `onWindowShown` 复位重试（最多 4 次）。日志关键字：`窗口已收缩到键盘高度` / `撤销模糊`。


## 阶段 12e（v0.6.4）：真·毛玻璃落地 —— 键盘卡片大小的 TYPE_APPLICATION_MEDIA 子窗口

参考开源输入法 **CyIME**（`ImeGlassBlurWindow.kt`）的做法：不改造全屏的输入法主窗口，而是在它下面挂一个
`Dialog(Theme_InputMethod)` 子窗口，window type = `TYPE_APPLICATION_MEDIA`、token = 输入法窗口的 windowToken，
矩形 = 键盘卡片在窗口坐标系里的位置（`container.getLocationInWindow`），背景透明 + 上圆角 26dp，
然后 `window.setBackgroundBlurRadius(44dp)`。该类型子窗口合成在父窗口之下、App 之上，所以：
- 模糊只落在键盘这块矩形里，上方 App 完全不受影响；
- 键盘的文字/键帽仍画在上层的输入法主窗口里，不会被糊；
- 纯公开 API（无权限、不截屏）。

实现：`GlassBlurWindow.kt`；`ImeService.syncGlassBlur()` 在容器布局变化 / `onWindowShown` 时同步矩形，
`onWindowHidden` / `onDestroy` 撤掉；`isCrossWindowBlurEnabled` 为 false（如省电模式）或子窗口被拒时自动退回清晰透明玻璃。
毛玻璃生效时面板用磨砂黑 `#52000000→#8A000000`。日志关键字：`毛玻璃子窗口已显示` / `毛玻璃子窗口 active=`。


## 阶段 12f（v0.6.5）：键帽重做成液态玻璃（无硬描边）

`KeyboardView.drawGlassBody()` 烘焙到 `glassLayer` 的四层光影：柔投影(黑23% blur 5dp offset 2dp) → 玻璃体竖向 5 段渐变
(`#42→#24→#1A→#18→#30` 白，底边回光) → 顶部径向 sheen(`#55→#1E→0`，中心在键顶下 14% 高、半径 0.86 键宽) →
内缘柔光(2.6dp 白 24% 描边 + blur 1.6dp，裁在键内) + 底边内侧 1.8dp 聚光亮线(白 18% blur 1.2dp)。键帽圆角 12dp。


## 阶段 12g（v0.6.6）：键帽回到「克制的半透明玻璃」

v0.6.5 的多层高光/内缘亮线在黑色背景上变成一颗颗灰色塑料泡，用户否掉。
对照用户现用极简键盘实测（键 `#2A2A2A` 平涂、圆角 ~7.2dp、文字 `#EAEAEA`、无描边无高光、底色 `#050505`），
`KeyboardView.drawGlassBody()` 简化为两层：轻投影（黑 19%，blur 3dp，下移 1dp）+ 玻璃体极轻竖向渐变
（白 `0x20→0x17→0x1B`，叠在黑色面板≈#2A2A2A，叠在壁纸上透出背景）；键帽圆角 9dp；按下提亮白 15%；文字投影减半。


## 阶段 12h（v0.6.7）：外观与参考截图逐项对齐

从用户截图量得参考键盘：底 `#050505`（方底、无圆角、无发丝线）、键 `#2A2A2A` 平涂、圆角约 7.2dp、键宽 105px/间隙 18px/边距 27px、
行高 146px/行距 36px、文字 `#ECECEC`、发送键蓝 `#5789DA`、无描边无高光无投影。
改动：`ImeService.panelDrawable()` 在毛玻璃未生效时返回实色 `#050505` 方底（毛玻璃生效才用半透明渐变 + 26dp 上圆角 + 发丝线）；
`applyGlassState()` 把 `glassEnabled && glassBlurActive` 传给键盘/候选栏（未生效 → 实色平涂；生效 → 半透明玻璃键 `0x2AFFFFFF` 平涂，圆角 7.5dp）；
动作键（发送/搜索…）实色 `#5789DA`（玻璃下 `0xE65789DA`）；文字投影再减半。
注：用户真机截图底色 `#0E0E0E` 说明毛玻璃子窗口在 ColorOS 上没有生效（走的是回退分支）——回退外观现在与参考截图一致。


## 阶段 13（v0.6.8）：剪贴板

- `ClipboardStore.kt`：历史存 SharedPreferences（`miniime_clipboard`，JSON 数组，最多 30 条，自动去重，最新在前），零权限。
- `ClipboardPanel.kt`：剪贴板面板（#050505 底、#2A2A2A 圆角条目、#ECECEC 字），顶栏「剪贴板 / 清空 / 收起」，
  点条目上屏，长按条目删除，空态显示「暂无剪贴板内容」。
- `CandidateBar.kt`：右上角（拼音行右侧，与展开箭头同列）常驻剪贴板线稿图标，打开时变蓝高亮；`onClipboardTap` 回调。
- `ImeService.kt`：`onCreate` 加载历史并注册 `OnPrimaryClipChangedListener`（主线程捕获）；`onStartInputView` 也抓一次；
  点图标 `toggleClipboard()`：面板盖在键盘区域、与键盘等高，`keyboard.visibility=GONE`；选条目 `pickClipboard()` → 关闭面板 + `commitText`；
  打字/选候选/窗口隐藏时自动收起。


## 阶段 13b（v0.6.9）：123 页改成九宫格数字键盘

中英文主键盘都保持 26 键；`KeyboardView.symbolRows` 由原来的 10 列符号页改为 3×4 九宫格数字键盘：
1 2 3 / 4 5 6 / 7 8 9 / ABC 0 ⌫；`layoutKeys()` 对数字页按权重铺满整行（3 列等宽），数字字号放大到键高 50%。


## 阶段 14（v0.7.0）：补齐功能缺口

1. 符号入口：键盘拆成 4 页——26 键字母 / 九宫格数字（底行 ABC·符号·0·⌫）/ 符号页（7 列中文标点+常用符号，底行 ABC·123·空格·⌫）/ 表情页（32 个 emoji，8 列）；英文模式下全角标点自动转半角。
2. 长按输出：字母键长按出键顶符号/数字（`Key.longSub`），逗号键长按出「。」；触摸处理里 `longPressRunnable` 统一处理 空格→设置 / longSub。
3. 修复退格长按松手多删一个字符（连删触发时置 `longPressConsumed=true`）。
4. 多行输入框 / imeOptions 未指定：动作键显示「换行」并插入 `\n`（`ImeService.multiline`）。
5. 输入框类型联动：`TYPE_CLASS_NUMBER` / `TYPE_CLASS_PHONE` 自动切九宫格数字页。
6. 英文细节：句首自动大写（`onUpdateSelection` → `updateAutoCaps`，光标前为空/换行/句末标点时开启）、双击 Shift 锁定 Caps（Shift 键底部小圆点提示）。
7. 工具栏 + 面板：顶部工具栏三个圆形小按钮（😀 表情 / 📋 剪贴板 / ⚙ 设置）；表情页可直出 emoji（`emoji:` 前缀）。
8. 手势：按字母/数字键弹出放大预览（可关），按住空格左右滑动逐格移光标（`onCursorMoveListener` → DPAD_LEFT/RIGHT）。
9. 设置页（`Prefs.kt` + `SettingsActivity`）：键盘高度（紧凑/标准/高）、候选显示个数（5–8）、按键放大预览开关、清空剪贴板历史。


## 阶段 14b（v0.7.1）：图标重画 / 抬高 / 收紧 / 命中修复

- 图标：工具栏 ⚙📋😀 系统 emoji 换成 `ToolbarIconView` 自绘线稿矢量（笑脸/剪贴板/齿轮，28dp 圆底 #2A2A2A，按下 #3E3E3E 提亮），与键盘图标同画风；候选栏右上角多余的剪贴板图标移除（剪贴板回到工具栏）。
- 键盘抬高：`LIFT_DP` 10→20（最后一排键与三键导航的间距从 ~9dp 增到 ~19dp）。
- 收紧整体高度：候选栏 topPad 4 / preH 18 / rowH 32 / bottomPad 4（总高 65→54dp），工具栏行 38→34dp，网格行高 32dp。
- 按键按空：`KeyboardView.findKey()` 改为「精确命中优先，键缝/行缝按最近邻 + 半缝容差（gap/2、rowGap/2）归给最近的键」，整块键区无死区。


## 阶段 14c（v0.7.2）：跟随系统键盘位置 + 输入流畅度优化

- 键盘位置：`updateBottomPadding()` 改成按 `overlap = 屏幕底 - 窗口底` 识别系统对输入法窗口的抬高量，
  底部内边距 = `max(0, 系统底部占用 - raise) + LIFT_DP`，并在 decor 的 LayoutChangeListener 里重算——
  ColorOS「键盘位置=抬高」移动窗口时不再重复叠加导航栏高度，「默认」时仍按导航栏 + 20dp 避让。
- 流畅度：
  - 全部 `Log.i(TAG, …)` 改为 `logv()`（`VERBOSE=false`），去掉每次按键的字符串拼接与 logcat 写入；
  - `pushLetter()` 不再额外调用 `isComposing/predit/candidates` 打日志，`refreshCandidateBar()` 每次刷新只查一次 JNI；
  - `onUpdateSelection` 的英文自动大写：中文模式不查，英文只在光标位置变化时合并到下一帧再 `getTextBeforeCursor(1)`（去掉每帧 IPC）；
  - `CandidateBar.setState()` 去掉恒定高度下的 `requestLayout()`，只 `invalidate()`；`recomputePitch()` 复用画笔不再每次 new Paint。


## 阶段 14d（v0.7.3）：JNI 合并快照，进一步降低按键延迟

- Rust `engine.rs`：抽出 `apply_key()`；新增 `UiSnapshot { composing, prediction, preedit, candidates }`、`push_key_snapshot(key)`、`snapshot()`，每次只调一次 `session.display_snapshot()`。
- Rust `lib.rs`：新增 JNI `pushKeySnapshot(String) -> String[]`、`snapshot() -> String[]`，打包格式 `[composing, preedit, prediction, 候选...]`。
- `NativeBridge.kt` + `ImeService.kt`：`pushLetter`、组字中退格改用 `pushKeySnapshot` 一次取回；`refreshCandidateBar` 改用 `snapshot()` + `applySnapshot()`。
  每个字母的 JNI 往返从 4~5 次降到 1 次，`display_snapshot()` 从 4 次降到 1 次。
- `libminiime.so` 重新交叉编译（host_smoke 验证：nihao→你好、联想 8 项正常）。


## 阶段 14e（v0.7.4）：候选栏固定 4/5 个槽位 + 候选不再动不动消失

- `CandidateBar`：废弃按候选宽度动态伸缩的 `dynPitch` 逻辑；槽位宽度 = 可用宽度平均分给固定个数（`slotWidthDp()`），
  个数由设置决定：4 或 5（默认 5，`Prefs.candMax` 只接受 4/5）；字号仍然固定 19.5sp，个别超长候选只做水平方向轻微压缩。
- `ImeService`：空格 / 标点 / 退格后不再 `clearIdlePrediction()` 把联想清空，上屏后的下一词预测一直保留到下一次输入替换它，
  候选栏不会再频繁变空。
- 设置页「候选固定显示个数」改为 4 个 / 5 个两档。


## 阶段 14f（v0.7.5）：联想上下文 + 个人词库

- 联想（全部复用 msime-engine 内置能力，自造零代码）：
  - 继续使用引擎自带的下一词预测（`next_word_prediction=true`，基于个人相邻词 ngram，上屏后给出联想并随选词继续预测）；
  - 显式打开个人语境（`personal_context=true`）与整句联想神经重排开关（`sentence_association.neural_keyboard=true`）；
  - 新增 JNI `setRescoringContext(String)` / `engine::set_rescoring_context`：`ImeService` 维护最近上屏文字（最多 64 字，切输入框清空、退格同步缩减），
    每次上屏后传给引擎，供神经重排在引擎已组出的整句读法之间按上下文挑更通顺的一句；模型文件（`sentence-model.safetensors`）缺失时引擎自动静默降级，不影响输入。
- 个人词库：
  - 新增 `UserPhrases.kt`（本地 SharedPreferences + JSON，无权限）：`编码 → 词语/短语`，1–32 位小写字母编码、最多 64 字文本；
  - 引擎打开 `quick_phrase_candidates=true`、`first_page_rows=4`：输入完整拼音编码时自定义词条并入候选，并固定落在第 4 个槽位（4 槽 / 5 槽候选栏都能直接看到、点选）；`setUserPhrases` JNI 同步整张词表；
  - 设置页重做为可滚动页面，新增「个人词库」区（输入编码与短语 → 添加到个人词库、列表展示、单条删除）；
  - 新增「联想与学习」区：重置学习数据（JNI `resetLearning` → 释放会话租约 → `reset_learned_data` → 重新 init，清空个人词频 / 联想 ngram / 习惯记录，自定义词库保留）。


## 阶段 14g（v0.7.6）：通透质感设置 + 绘制热路径零分配

- 设置页新增「通透质感与透明度调节」：深色模式背景不透明度（0–100%）、高斯模糊强度（0–120 dp）、
  「开启键盘圆角」开关、恢复默认设置；默认参数保持已对齐的纯色扁平外观（100% 不透明、无圆角），
  返回聊天界面重新呼出键盘即刻生效。不透明度可透出背后 App 画面，模糊强度作用于局部毛玻璃子窗口，系统不支持时自动降级为清晰半透明底。
- 性能（UI 渲染热路径）：
  - `CandidateBar` 新增槽位矩形缓存（`cachedSlots`）：候选、宽度、展开态变化时才重建，`onDraw` 与触摸命中
    不再每帧分配 `ArrayList<Slot>` 与大量 `RectF`；移除了不再使用的动态节距计算（`dynPitch/recomputePitch/probePaint`），
    每次按键少一遍全候选 `measureText`；
  - `CandidateBar` 的展开箭头 Path、按压高亮 RectF 改为字段复用；
  - `KeyboardView` 的 Shift / 退格图标 Path、空格波形比例数组改为复用，消除按键重绘时的每帧分配。
- 隐私体检 8 项全 OK；APK versionName 0.7.6 / versionCode 28。


## 阶段 14h（v0.7.7）：输入热路径零分配 + 键盘弹出加速 + 上下文健壮性

- 性能（输入/触摸/布局热路径）：
  - `ImeService.logv` 改为 `inline` lambda：日志关闭时字符串模板不再求值，每次按键不再产生日志字符串分配；
  - `CandidateBar` 触摸命中改返回打包的 `Long`（kind + index），`ACTION_DOWN/MOVE/UP` 不再每次分配 `Pair`；
    `setState` 在候选数未超上限时直接复用传入列表，不再 `take()` 新建列表；
  - `KeyboardView.applyPrefs` 参数未变化时直接返回，不再每次弹出键盘都整键盘 requestLayout + invalidate；
  - `updateBottomPadding` 复用位置数组、缓存导航栏高度与抬高量像素，布局变化时不再反复 `getIdentifier` 或新建 `IntArray`；
  - `onStartInputView` 把原来 3 条主线程 post 合并为 1 条，减少键盘弹出时的消息调度；
  - `applySnapshot` 用 `subList` 视图直接传给候选栏，少一次候选列表复制；
  - Shift 字母大写结果在 `Key` 构造时预计算；按压预览去掉每帧 `uppercase()` 分配。
- 修复与健壮性：
  - 剪贴板选词上屏改走 `commitText`，同步更新最近上屏上下文与重排上下文（原先直接 `commitText` 漏更新）；
  - 切换输入框 / 结束输入时同时清空上下文历史、`setRescoringContext("")` 并重置选区记录，避免联想上下文串到新输入框；
  - 修正玻璃模式下展开箭头按下后恢复成非玻璃颜色的问题；清理无用代码（`clearIdlePrediction` 与未使用常量）。
- 隐私体检 8 项全 OK；APK versionName 0.7.7 / versionCode 29。


## 阶段 14i（v0.7.8）：词库/剪贴板/设置一致性修复

- Rust 引擎：重置学习数据后自动恢复宿主短语表（个人词库不再因重建会话而暂时失效）；
  host 冒烟示例新增「写入短语 → 重置学习 → 输入编码命中短语 pos=3」断言并通过；
  重新交叉编译 arm64-v8a `libminiime.so`。
- 个人词库上限 200 条，避免短语表过大拖慢每次按键查表；设置页提示更准确。
- 剪贴板历史：`ClipboardStore` 增加写入代次，设置页「清空剪贴板历史」后输入法下次弹出时自动重载内存副本，不再残留旧数据。
- 设置页滑条拖动时只刷新文字标签，松手才写入 SharedPreferences，避免拖动过程高频写盘。
- 隐私体检 8 项全 OK；APK versionName 0.7.8 / versionCode 30。


## 阶段 14j（v0.7.9）：隐藏态定时器与按压状态清理（省电/稳定性）

- 修掉键盘隐藏后后台空转：候选栏光标闪烁定时器原先在窗口隐藏期间仍每 530ms 触发重绘；
  现在 `CandidateBar.setWindowVisible()` 在窗口隐藏时彻底停掉定时器并复位光标，显示时再恢复，闪烁循环里也加了「已附加窗口且窗口可见」双重守卫。
- 修掉按压残留状态：`KeyboardView` 新增 `cancelPendingInput()`，窗口隐藏/视图移除时取消长按与退格连删定时器并清空按压状态，避免隐藏瞬间误触发剪贴板或继续删字。
- `onWindowShown/onWindowHidden` 中的玻璃同步延时任务改为可取消的具名字段，隐藏与销毁时 `removeCallbacks`，不再留下悬挂消息。
- 隐私体检 8 项全 OK；APK versionName 0.7.9 / versionCode 31。


## 阶段 14k（v0.8.0）：剪贴板去重写盘 + 上下文代理对安全

- 修掉每次弹出键盘都写盘：剪贴板最新一条与当前系统剪贴板相同时 `ClipboardStore.add` 直接返回 false，不再重排列表并触发 SharedPreferences 写入，减少闪存与 CPU 开销。
- 上屏上下文（用于整句联想重排）裁剪改为代理对安全：超过 64 字符截断时不再从 emoji 等代理对中间切开；退格同步上下文时若末尾是代理对则整体删除 2 个 char，保持上下文始终为合法 UTF-16。
- 隐私体检 8 项全 OK；APK versionName 0.8.0 / versionCode 32。


## 阶段 14l（v0.8.1）：选词上屏单次 JNI 往返（跟手度）

- 新增 `selectSnapshot(index)`：Rust 引擎在一次调用内完成 `Session::select` 并生成选后 `UiSnapshot`，JNI 打包返回 `[上屏文本, composing, preedit, prediction, 候选...]`；Kotlin 点击候选只走一次 JNI 即可上屏并刷新候选栏（原先需 select + snapshot 两次跨语言往返），点选候选响应更跟手。
- `ImeService.applySnapshot` 支持偏移量解析选后快照，复用候选栏 subList 视图零额外复制；异常时降级为仅刷新候选栏，避免崩溃。
- 重新交叉编译 arm64-v8a `libminiime.so`；host 冒烟测试全部通过（组字、选词、联想、退格、重置、短语恢复）。
- 隐私体检 8 项全 OK；APK versionName 0.8.1 / versionCode 33。


## 阶段 14m（v0.8.2）：候选展开网格折叠后重新布局修复

- 修复真实 UI 缺陷：展开候选网格后选中候选（或继续按键）时，`setState` 把 `expanded` 置回 false 却只做了重绘没重新布局，候选栏仍占着网格高度，导致候选栏与键盘之间出现一整块空白；现在从展开态折叠时补 `requestLayout()`，布局立即收回单行高度。
- 隐私体检 8 项全 OK；APK versionName 0.8.2 / versionCode 34。


## 阶段 14n（v0.8.3）：组字中上屏标点/数字/表情的顺序修复

- 修复真实交互缺陷：中文组字（候选栏显示拼音）时直接点符号页标点、数字键盘数字或表情，原先会把标点/表情先提交到输入框、首选候选仍悬挂，随后选词就变成「，你好」且组字状态不结束；
  现在新增 `commitAuxiliaryText()`，先在单次 JNI（`selectSnapshot(0)`）中把首选上屏并收拢组字，再提交标点/数字/表情，顺序正确且不残留拼音；
  选首选后若仍有剩余字母，重置丢弃余下拼音避免悬挂。
- 隐私体检 8 项全 OK；APK versionName 0.8.3 / versionCode 35。


## 阶段 14o（v0.8.4）：设置页深色主题与 Android 17 边到边安全区适配

- 修复设置页可读性与遮挡问题：原先使用 `Theme.DeviceDefault.Light` 但在白底上绘制浅色文字（#ECECEC）、深色输入框，且目标 SDK 强制边到边后内容被状态栏/导航栏压住；
  现在新增深色 `SettingsTheme`（背景 #050505）并在页面顶部自绘「MiniIME 设置」标题。
- `ScrollView` 监听窗口 Insets，按系统栏 + 输入法安全区设置上下 padding（API 30+ 用 `WindowInsets.Type.systemBars()/ime()`，旧系统回退 deprecated 值），弹出键盘滚动到底部控件不再被遮挡。
- 隐私体检 8 项全 OK；APK versionName 0.8.4 / versionCode 36。


## 阶段 14p（v0.8.5）：工具栏并入候选栏（打字隐藏）+ 候选字号固定/超长改 4 槽位

- 去掉键盘上方单独占一行的工具栏，把「表情 / 剪贴板 / 设置」三个线稿图标画进候选栏：空闲态（无拼音、无候选）显示图标，开始打字（有拼音或候选）立即隐藏换成候选，键盘不再多占一行高度、布局更接近主流输入法。
- 候选字号彻底固定：删除超长候选的水平压缩缩放，只在槽位内裁剪；折叠态默认 5 槽位，若前 5 个候选在当前字号下放不进各自槽位，自动改用 4 个更宽的槽位（4/5 槽位规则不变，默认 5），展开网格候选字号也统一为 19.5sp。
- 隐私体检 8 项全 OK；APK versionName 0.8.5 / versionCode 37。


## 阶段 14q（v0.8.6）：联想/词库体验阶段 A（P0）——联想态标记、去重、隐私学习门控

- **联想态**：`CandidateBar.setState(preedit, candidates, prediction)` 区分普通组字候选与上屏后联想；`ImeService.applySnapshot` 组字中不混入联想，上屏后联想独立标记，继续沿用固定字号与 4/5 槽位规则。
- **候选去重**：Rust `snapshot_of` 过滤空串并保持顺序去重，最多 30 条（O(n²) 但 n≤30，微秒级）；联想与普通候选不再重复。
- **敏感输入隐私门控**：新增 Rust `set_learning_enabled(enabled)` 与 JNI `NativeBridge.setLearningEnabled`（`learning` 仅在会话建立时读取，切换时重建会话并自动恢复个人短语表，host 实测约 17–19ms，仅在切换输入框时触发）；`ImeService` 识别密码/`IME_FLAG_NO_PERSONALIZED_LEARNING` 输入框后关闭学习与联想、禁止写入上下文历史；`commitText` 敏感框不更新 `contextHistory`、不调用 `setRescoringContext`，剪贴板上屏同样不进入学习路径。
- host 冒烟新增学习开关断言（关闭→上屏→恢复→短语表保留）通过；重新交叉编译 arm64 `libminiime.so`；隐私体检 8 项全 OK（仍保持零权限、不含 VIBRATE）；APK versionName 0.8.6 / versionCode 38。


## 阶段 14r（v0.8.7）：联想/词库体验阶段 B（P1）第一波——简拼短语、长按删词/不再推荐、词库导入导出

- **声母简拼短语**：Rust 侧把用户短语完整编码按 409 个标准音节贪心切分推导声母串（如 woshiceshi → wscs、zhangsan → zs），连同完整编码一起写入 `quick_phrase_table`（重置学习/学习开关重建会话后同步恢复）；host 冒烟断言 `wscs` 命中「我是测试短语」通过。
- **长按候选删除/不再推荐**：`CandidateBar` 增加 380ms 长按判定（松手不再上屏，隐藏窗口/离窗/状态刷新自动取消定时器）；Rust 新增 `removeCandidateSnapshot` 调用引擎 `Session::remove`，可从个人词库永久删除该词；引擎不处理（联想词/静态词/单字）时兜底：单字提示不可删除，其余在当前进程内本地隐藏不再推荐。
- **个人词库导入/导出**：设置页新增本地文本导出/导入（系统 SAF 文件选择器，不申请存储权限），格式「拼音编码 词语」逐行 UTF-8，导入按 200 条上限与合法性校验并统计成功/跳过条数。
- **学习数据占用显示**：设置页「联想与学习」显示 `files/msime/user` 实际占用（后台线程统计，不卡主线程），重置学习后自动刷新；引擎无 prune API，遵循降级方案保留手动重置入口。
- host 冒烟全部通过（含简拼、单字删除保护、学习开关），重新交叉编译 arm64 `libminiime.so`；隐私体检 8 项全 OK（保持零权限）；APK versionName 0.8.7 / versionCode 39。


## 阶段 14s（v0.8.8）：P1 收尾——联想开关、破坏性操作确认与自动造词边界记录

- **联想开关**：`Prefs.predictionEnabled()`（默认开）；设置页「联想与学习」增加「上屏后显示下一词联想」开关；`ImeService` 统一用 `predictionAllowed()`（中文 + 非敏感输入框 + 设置未关）控制 `setPredictionAllowed` 与快照过滤，返回键盘时刷新候选栏，关闭后不再展示联想且不重建会话。
- **二次确认**：设置页「重置学习数据」「清空剪贴板历史」增加确认弹窗，防止误触清空本地数据；个人词条保留逻辑不变。
- **自动造词边界（D11）**：核实 `msime-engine 0.2.0` 的 `SessionOptions` 未暴露自动造词开关（仅 `learning` 总开关）；因此不做自造配置项，维持引擎默认边界，并通过密码等敏感框关闭学习、长按删除已学词、重置学习数据三条路径控制；host 冒烟新增「选联想词后续联想」状态断言通过。
- 隐私体检 8 项全 OK（零权限）；APK versionName 0.8.8 / versionCode 40。


## 阶段 14t（v0.8.9）：绘制热路径零分配优化 + 清理废弃工具栏代码

- **零每帧分配**：`KeyboardView.ensureGlassLayer()` 原先每次 `onDraw` 拼接 `"${width}x${height}:$page:$shifted:$capsLocked:$autoCaps"` 字符串做缓存签名；改为整数/布尔字段逐一比较，玻璃层生效时绘制热路径不再产生任何字符串分配（实色模式本就不进入该分支）。
- **代码清理**：删除阶段 14p 已不再使用的 `ImeService.buildToolbar()` 与 `ToolbarIconView.kt`，减少死代码与 APK 体积。
- 编译与隐私体检 8 项全 OK（零权限）；APK versionName 0.8.9 / versionCode 41。


## 阶段 14u（v0.9.0）：「不再推荐」词表本地持久化

- **问题**：此前长按候选的「不再推荐」仅存在进程内 `hiddenWords`，输入法进程被系统回收或手机重启后失效，用户需要反复长按屏蔽同一候选。
- **实现**：`ImeService` 新增 `loadHiddenWords()` / `persistHiddenWords()`，把用户主动长按的词语写入本应用私有 SharedPreferences（`miniime_prefs` / `hidden_words`，StringSet），`onCreate` 时恢复；仅在长按时写盘、不参与打字热路径，上限 300 条。数据仅本地存储，不涉及任何权限或网络。
- 隐私体检 8 项全 OK；APK versionName 0.9.0 / versionCode 42。


## 阶段 14v（v0.9.1）：英文模式双击空格补句号

- **体验**：英文模式下 700ms 内连续按两次空格，自动把上一个空格替换为「句号 + 空格」（`. `），符合主流输入法习惯；中文模式与组字中的空格行为保持不变（首选上屏）。
- **实现**：`ImeService.onKey` 用 `lastSpaceAt` 记录上一次空格时刻，双击时通过 `InputConnection.deleteSurroundingText(1, 0)` 删除前一个空格并同步裁剪 `contextHistory`，再 `commitText(". ")`；任何非空格按键立即清零状态，避免误触发。仅一次 1 字符读取，不在打字热路径增加额外分配。
- 编译、打包与隐私体检 8 项全 OK；APK versionName 0.9.1 / versionCode 43。


## 阶段 14w（v0.9.2）：重置学习数据联动 + 学习数据体积提醒

- **一致性**：设置页「重置学习数据」现在同时清空「不再推荐」屏蔽词表（本地 pref 版本号递增，输入法下次弹出时按版本号懒重载，不增加日常开销），确认弹窗文案同步更新，避免重置后旧屏蔽词残留。
- **增长控制提醒**：设置页学习数据占用统计当超过 20 MB 时追加「体积偏大，建议重置学习数据」提示，配合单条长按删除与一键重置作为引擎暂无 prune API 时的兜底手段。
- 隐私体检 8 项全 OK；APK versionName 0.9.2 / versionCode 44。


## 阶段 14x（v0.9.3）：全量审查与热路径修复

全量审查 Kotlin 全部文件（ImeService / KeyboardView / CandidateBar / SettingsActivity / GlassBlurWindow / ClipboardPanel / ClipboardStore / UserPhrases / Prefs / NativeBridge / DictInstaller）、Rust engine/JNI、Manifest、资源与隐私脚本后修复：

- **严重正确性缺陷**：长按「不再推荐」后 `applySnapshot` 过滤了候选列表，但候选栏下标仍直接传给引擎 `select`/`remove`，会错位选中被屏蔽词或错词（空格选首选、标点收拢组字同样受影响）。新增 `displayMap`（展示下标 → 引擎下标），仅在实际发生过滤时记录映射，`selectCandidate`、`handleCandidateLongPress`、`commitAuxiliaryText` 统一走 `engineIndex()`；未过滤时零额外开销。
- **候选栏**：空闲态工具栏槽位（表情/剪贴板/设置）缓存 ArrayList/Slot/RectF，尺寸不变时重绘零分配；窗口隐藏时清除按压态与长按定时器状态，避免复显后残留高亮。
- **布局/玻璃热路径**：`updateBottomPadding`/`syncGlassBlur` 复用 `IntArray(2)` 与 `Rect`，不再每次分配；容器布局变化合并为单次 `syncGlassRunnable`，避免键盘移动动画期间重复排队；decor 布局监听去重防止重复挂载；`GlassBlurWindow` 复用 bounds/appliedBounds/圆角数组，动画期间每帧不再分配 Rect 与 float[]；删除重复赋值与未使用字段 `blurEnabled`。
- 隐私边界复核：敏感输入框（密码类 variation / NO_PERSONALIZED_LEARNING）保持不学、不联想、不提交上下文；剪贴板仅本地历史，不进入引擎学习；日志热路径 `VERBOSE=false` 零求值。
- 隐私体检 8 项全 OK；APK versionName 0.9.3 / versionCode 45。


## 阶段 14y（v0.9.4）：性能优化第一批（首帧后建会话 + JNI 局部帧 + 词库版本缓存 + 懒加载）

按「性能优化总表」落地 P0/P1 低成本高收益项（均未增加 APK 体积，未引入权限/网络）：

- **E4/M6 首帧可见与会话可用分离**：`ImeService.onCreate` 不再同步执行 `NativeBridge.init`（避免 `Session::new` 或首次词典解压阻塞键盘首帧）；`onCreateInputView` 完成后通过容器 `postOnAnimation → post` 在首帧提交后触发 `ensureEngineStarted()`，并有 500ms 兜底定时器；`engineStarting/engineEnsurePosted` 单飞，失败可下次弹出重试。词典解压仍在 `initWorker` 后台线程。
- **E5 避免双建会话**：`doInit` 在建会话前先调用 `NativeBridge.setLearningEnabled(!privateInput)`（Rust 侧引擎未 init 时仅记录偏好），密码框首次弹出直接以 `learning=false` 建一次会话；`onStartInput` 仍只做 reset/上下文清理，不重复初始化。
- **J1 JNI 局部引用**：Rust `to_string_array` 改用 `Env::with_local_frame_returning_local`，候选元素字符串的临时局部引用随帧一次性释放，只提升最终数组到调用方帧；已重新交叉编译 `libminiime.so` 并通过 host 冒烟。
- **A5 个人词库同步去重**：`UserPhrases.save` 递增本地 `version`，`ImeService.applyUserPhrases` 仅版本变化时读取 JSON 并推引擎，弹出键盘不再每次 `joinToString` 计算签名。
- **A3 剪贴板面板懒加载**：`ClipboardPanel` 改为首次点击剪贴板图标时才创建并插入容器，减少键盘首帧视图构建。
- **M2 玻璃层位图回收**：`KeyboardView.onDetachedFromWindow` 回收玻璃层 Bitmap 并重置签名。
- **核实记录**：msime-engine 0.2.0 拼音词库连接已内置 `PRAGMA mmap_size = 128 MiB`（失败忽略回退 pread）；n-gram/octagram/神经缓存已是 LRU（容量 8/4/有界）；学习库已内置 WAL + 4MB journal 上限。低内存 64 MiB 分档需 vendored 引擎源码补丁（约 9MB 源码），列为后续 P1 待实测收益后决定；`sentence_association.neural_keyboard` 按确认保持现状不关闭。
- 隐私体检 8 项全 OK；APK versionName 0.9.4 / versionCode 46。


## 阶段 14z（v0.9.5）：按键热路径去 JNI 往返 + 字母键字符串缓存 + host 延迟基准

- **组字状态本地缓存**：`ImeService` 新增 `composingNow`，由每次快照的 `composing` 字段同步维护；空格、退格、标点收拢组字、动作键、Shift 大写判断不再调用 `NativeBridge.isComposing()`。减少每次标点/空格/动作键一次 JNI 往返及 Rust 侧额外的 `display_snapshot()`；`commitAuxiliaryText` 选完首选后直接复用同一快照的 composing 字段，少一次 JNI。在 reset/切框/切语言/剪贴板上屏等路径同步清零，语义与引擎一致。
- **字母键零分配**：`pushLetter` 改用静态 `LETTER_KEYS`（26 个小写字母编码字符串缓存），按键热路径不再执行 `Char.toString()`。
- **host 基准工具**：新增 `rust/examples/host_bench.rs`（不进入 APK），测量 `push_key_snapshot` 单键延迟分布；本机 x86 实测：`nihao` p50≈0.20ms / p95≈0.23ms，`zhongguoren` p50≈0.22ms / p95≈1.8ms（300–500 轮）。
- 隐私体检 8 项全 OK；APK versionName 0.9.5 / versionCode 47。


## 阶段 15a（v0.9.6）：默认浅色液态玻璃外观（顶部圆角 + 半透明透色 + 按压动态响应）

- **默认液态玻璃**：`ImeService` 面板不再依赖系统模糊是否可用，默认绘制「浅色半透磨砂渐变 + 顶部 26dp 大圆角」玻璃卡（顶/底白色 alpha 随面板不透明度 0..100 在约 44%–80% 区间变化，默认 62%），窗口保持透明格式，背后 App 内容实时透出；API 31+ 且系统允许时继续叠加 `GlassBlurWindow`（TYPE_APPLICATION_MEDIA 局部模糊子窗口）得到磨砂质感，不可用时自动退化为清晰透色玻璃，无需权限、不截屏、不逐帧采样，零额外耗电。
- **键盘**：`KeyboardView` 玻璃模式改为浅色液态玻璃——字母键 72% 白半透、功能键 55% 白、空格 60% 白、动作键/Shift 激活为半透明品牌蓝，文字与线稿图标统一深色 `#17171A`，去掉亮边框与文字投影；按下时叠加轻微压暗层并保留按键放大预览（浅色玻璃气泡），即时响应无动画定时器。
- **候选栏/工具栏**：深色文字 + 深蓝强调色 `#2F6FD6`，按压态为更亮白色底；空闲工具栏圆底改为半透明白、线稿深色；玻璃层整键盘位图保持缓存，页面/Shift 变化才重建。
- **剪贴板面板**：改为透明底 + 半透明白条目卡片 + 深色文字，与液态玻璃面板融合；剪贴板首次打开才创建的逻辑保留。
- 偏好默认 `bg_opacity` 调整为 62（恢复默认同步），旧用户已存值仍生效；隐私体检 8 项全 OK；APK versionName 0.9.6 / versionCode 48。


## 阶段 15b（v0.9.7）：Liquid Glass 细化（高透明统一材质 + 6dp 圆角 + 动态反光）

- **高透明 + 统一无影材质**：字母键/功能键/空格统一为同一层 45% 白玻璃，去掉材质区分与一切投影/描边；动作键、Shift 激活为半透明蓝玻璃。键帽圆角统一为 6dp（对齐 iOS 26 Liquid Glass 的 6pt）。
- **背景实时透色**：面板底板透明度调整为默认 50 档约 44%/36%（随通透度 0–100 线性变化），背后 App 色彩与光线实时透出；API 31+ 系统允许时继续叠加局部模糊子窗口模拟磨砂折射，不可用时降级为清晰透色玻璃。
- **动态光影**：烘焙一层斜向环境高光（SRC_ATOP 只作用在键帽像素上）；触摸按键时高光光斑跟随指尖实时移动（150dp 柔和径向白），按下键帽提亮捕捉光线，抬手即清除；无传感器、无权限、无定时器、无每帧分配。
- 沿用窗口透明 + 半透明叠层实现“背景色透出”；受零权限约束不做截屏像素采样/真实光线追踪折射。
- 隐私体检 8 项全 OK；APK versionName 0.9.7 / versionCode 49。


## 阶段 15c（v0.9.8）：Liquid Glass 动态光影反射（倾斜感应 + 按压变形）

- **倾斜动态反光**：键盘可见时注册系统加速度计（无需任何权限，只读取重力方向映射为玻璃高光位置），倾斜手机时柔和光斑随重力方向平滑移动，模拟键盘表面捕捉环境光；使用 `SENSOR_DELAY_UI` 低频率，稳态不重绘，键盘隐藏/分离立即注销，不存储、不上传任何传感器数据。
- **触摸优先**：手指按住时高光由指尖位置接管并更亮，抬手后平滑回到倾斜光斑；按下键帽轻微放大 1.2dp 并提亮（无阴影），松开即恢复，形成“动态变形”触感。
- **不引入 Compose / Vitro**：评估过 Compose 的液态玻璃 Modifier 方案，但 MiniIME 是纯 View + 自绘 Canvas、零第三方依赖；引入 Compose Runtime/UI 与 Vitro 会增加数 MB 体积与启动/内存开销，且 AGSL 完整效果需 Android 13+，背景折射仍需读取下层像素（零权限不可行），因此保持现有自绘方案，不新增依赖。
- 仍保持零权限、无网络、无遥测；隐私体检 8 项全 OK；APK versionName 0.9.8 / versionCode 50。


## 阶段 15d（v0.9.9）：接入 Vitro（Jetpack Compose 液态玻璃库）

- **依赖接入**：按用户确认，引入官方 Compose 运行时（BOM 2026.09.00：ui / foundation / activity-compose 1.13.0）与 Vitro 0.1.0（`io.github.itshedimisawi:vitro`，Apache-2.0），启用 Compose 编译器插件（Kotlin 2.4.21）。APK 体积由约 46.2MB 增至约 54.6MB（+8.4MB，用户已明确同意接入）。
- **使用位置**：设置页顶部新增「液态玻璃预览 · Vitro」卡片（`GlassPreview.kt` 的 `LiquidGlassPreview`，嵌入 `ComposeView`）：自绘彩色渐变标记为 `glassBackdrop`，用 `Modifier.glassEffect` / `glassEffectContainer` 渲染 Vitro 的 Regular / Clear / Interactive 玻璃胶囊（Android 13+ AGSL 边缘折射、色散、高光；Android 12 系统模糊近似；低版本自动降级）。`SettingsActivity` 改为 `ComponentActivity` 以承载 ComposeView。
- **边界说明**：输入法窗口无法捕获其背后的 App 像素，Vitro 的 glassBackdrop 只能采样同一 Compose 组合内的内容，因此键盘本体继续使用透明窗口 + 自绘 Canvas 方案，不把整键盘改写为 Compose，避免输入延迟与首帧回退。
- **隐私与体积**：Manifest 用 `tools:node="remove"` 移除 androidx.core 自动合并的签名级 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`，APK 权限仍为零；`scripts/check-privacy.sh` 增加 Gradle 依赖逐行白名单（仅官方 Compose + Vitro），8 项体检全 OK；仍无网络/遥测/云联想。
- APK versionName 0.9.9 / versionCode 51。


## 阶段 15e（v0.9.10）：纯 Canvas 玻璃质感保底方案精细化

- **静态层烘焙增强**（仅尺寸/页面/Shift 变化时重建一次位图，按键热路径零额外计算）：
  - 玻璃体内部纵向受光渐变 + 底部内阴影（顶部亮、底部压暗，形成厚度感）；
  - 1dp 内边缘高光与色散描边（青→白→粉的低透明度细边），模拟边缘折射色散；
  - 64×64 细颗粒噪声纹理平铺（SRC_ATOP 只作用于键帽像素，约 16KB 常驻），消除塑料平涂感。
- **动态层只画变化部分**：保留斜向环境反光、触摸/倾斜实时高光；新增按压弹簧（轻量数值积分，约 0.2s 内按帧推进，零对象分配，稳定即停——无持续定时器空转），按下提亮并轻微放大、松手带回弹回落。
- **视差**：触摸光斑跟随指尖、静止时随加速度计倾斜移动手指/设备，形成微视差；键盘隐藏立即注销传感器。
- **AGSL 局部折射说明**：Android 13+ RuntimeShader 只能采样键盘自身 layer，且每帧整键盘多一次 GPU pass 对低端机不利；本项目改用烘焙静态色散边 + 动态高光近似，未启用整层 RuntimeShader（后续可按设备分级再评估）。
- 保持零权限、无网络、无遥测；隐私体检 8 项全 OK；APK versionName 0.9.10 / versionCode 52。


## 阶段 15f（v0.9.11）：键帽外观对齐用户实机参考图

- **键帽重做**（静态烘焙层，热路径零变更）：去掉上一版的彩色色散描边与噪声点，改为参考图的干净软胶玻璃键帽——顶部纯白提亮 → 中段柔和过渡 → 底部冷灰蓝渐变，键帽下方加烘焙柔和投影（blur 3.2dp、下移 3.4dp），顶部 1dp 细高光；字母键/功能键/空格继续共用同一材质，圆角 6dp。
- **动作键/Shift**：发送键改为参考图的浅蓝渐变（深色文字），Shift 激活用更饱和蓝渐变 + 白字。
- **面板与工具栏**：玻璃底板基色改为冷蓝白（白底 App 上呈 #F4F7FC→#F2F5FA 冷白玻璃感，透明关系保留）；候选栏工具栏圆形底改为更实的半透明白，与参考图的白色圆钮一致；角标字色改冷灰 #7F8794。
- 隐私体检 8 项全 OK；APK versionName 0.9.11 / versionCode 53。


## 阶段 15g（v0.9.12）：去圆角、面板透明化、候选栏竖线收紧、自动纠错

- **面板去圆角**：`ImeService.panelDrawable()` 的圆角不再被液态玻璃模式强制覆盖，完全尊重设置项「开启键盘圆角」（默认关闭）——默认无顶部 26dp 大圆角；用户手动开启仍可得到圆角。
- **面板真正透明**：玻璃底板去掉会发灰的冷蓝基色（#E6ECF8/#DCE4F2），改为极淡纯白薄雾（默认 50 档约 17% → 14% alpha，0–100 档可调），候选栏不再依赖一块明显可见的灰底，背后 App 颜色直接透出。
- **候选栏右侧收紧**：`dividerRight` 64→42dp、`chevronRight` 36→20dp，右侧竖线与展开箭头贴近边缘，候选区多得到 22dp 宽度。
- **自动纠错**：Rust 引擎启用 `msime-engine` 内置 `autocorrect_types = request_autocorrect_mask(true, true)`——支持字母颠倒（如 `nihoa → 你好`）、相邻键误触、多打/漏打字母（如 `nihaop` 首选「你好」、`nihaoa → 你好啊`）以及三个完整音节以上的整句纠错；用户按原样上屏时引擎会自动记住并抑制该串纠错；模糊音规则继续保留。
- 重编 arm64-v8a `libminiime.so`；隐私体检 8 项全 OK；APK versionName 0.9.12 / versionCode 54。


## 阶段 15h（v0.9.13）：修复按键按了没按到（多点触控 + 抬手容错）

- **抬手容错**：旧逻辑抬手时要求坐标必须仍在键矩形内，手指按下后只要抬起瞬间滑出边缘 1px 或滑进键缝就整个吞掉这次按键（按下时却有高亮）。现在抬手按「指尖当前所在键；若已滑离键面但在 12dp 容错半径内，仍按原键生效」，键缝/行缝/左右边距也统一按最近键 + 12dp 容错命中，整块键区无死区。
- **多点触控独立跟踪**：每根手指独立占一个 10 槽位指针表，完整处理 `ACTION_POINTER_DOWN` / `ACTION_POINTER_UP`；两拇指快速交替或重叠落下时各自按下、各自抬起、各自上屏，不再因为第二根手指的事件被忽略而丢键。
- **长按/连删/空格滑光标**：计时器改为按指针槽位独立调度；按住退格连删与长按符号/数字仍不重复上报，空格滑词不误触空格上屏；按下的键高亮改为检查所有活跃指针。
- 隐私体检 8 项全 OK；APK versionName 0.9.13 / versionCode 55。


## 阶段 15i（v0.9.14）：键盘外观 1:1 对齐目标参考图

- **面板**：玻璃外观强制直角无圆角（即使旧设置保存过 `kb_corners=true` 也不再生效），面板改为参考图同款中性 `#F5F5F5` 平涂、无蓝调无渐变；`syncGlassBlur()` 同步取消顶部圆角。
- **键帽几何（按 1256px 宽 / density 3.5 重新标定）**：左右留白 7.8dp、键间距 5dp、行间距 9.8dp、底部留白 19.6dp；候选栏总高收紧为 56.14dp，面板顶到首排键 216px、四排键与参考图逐行对齐（键宽 104.4px、键高 147.4px、pitch 181.7px）。
- **键帽材质**：去掉冷蓝渐变、顶部白色高光、斜向 sheen 与动态反光；普通键纯平涂 `#FAFAFA`、圆角 6dp、四周中性灰柔和投影；主文字 `#151515`、角标 `#8A8A8A`、拼/英副字中性灰。
- **工具栏**：候选栏圆钮放大到 15.7dp 半径（直径 31.4dp，对齐参考图 110px），圆心高度 30dp、左右边距 31.4/32dp、剪贴板间距 42.6dp，圆底 `#FAFAFA` + 极淡中性阴影；图标改为 2.4dp 粗线稿——左工具箱/公文包（保持点击切表情页）、中剪贴板、右向下 Chevron（改为收起键盘 `requestHideSelf`；设置页仍可长按空格进入）。
- **动作键禁用态**：`IME_ACTION_SEND` 输入框为空时显示参考图灰蓝禁用态 `#C7CBCF` / 文字 `#8C9093`，有文本时为浅蓝渐变 `#99B5E9→#85A6DC`；动作键可用状态纳入玻璃层缓存签名；`ImeService` 在输入框启动、光标/文本变化后 16ms 合并查询前后各 1 字符同步，空输入时点击发送不触发动作。
- 隐私体检 8 项全 OK；APK versionName 0.9.14 / versionCode 56。


## 阶段 15j（v0.9.15）：候选字打字体验优化（字号与位置保持不变）

- **候选点击容错**：候选槽位之间的窄缝、网格行列缝隙、候选上下边缘统一按最近候选命中（折叠行 12dp / 展开网格 5dp 横向容错），不再因为指尖落在缝里差几像素而没反应；候选字号、行高、左右留白、槽位位置与竖线布局完全未动。
- **滑选候选**：按住候选后横向滑动，高亮跟随指尖下的候选，松手直接上屏所指候选；按住后小幅抖动（≤8dp）仍按最初按下的候选上屏，不会误选邻居；滑出候选区再松手则取消。
- **长按防误触**：手指移动超过 8dp 立即取消长按计时，滑选途中不会误触发「长按删词 / 不再推荐」；静止 380ms 长按行为保持不变。
- **按压反馈**：浅色玻璃面板下候选/网格/「收起」的按压底色改为低透明中性深灰（原来白色在 #F5F5F5 上几乎不可见）；仅触摸期间显示，不新增常驻候选框。
- 隐私体检 8 项全 OK；APK versionName 0.9.15 / versionCode 57。

## 阶段 15k（v0.9.16）：体验修复版（流畅 / 透明 / 候选 / 联想）

- **按键更跟手**：移除玻璃倾斜反光（不再注册加速度传感器）、移除逐帧按压弹簧动画；抬手时若指尖位移在 12dp 容错半径内始终以最初按下的键为准，不再因指腹轻微滚到邻键而按错/像没按到；按下反馈改为静态半透明深灰覆层。
- **面板与键帽恢复半透明磨砂**：面板从实色 `#F5F5F5` 改回中性白半透明渐变，背后内容经模糊子窗口透出；键帽改为半透明白玻璃（默认 50 档约 57% 白），Shift / 动作键为半透明蓝，禁用发送键半透明灰；透明度继续跟随设置滑杆调节，方角、几何、图标不变。
- **玻璃层不随打字重建**：静态烘焙只依赖 宽/高/页/透明度，去掉了 Shift/Caps/Auto/动作键启用状态签名；Shift 与动作键底色改为每帧动态绘制，首次输入使发送键亮起时不再重建整张键盘位图。
- **候选完整显示**：折叠候选行按本行最长候选在 5→4→3→2→1 槽间自适应（字号 19.5sp、行高 32dp、位置规则不变），取消硬裁剪，4 字词不再被切边，同一行字号与基线完全统一；展开网格在出现 4 字词时自动 5 列→4 列，超长候选仅横向压缩、字号高度不变。
- **本地联想增强**：新增纯本地 `LocalPredictor`，记录用户连续上屏的汉语词对（A→B，最多 600 对，SharedPreferences 持久化，零网络零权限），联想时按本地习惯把学到的下一词排到前面并可与引擎候选合并；纯本地词被选中时直接上屏并按新词继续联想；设置页「重置学习数据」会同步清空本地词对。
- 隐私体检 8 项全 OK；APK versionName 0.9.16 / versionCode 58。

## 阶段 15l（v0.9.17）：候选栏加高

- 折叠候选行高度 32dp → 40dp（候选栏总高约 56.14dp → 64.14dp），字号 19.5sp、槽位算法与键盘布局规则不变，候选更好点、纵向更舒展；空闲工具栏圆心同步下移到 32dp 保持居中。展开网格行高仍为 32dp。
- 隐私体检 8 项全 OK；APK versionName 0.9.17 / versionCode 59。

## 阶段 15m（v0.9.18）：候选栏再加长

- 折叠候选行高度 40dp → 52dp（候选栏总高约 76.14dp），字号 19.5sp 与槽位规则不变；空闲工具栏圆心同步下移到 38dp 保持居中。
- 隐私体检 8 项全 OK；APK versionName 0.9.18 / versionCode 60。

## 阶段 15n（v0.9.19）：候选栏左右加长（恢复原高度）

- 候选栏恢复原高度（候选行 32dp、总高约 56.14dp、工具栏圆心 30dp）。
- 左右留白 9dp → 4dp；候选数不超过可见槽位上限（无展开箭头）时，不再在右侧空预留 42dp，候选行横向用满整屏宽度（有更多候选时仍为竖线/箭头保留 42dp）。展开网格左右留白同步收窄。
- 隐私体检 8 项全 OK；APK versionName 0.9.19 / versionCode 61。

## 阶段 15o（v0.9.20）：候选字号略缩小，多显示一个字

- 候选栏折叠行与展开网格字号 19.5sp → 17.5sp（仍全行统一）；在整屏可用宽度下 4 字候选可放进 5 槽，一行能多显示 1 个候选，不再为此退回 4 槽。
- 隐私体检 8 项全 OK；APK versionName 0.9.20 / versionCode 62。

## 阶段 15q（v0.9.21）：数字键盘九宫格重设计

- 数字页改为 4 列等宽：左侧 3×3 保持 1-9 九宫格，右侧一列依次为退格 / 符号 / ABC；底行 逗号 / 0 / 小数点 / 动作键（完成·发送），新增的数字页动作键同步编辑器动作文字与禁用态。
- 数字键改为电话盘式排版：大号数字居中略上，2-9 下方配灰色电话盘字母（ABC/DEF/…/WXYZ），0 下方配「+」；键间距统一 5dp，不再出现三列超宽长条键。
- 隐私体检 8 项全 OK；APK versionName 0.9.21 / versionCode 63。

## 阶段 15r（v0.9.22）：候选行按自然字宽排布，间距统一

- 折叠候选行不再用等宽槽位居中（两字词两侧空很大、三字词挤在一起）；改为按每个候选的自然宽度从左到右排列，词间距在 14~30dp 之间统一均分并整体水平居中，放得下几个显示几个（最多 5 个）。
- 触摸热区随文字两侧各延伸半个词间距，候选之间无缝覆盖；字号仍统一 17.5sp，不裁切。
- 隐私体检 8 项全 OK；APK versionName 0.9.22 / versionCode 64。

## 阶段 15s（v0.9.23）：组字候选按拼音音节数过滤

- 输入 nihao（2 音节）时，组字候选只保留纯汉字且字数与音节数相同的词（你好、拟好等），不再把「你好像 / 你好好 / 你好多」等 3 字短语混在拼音候选里；过滤后的展示下标仍映射回引擎候选下标，点选/长按/滑选不受影响。
- 选中「你好」上屏后进入联想态，引擎的联想候选（像 / 好 / 多 / 吗…）与本地学习词正常出现，不再受音节数过滤限制。
- 隐私体检 8 项全 OK；APK versionName 0.9.23 / versionCode 65。

## 阶段 15t（v0.9.24）：体积与输入热路径稳妥优化

- **拼音词库裁剪长尾**：保留全部单字词与双字词；三字词保留 weight≥100；四字及以上词组保留 weight≥500（快捷短语、表结构与查询接口不变）。词条 953,725 → 530,973，`msime-pinyin.db` 73.9 MB → 36.4 MB；`DictInstaller.DATA_VERSION` 2.0.41 → 2.0.42、Rust `DICT_CONTENT_ID` 同步更新为 `dict-v2_0_42`，新包首次启动会重新解压并重建工作词库，旧安装可直接覆盖升级。
- **release 开启 R8 压缩与资源缩减**：`isMinifyEnabled=true`、`isShrinkResources=true`，保留 NativeBridge 的 JNI 类名/native 方法名；沿用 debug 签名保证覆盖安装；APK 53 MB → 26 MB（classes.dex 16.8 MB → 1.35 MB）。
- **键盘静态玻璃层烘焙文字**：普通键的玻璃底与文字一起烘焙进静态位图，每帧只动态绘制 Shift / 动作键 / 中英键与按下反馈、预览，不再重复绘制几十颗普通键的图标与文字。
- **候选栏宽度缓存**：每批候选只 `measureText` 一次，槽位数判定、箭头预留判定、展开网格列数共用缓存宽度，避免每次按键/每帧重复测量与临时数组分配。
- 隐私体检 8 项全 OK；APK versionName 0.9.24 / versionCode 66。


## 阶段 15u（v0.9.25）：输入准确率优先（词频调频 / 中英混输 / 音节数过滤 / 退格滑删）

- **候选音节数过滤落地**：组字态纯汉字候选的字数必须等于拼音音节数（nihao 只保留你好、拟好等 2 字词，不再混入「你好像」等 3 字短语），英文/符号/混合候选放行；过滤后仍保留原引擎候选下标映射，点选、滑选、长按删除全部正常；联想态不按音节数过滤。
- **个人词频置顶**：引擎开启 `FrequencyAdjustmentMode::Pin`（触发次数 1），用户点选非首选候选后，下次输入同一拼音直接把它放到首位；在设置「重置学习数据」中可清空。
- **中英混输**：打开 `mixed_candidates` 与英文混输候选，中文模式下直接输入 meeting / wifi / PDF 等英文词即可在候选栏点选，不必先切到英文键盘。
- **退格键左滑连删**：按住退格键向左滑，每 14dp 删除一个字符（组字中删一个拼音字母），滑动过程中不会误触发邻键；原有点按、长按连删保持不变。
- 隐私体检 8 项全 OK；APK versionName 0.9.25 / versionCode 67。

## 阶段 15v（v0.9.26）：候选栏 6 槽位、展开向下覆盖键盘、网格对齐修复

- **折叠候选一行最多 6 个**：默认候选个数 5 → 6，设置项可选 4 / 5 / 6；等宽槽位按可用宽度均分，长词仍自动减少槽位而不压缩字号。
- **候选展开改为向下覆盖键盘**：根布局改为 FrameLayout，竖向列固定保留折叠候选栏高度（56.14dp），CandidateBar 作为上层覆盖视图只改变自身高度，展开 5 列网格时盖住下方键盘，键盘键位与容器高度不再被顶开或重排；展开层自绘不透明浅色底，避免键帽文字透出。
- **修复展开候选偏移**：展开网格列数固定为 5 列，不再因本批候选里出现长词而在 4 / 5 列间切换导致整批格子宽度和文字位置跳动；超长候选仅在格内按中心水平压缩。
- 隐私体检 8 项全 OK；APK versionName 0.9.26 / versionCode 68。

## 阶段 15w（v0.9.27）：跟随系统黑夜模式

- **自动深浅色切换**：读取系统 `Configuration.UI_MODE_NIGHT_YES`，系统深色模式下自动切为实色黑夜键盘（面板 #050505、键帽 #2A2A2A、浅色文字），浅色模式保持液态玻璃；监听 `onConfigurationChanged` 且每次弹出键盘同步，系统切换主题时立即换肤。
- **黑夜候选栏**：深色下候选文字浅色、首选蓝字 + 深灰圆角高亮底块（类似系统深色输入法），展开网格铺 #050505 不透明底覆盖键盘。
- **深色动作键**：输入框为空禁用时动作键使用与普通键一致的深灰底 + 暗灰文字，可用时恢复蓝色。
- 隐私体检 8 项全 OK；APK versionName 0.9.27 / versionCode 69。

## 阶段 15x（v0.9.28）：8 候选窄栏 + 更易按的大键盘

- **候选栏一行 8 个**：默认显示 8 个候选（设置可选 4 / 6 / 8），候选字号 17.5 → 14.5sp，拼音行 14.5 → 13.5sp，展开网格字号 17.5 → 15.5sp；仍为固定槽位，长词自动减槽不压字号。
- **键盘加大**：默认高度比例 1.0 → 1.18，键高上限 66 → 84dp，横向键缝 5 → 4dp、行缝 9.8 → 9dp，键帽更宽更高；设置项提供 标准(1.18) / 大(1.30) / 超大(1.40)。
- **按键命中容错加强**：键缝/边缘最近邻容错半径 12 → 16dp，落在键缝、行缝和边距时仍归入最近键，减少按空。
- 隐私体检 8 项全 OK；APK versionName 0.9.28 / versionCode 70。

## 阶段 15y（v0.9.29）：Bug 审查修复 + 合并最新雾凇拼音词库

### Bug 审查与修复
- **高频长词被误裁（准确率回归）**：v0.9.24 裁剪词库时对 4 字及以上统一用 weight≥500，但原库中「笔记本电脑 / 黑龙江省 / 马克思主义 / 党总支」等常用词权重只有 28~488，全部被删导致打不出来。本次用最新雾凇拼音基础词库补齐高频缺失词（新增 50,386 条），单测核对 5 音节/4 音节/3 音节表均能查到。
- **候选个数/键盘高度旧设置档位失配**：旧版保存的 keyboard height 0.9/1.0/1.08 在设置页没有对应新档位、旧候选数 5 也没有对应 chip，导致“无选中项”。Prefs 统一迁移：高度 <1.1 → 1.18；候选数 4 保留、5→6、6/7+→8，与设置页 4/6/8 与 标准/大/超大 对齐。
- 词库替换后同步升级 `DictInstaller.DATA_VERSION` 2.0.42 → 2.0.43、Rust `DICT_CONTENT_ID` → `dict-v2_0_43`，确保老安装覆盖升级后重建工作词库，不读旧缓存。

### 新增 GitHub 流行词库
- 来源：[iDvel/rime-ice](https://github.com/iDvel/rime-ice)（雾凇拼音，GitHub 上最流行的中文输入法词库之一，GPL-3.0），固定提交 `a324536f15d62f0f46315c4ee93f58d01d294342`（2026-12-14）的 `cn_dicts/base.dict.yaml`。
- 合并规则（脚本 `scripts/merge-rime-ice.py`）：只补当前库缺失的 `(全拼, 词)`，不改已有词条与权重；2 音节全部缺失词（422 条内）、3~5 音节 weight≥100 的缺失词；带调拼音去调转 `key/jp/value/weight` 并分表，词频封顶 1,000,000。
- 新增 50,386 条，合并后 581,359 条；`msime-pinyin.db` 36.4 MB → 40.5 MB，APK 26 MB → 28 MB；新增 `licenses/rime-ice-NOTICE.md` 署名与改动说明。
- 隐私体检 8 项全 OK；APK versionName 0.9.29 / versionCode 71。
