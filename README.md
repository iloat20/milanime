# MiniIME

本地离线、默认 8 候选、带端侧整句模型 / 滑行输入 / 神经校对 / 注意力 Seq2Seq 拼音纠错 / 已上屏记忆的安卓拼音输入法（`v0.9.71` / `versionCode 113`）。

- **包名**：`com.example.miniime`
- **技术路线**：Kotlin 输入法服务 + Jetpack Compose 键盘表面（键盘/候选栏/展开网格） + Rust 拼音引擎（`msime-engine 0.2.0`）+ JNI
- **零业务权限**：不声明麦克风/`RECORD_AUDIO`、INTERNET、网络状态、存储、震动等任何业务权限（仅保留输入法服务必需的 `BIND_INPUT_METHOD` 保护）；`allowBackup=false`、`usesCleartextTraffic=false`
- **完全离线**：中文词库、bigram/trigram 整句模型、英文滑行词表、纯 Kotlin 端侧神经校对、下一词联想、自学习与已上屏记忆全部在本机运行；无账号、无遥测、无广告 SDK
- **无障碍与跟手性**：按键抬手容错、多指独立跟踪、滑行/连删/长按均原生 Compose 手势实现；Compose 语义树已保留接入位，逐键 TalkBack 虚拟节点仍待补齐
- **原生 Backdrop 液态玻璃**：编译目标升级到 Android 17 QPR2（SDK 37.2），候选栏展开网格使用 `View.setBackdropRenderEffect()` 实时模糊下方键帽并提升饱和度，叠加半透明磨砂底；旧系统自动回退实色底。键盘背后的其他 App 仍由跨窗口背景模糊（`setBackgroundBlurRadius`）处理
- **Insets 驱动的显隐动效**：Android 17 QPR2 使用 `ViewTreeObserver.WindowInsetsAnimationListener`（仅 `onPrepare`/`onEnd`，无逐帧回调）观察键盘过渡，并通过 `InputMethodManager.setImeShow/HideAnimationDurationOverrideMillis()` 请求 220ms/180ms 显隐时长；动画期间挂起底部 padding 刷新，结束后补一次，避免每帧重排。API 30–36 回退到 `View.setWindowInsetsAnimationCallback`，`onProgress` 只透传 Insets 不触发布局
- **内联自动填充建议**：`res/xml/method.xml` 开启 `supportsInlineSuggestions`；Android 11+ 通过 `onCreateInlineSuggestionsRequest()` 请求最多 5 枚轻量芯片，`onInlineSuggestionsResponse()` 把系统自动填充服务返回的 `InlineContentView` 承载在候选栏位置，不新增权限、不读取/记录建议内容；开始输入、切换输入框或隐藏键盘时自动清空
- **hintLocales 语言预切换**：进入新输入框时读取 `EditorInfo.hintLocales`（`zh-CN` → 中文全拼、`en-US` → 英文），展示对应键盘输入链路与词库；无提示时对邮箱/URI 输入类型及 `IME_FLAG_FORCE_ASCII` 兜底英文；同一输入框内 `restarting=true` 不覆盖用户手动切换
- **仅 arm64-v8a**
- **JNI 边界**：只传 `String` / `String[]` / `int` / `boolean`，不传复杂对象
- **依赖白名单**：Compose BOM（UI/Foundation/Runtime）+ activity-compose + Vitro（设置页玻璃预览）+ TensorFlow Lite 2.16.1（仅端侧拼音纠错推理，随 APK 内置 arm64 库）；测试期仅 JUnit 4.13.2（不进入 APK）；Rust 仅 `jni`、`msime-engine`、`rusqlite`（无 ONNX Runtime、无网络库）

## 已实现能力

| 能力 | 说明 |
|---|---|
| 全拼输入 | 26 键全键盘 + 常见模糊音（zh/z、ch/c、sh/s、n/l、an/ang、en/eng、in/ing、ian/iang、uan/uang）；首帧后后台初始化引擎，词典首次后台解压 + fsync 原子落盘 |
| 候选栏 | 固定高度两行（上拼音/下候选），单字默认 **8 个**、两字词最多 6 个；**三字/四字候选固定显示 5 个且不压缩字号/文字**（设置页 4/6/8），首选高亮块 + 展开网格（最多 30 个），状态切换 120ms 缓出动效 |
| 候选重排 | `CandidateRanker`：纯英文精确匹配置顶、末尾英文混输补全（`wo'yao'meeting` → `我要meeting`）、末尾重复字母纠错（`zhong'guoo`/`shijiee` → 中国/世界）、本地搭配前置、重复候选去重 |
| 小 LLM 增强包（可选） | 不内置大模型权重；设置页通过系统文件选择器导入本地 GGUF 小模型（如 Qwen2.5-0.5B-Instruct Q4_K_M 约 469 MB，默认关闭）。裁剪版 llama.cpp 纯 CPU 静态库（`libminiime_llm.so`）mmap 加载，独立 `MiniIME-llm` 线程；普通输入框停顿 380 ms 后对前 5 个候选批量打分（prompt 只前向一次、候选间复用 prompt KV），仅当候选超过引擎首选 0.35 平均 log-prob 裕量才改首位，否则只重排尾部；敏感输入框/英文模式/键盘隐藏时禁用，按键不等待、过期结果按序号丢弃；`onTrimMemory` 仅在真实内存压力（排除 `UI_HIDDEN`）释放模型，窗口可见后按需重载；无网络权限、不上传不记录输入内容 |
| 拼音纠错（Seq2Seq） | 内置 `models/pinyin_seq2seq.tflite`（271 KB，动态范围 int8，约 5.3M MACs）：Encoder 自注意力 + 每字符 3 槽位的交叉注意力 Decoder，对切不成合法全拼的含噪串（如 `zhonngguo` → `zhongguo`、`nihoa` → `nihao`）在拼音层做序列转录；输出串优先与 `PinyinCorrection` 规则变体合并后交给 Rust 引擎结合词频/上下文试算，模型不可用时静默降级；TFLite 推理放到按键之外的单线程后台预计算并缓存结果，按键路径只查内存，完成后回主线程刷新候选；不联网、不记录输入内容 |
| 本地学习 | 仅保留自学习词库（已取消个人词库）：引擎词频、next-word prediction、`LocalPredictor` 本地词对（最多 600 对）；`TypedHistory` 记录同一拼音上次上屏的字/词，下次输入自动置顶（最多 300 组，600ms 防抖落盘）；密码 / `IME_FLAG_NO_PERSONALIZED_LEARNING` 输入框关闭学习、联想、上下文与校对 |
| 中英混输 / 英文 | 中文组字时并入英文词；`拼/英` 切换直接英文上屏；英文空格前经纯 Kotlin 端侧小模型校对（权重由 ONNX 模型离线导出并做 parity 校验）（编辑距离 ≤2 候选 + 有界 DP + 复用缓冲，模型缺失静默降级） |
| 滑行输入 | 中文把轨迹整串喂引擎一次刷新；英文由 `SwipeDecoder` 用本地 SCOWL 前 12000 高频词打分（按真实 QWERTY 三行邻键，Top-8 插入、零分配 LCS）；滑行词表与校对器在引擎就绪后后台预热 |
| 剪贴板历史 | 本地最多 30 条，后台也持续采集（不依赖键盘可见），去重、自动持久化、面板点选上屏 / 长按删除 / 清空 |
| 渲染优化 | 候选栏改为 `CandidateBarDirtyView` + `CandidateDiffPlanner` 脏矩形差分（候选变化只重画变化槽位，光标闪烁只 invalidate 光标小矩形）；键盘静态键面由独立 `MiniIME-skin` 线程渲染成 Bitmap 缓存，按压层按每键独立小 Canvas 只重绘被按键，预览层独立重组；液态玻璃模糊仍走独立子窗口/Backdrop |
| 外观 | 深色扁平键盘 + 浅色/深色液态玻璃（Compose 状态驱动绘制 + 窗口模糊子窗口 `TYPE_APPLICATION_MEDIA`，不支持模糊自动回退清晰半透明）；可选圆角、背景不透明度、模糊强度、键盘高度 1.10/1.24/1.38、候选字号 12~18sp、按键预览 |
| 触摸韧性 | Compose 画布级多点触控；按键间隙/行间距按最近键命中并将指针坐标平移进该键，后续 MOVE/UP 沿用同一偏移，消除布局 margin 死区；多指独立跟踪，不依赖 View pressed 状态 |
| 按键/解码线程 | 所有 `NativeBridge` 引擎调用串行到专用 `MiniIME-engine` 线程（Rust `thread_local` 会话固定归属该线程）；按键热路径异步提交并只应用最新一代快照，主线程不再同步跑词典查询/解码；`SelectionEchoTracker` 忽略自己提交后的迟到选区回声，只有光标明确移出有效组字范围才取消组字；键间空隙由 `KeyHitArea` 最近键命中兜底 |
| 性能基线 | 端侧 `PerformanceMetrics` 内存环形缓冲记录每键延迟、引擎解码耗时与 `FrameMetrics` 帧总耗时，输出 P50/P99 与 jank 比例（不写盘、不记录输入内容）；`scripts/perf-baseline.sh` 提供 adb FrameTimeline/Perfetto 真机采集流程（无设备输出 BLOCKED）；`scripts/perf-regression.sh` 跑主机确定性 FrameTimeline 夹具 + 重排 held-out 评估并对照 `perf/host-frame-baseline.json` 做 P50/P99/掉帧回归门禁（v0.9.70 开发机 x86_64：`host_bench` 1500 键总解码 P50 0.263 ms / P99 0.427 ms，重排层 P50 53 µs / P99 137 µs；多词 3720 键夹具重排 P50 48 µs / P99 97 µs、120/60Hz 虚拟 vsync 掉帧 0；重排 hold-out 成对排序 307/340=90.29%、首位一致 58/68=85.29%；真机数据仍待设备采集） |
| 行为 | 无震动、无音效、不做简繁转换、无统计；候选与上屏固定简体 |

## 目录结构

```
MiniIME/
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── dict/            # msime-pinyin.db / english.db / bigram.bin / trigram.bin + 许可证
│       │   └── models/          # english_proofreader.onnx（10→16→1 MLP）+ pinyin_seq2seq.tflite（271 KB 离线拼音纠错）
│       ├── java/com/example/miniime/
│       │   ├── ImeService.kt          # 生命周期、按键状态机、JNI 调用、后台预热
│       │   ├── ComposeInputView.kt    # Compose 键盘表面/候选栏/触摸滑行/展开层
│       │   ├── ImeInsetsAnimation.kt  # Android 17 QPR2 Insets 动画观察与显隐时长覆盖
│       │   ├── InlineSuggestionCompat.kt # Android 11+ 内联自动填充建议兼容层
│       │   ├── HintLocalePolicy.kt    # EditorInfo.hintLocales 语言预切换策略
│       │   ├── InsetsPolicy.kt        # Insets 刷新闸门与底部避让计算
│       │   ├── （原 KeyboardView/CandidateBar 自绘实现已移除）
│       │   ├── CandidateRanker.kt     # 候选重排（纯 Kotlin）
│       │   ├── PreferenceRules.kt     # 偏好归一化（纯 Kotlin，可 JVM 自测）
│       │   ├── Prefs.kt               # SharedPreferences 偏好
│       │   ├── LocalPredictor.kt      # 本地词对联想与防抖持久化
│       │   ├── NeuralProofreader.kt   # 端侧英文校对（纯 Kotlin MLP）
│       │   ├── PinyinSeq2SeqCorrector.kt # TFLite 离线拼音纠错推理
│       │   ├── PinyinSeq2SeqCodec.kt  # 模型 token 编解码（可 JVM 单测）
│       │   ├── SwipeDecoder.kt        # 英文滑行解码
│       │   ├── TypedHistory.kt        # 已上屏文本记忆与持久化（同拼音置顶）
│       │   ├── DictInstaller.kt       # 词典原子安装与校验
│       │   ├── NativeBridge.kt        # JNI 声明
│       │   ├── SettingsActivity.kt    # 设置/关于
│       │   ├── ClipboardStore.kt / ClipboardPanel.kt
│       │   └── GlassBlurWindow.kt / GlassPreview.kt
│       └── res/ + jniLibs/arm64-v8a/libminiime.so
├── rust/
│   ├── src/lib.rs                     # JNI 导出（只做类型转换与转发）
│   ├── src/engine.rs                  # msime-engine 适配层 + Rust 单元测试
│   └── examples/                      # host_bench / host_eval / host_smoke
├── scripts/
│   ├── build-rust.sh
│   ├── check-privacy.sh               # 9 项隐私/行为体检
│   ├── run-selftest.sh                # 纯 JVM 逻辑回归（93 项断言）
│   ├── selftest/RankerSelfTest.java
│   ├── bench-host.sh
│   ├── export_proofreader_weights.py  # ONNX 权重 → 纯 Kotlin 模型
│   ├── verify-all.sh                  # 零网络/JNI/数据版本/Rust/JVM 一键门禁
│   ├── train_proofreader_onnx.py
│   └── train_pinyin_seq2seq.py        # 离线训练/量化导出拼音纠错模型
├── README.md
├── OFFLINE_ARCHITECTURE_AUDIT.md
├── BENCHMARK.md
├── V0.9.36_ENGINEERING_POLISH_REPORT.md
├── V0.9.37_W0_W1_ENGINEERING_REPORT.md
├── V0.9.38_W2_ACCESSIBILITY_REPORT.md
├── V0.9.39_NATIVE_BACKDROP_GLASS_REPORT.md
├── V0.9.46_STALE_PENDING_KEYS_FIX_REPORT.md
├── V0.9.47_P1_P2_COMPLETION_REPORT.md
└── V0.9.48_NEURAL_RERANK_REPORT.md
```

## 构建与验证

环境：JDK 17、Android SDK（compileSdk/targetSdk 37，minSdk 26，build-tools 36.0.0）、NDK 30.0.16248370、Rust edition 2024 + cargo-ndk。

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$ANDROID_HOME/build-tools/36.0.0:$PATH"

# 1. 交叉编译 Rust 引擎（仅在 Rust 改动时需要）
./scripts/build-rust.sh

# 2. 构建 release APK（已配置 R8 + 资源缩减，沿用 debug 签名便于覆盖安装）
./gradlew :app:assembleRelease --console=plain

# 3. 验证
cargo test --manifest-path rust/Cargo.toml --offline   # Rust 单元测试
./scripts/run-selftest.sh                               # JVM 逻辑回归（需先构建）
./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk
./scripts/bench-host.sh                                 # host 引擎 7600 键基准

# 4. 安装 / 启用
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell ime enable com.example.miniime/.ImeService
adb shell ime set com.example.miniime/.ImeService
```

## 离线数据与体积

- 词典来源：`msime-engine-data-quanpin-2.0.41` 合并 rime-ice；许可证（MPL-2.0 / GPL-3.0 / CC-BY-SA-4.0）随 `assets/dict/licenses/` 打包。
- 整句模型：`msime-bigram.bin` + `msime-trigram.bin`（各约 12 MB，中文维基词序列统计，CC BY-SA 4.0）；缺失时引擎自动降级。
- 英文校对模型：`english_proofreader.onnx`（1,051 字节，仅作权重来源与 parity 基准；运行时由 `EnglishProofreaderModel` 纯 Kotlin 推理，`MIN_SCORE=0.88` 且需领先次优）。
- 首次启用会后台解压 `assets/dict` 到 `filesDir/dict`，随后引擎复制代次词库到 `filesDir/msime/user/dictionaries/`；之后启动零拷贝。
- 神经整句重排：`sentence-model.safetensors`（chinese-ime-lm 4M int8，4.5 MB，Apache-2.0，全部本地推理，无网络）。
- 小 LLM 增强包：不随 APK 分发模型权重（避免安装包膨胀与许可证绑定），由用户自备 GGUF 并通过设置页导入到 `filesDir/llm/pack.gguf`（校验 `GGUF` magic 与 ≥4 MB，可一键移除）；运行时为 `libminiime_llm.so`（llama.cpp 纯 CPU 裁剪源码，MIT，许可证保留在 `app/src/main/cpp/llama.cpp/licenses/`），权重经 mmap 映射，不反序列化进 Java 堆。主机 x86_64 2 线程实测 Qwen2.5-0.5B-Instruct-Q4_K_M 批量打分 5 个候选约 1.7–2.0 s（prompt 前向占主要成本，候选间回滚/复用 prompt KV）；Qwen 对“公园/公园里”评分显著高于同音错词（-8.10/-7.59 vs -11.35/-11.28/-11.31）。安卓真机延迟与内存占用因无设备尚未测量（BLOCKED）。
- 当前 release APK 约 **59.6 MB**（62,456,635 B；arm64-v8a 单 ABI；R8 压缩后，含新增 5.1 MB `libminiime_llm.so`）。

## 设计约束

- 无 INTERNET / 网络状态权限，无遥测、云联想、账号体系。
- 偏好直接保存在本机 SharedPreferences；学习数据可在设置页一键重置（自动清空学习目录、隐藏词表与本地词对缓存）。
- 候选栏固定高度、字号全行统一、不压缩字形；默认方角，圆角可选；保留工具栏图标布局几何。
- 无震动、无按键音、无系统彩色 emoji；不做繁体转换。
- 已知限制：真机 TalkBack 完整走查与 Android 17 QPR2 展开候选视觉验收仍待真机完成；首次词典解压期间的按键会排队回放（最多 64 个），不再丢失；无 adb 真机时 FrameTimeline/Perfetto 基线记为 BLOCKED，当前只有主机侧基准与端侧聚合采集代码。
- 路线状态（v0.9.72）：按《内存与生命周期 / 功耗与后台 / 按键路径 / 候选栏与网格》完成逐项审计（见 `MEMORY_BACKGROUND_AUDIT.md`）：新增 `LlmPendingQueue` 单飞背压（同时最多 1 个执行中 + 1 个待执行，旧请求覆盖丢弃）与 `CandidateLayoutCache` 候选栏槽位几何跨帧缓存；确认 `onTrimMemory` 仅真实内存压力释放小 LLM、`UI_HIDDEN` 保留暖缓存，隐藏期间无周期轮询；26 键无九键路径；候选上限 30 且单 Canvas 绘制，无需批量建 View；词库 SQLite `mmap_size`、n-gram/gram 索引与重排/GGUF 权重均只读 mmap；整句模型 4.5 MB 仍由第三方引擎读入，列为剩余优化项。
- 路线状态（v0.9.71）：新增可选小 LLM 语义增强包（默认关闭、需本地导入 GGUF；独立线程+单飞背压，失败/关闭自动回落现有 n-gram/整句重排基线）；`onTrimMemory` 区分 `UI_HIDDEN` 与真实内存压力，隐藏时仅停异步任务并保留暖缓存，内存压力才释放模型，窗口重新可见按需重载。无真机，真机内存/延迟/耗电仍 BLOCKED。
- 路线状态（v0.9.70）：已落地主线程外解码/异步预解码缓存/选区回声与键间死区/候选栏脏矩形差分绘制/每键独立按压小层/独立皮肤渲染线程；因果 Transformer 重排层（VOCAB=1024、36,944 B mmap int8 权重、高频汉字查表、前缀 KV 缓存复用、log-Z 回归头、NEON）已接入并测得主机重排 P50 48–53 µs/P99 97–137 µs；权重由本地词典字频统计离线构建（非随机），hold-out 成对排序 90.29%、首位一致 85.29%，并纳入 `scripts/perf-regression.sh` 回归门禁。限制：重量级神经语义能力仍由现有 4 MB int8 整句重排与 TFLite Seq2Seq 纠错承担；真机 FrameTimeline/Perfetto 与每键 P50/P99 因无 adb 设备仍 BLOCKED，主机确定性夹具不能替代真机轨迹。
- P1/P2 收尾（v0.9.47）：自动学习/自动造词开关、学习库 20 万条/20MB 自动淘汰、个人短语后台同步、Rime `.dict.yaml` 词库导入已完成。
- 神经整句重排（v0.9.48）：已接入 chinese-ime-lm 4M 本地 int8 模型（设置页可开关，缺失/关闭自动回退 n-gram）；扁平 ByteArray JNI 按收益暂不做，低内存 mmap 分档需本地补丁引擎，未纳入。
