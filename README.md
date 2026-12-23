# 米兰键盘（milanime）

> 当前正式中文名「米兰键盘」，英文标识与设置页英文显示名统一为 `milanime`（全小写）。v0.9.108 起包名 `com.milanime`、Rust crate、JNI 导出、原生库 `libmilanime.so` 与交付 APK 文件名全部统一为 `milanime`（小 LLM 增强 `libmilanime_llm.so` 已于 v0.9.134 移除）。

本地离线、默认 8 候选、带端侧整句模型 / 神经校对 / 拼音纠错 / 已上屏记忆的安卓拼音输入法（`v0.9.159` / `versionCode 200`，包名 `com.milanime`，中文名「米兰键盘」）。

- **包名**：`com.milanime`（v0.9.108 起由旧包名统一改为 `com.milanime`；因包名变更，旧版无法覆盖安装，旧学习数据不迁移）
- **技术路线**：Kotlin 输入法服务 + 纯原生 View/Canvas 自绘键盘表面（NativeInputView = CandidateBar + KeyboardView；不依赖 Compose）+ Rust 拼音引擎（`msime-engine 0.2.0`）+ JNI
- **零业务权限**：不声明麦克风/`RECORD_AUDIO`、INTERNET、网络状态、存储、震动等任何业务权限（仅保留输入法服务必需的 `BIND_INPUT_METHOD` 保护）；`allowBackup=false`、`usesCleartextTraffic=false`
- **完全离线**：中文词库、bigram/trigram 整句模型、4.5 MiB 本地整句重排模型（默认开启，v0.9.97 起后台异步评分 + 结果缓存，按键线程不等待长推理）、36.9 KB int8 神经重排（默认开启，可手动关闭）、纯 Kotlin 端侧拼音校对、下一词联想、自学习与已上屏记忆全部在本机运行；无账号、无遥测、无广告 SDK
- **无障碍与跟手性**：按键抬手容错、多指独立跟踪、点按/长按连删/空格滑动移光标均原生自绘手势实现（v0.9.84 起已移除滑行输入）；Compose 语义树已保留接入位，逐键 TalkBack 虚拟节点仍待补齐
- **原生 Backdrop 液态玻璃**：编译目标升级到 Android 17 QPR2（SDK 37.2），候选栏展开网格使用 `View.setBackdropRenderEffect()` 实时模糊下方键帽并提升饱和度，叠加半透明磨砂底；旧系统自动回退实色底。键盘背后的其他 App 仍由跨窗口背景模糊（`setBackgroundBlurRadius`）处理
- **Insets 驱动的显隐动效**：Android 17 QPR2 使用 `ViewTreeObserver.WindowInsetsAnimationListener`（仅 `onPrepare`/`onEnd`，无逐帧回调）观察键盘过渡，并通过 `InputMethodManager.setImeShow/HideAnimationDurationOverrideMillis()` 请求 220ms/180ms 显隐时长；动画期间挂起底部 padding 刷新，结束后补一次，避免每帧重排。API 30–36 回退到 `View.setWindowInsetsAnimationCallback`，`onProgress` 只透传 Insets 不触发布局
- **内联自动填充建议**：`res/xml/method.xml` 开启 `supportsInlineSuggestions`；Android 11+ 通过 `onCreateInlineSuggestionsRequest()` 请求最多 5 枚轻量芯片，`onInlineSuggestionsResponse()` 把系统自动填充服务返回的 `InlineContentView` 承载在候选栏位置，不新增权限、不读取/记录建议内容；开始输入、切换输入框或隐藏键盘时自动清空
- **hintLocales 语言预切换**：进入新输入框时读取 `EditorInfo.hintLocales`（`zh-CN` → 中文全拼、`en-US` → 英文），展示对应键盘输入链路与词库；无提示时对邮箱/URI 输入类型及 `IME_FLAG_FORCE_ASCII` 兜底英文；同一输入框内 `restarting=true` 不覆盖用户手动切换
- **仅 arm64-v8a**
- **JNI 边界**：只传 `String` / `String[]` / `int` / `boolean`，不传复杂对象
- **依赖白名单**：TensorFlow Lite 2.17.0（仅端侧拼音纠错推理，随 APK 内置 arm64 库）；测试期仅 JUnit 4.13.2（不进入 APK）；Rust 仅 `jni`、`msime-engine`、`rusqlite`（无 Compose、无 Vitro、无 ONNX Runtime、无网络库）

## 已实现能力

| 能力 | 说明 |
|---|---|
| 全拼输入 | 26 键全键盘 + 全部 11 组模糊音默认开启（zh/z、ch/c、sh/s、n/l、f/h、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang；设置页可整体开关）；首帧后后台初始化引擎，词典首次后台解压 + fsync 原子落盘 |
| 候选栏 | 固定高度两行（上拼音/下候选），单字默认 **8 个**、两字词最多 6 个；**三字/四字候选固定显示 5 个且不压缩字号/文字**（设置页 4/6/8），首选高亮块 + 展开网格（最多 80 个，首行固定、下方滚动），状态切换 120ms 缓出动效 |
| 候选重排 | `CandidateRanker`：拼音精确匹配/英文原样精确候选置顶、末尾重复字母纠错（`zhong'guoo`/`shijiee` → 中国/世界）、本地搭配前置、重复候选去重；v0.9.96 起全链路携带候选来源标签并在排序/配额层隔离；v0.9.97 按用户要求暂时移除英文混输补全/英文尾词合成（`wo'yao'meeting` 不再合成 `我要meeting`） |
| 拼音纠错（Seq2Seq） | 内置 `models/pinyin_seq2seq.tflite`（271 KB，动态范围 int8，约 5.3M MACs）：Encoder 自注意力 + 每字符 3 槽位的交叉注意力 Decoder，对切不成合法全拼的含噪串（如 `zhonngguo` → `zhongguo`、`nihoa` → `nihao`）在拼音层做序列转录；输出串优先与 `PinyinCorrection` 规则变体合并后交给 Rust 引擎结合词频/上下文试算，模型不可用时静默降级；TFLite 推理放到按键之外的单线程后台预计算并缓存结果，按键路径只查内存，完成后回主线程刷新候选；不联网、不记录输入内容 |
| 本地学习 | 仅保留自学习词库（已取消个人词库）：引擎词频、next-word prediction、`LocalPredictor` 本地词对（最多 600 对）；`TypedHistory` 记录同一拼音上次上屏的字/词，下次输入自动置顶（最多 300 组，600ms 防抖落盘）；密码 / `IME_FLAG_NO_PERSONALIZED_LEARNING` 输入框关闭学习、联想、上下文与校对 |
| 英文 / 拼音核心 | **v0.9.97：英文专项优化已按用户要求暂时移除，仅保留基础直输 / 拼音核心**。中文组字不再并入英文候选、不做英文前缀补全/纠错/上下文排序/英文校对/英文索引；`拼/英` 切换键保留时英文模式只做字母直接上屏与标点直输（候选栏为空、无纠错/自动替换）；`msime-english.db` 仅因引擎初始化强依赖随包保留但不走热路径查询。历史实现归档于 `archive/english_v0.9.96/` 可回滚 |
| 剪贴板历史 | 本地最多 30 条，后台也持续采集（不依赖键盘可见；密码/验证码 `privateInput` 输入框不采集），去重、自动持久化、带时间与固定元数据；深色液态玻璃面板支持点选上屏 / 固定 / 删除 / 清空 / 空态提示 |
| 渲染优化 | 候选栏改为 `CandidateBarDirtyView` + `CandidateDiffPlanner` 脏矩形差分（候选变化只重画变化槽位，光标闪烁只 invalidate 光标小矩形）；键盘静态键面由独立 `milanime-skin` 线程渲染成 Bitmap 缓存，按压层按每键独立小 Canvas 只重绘被按键，预览层独立重组；液态玻璃模糊仍走独立子窗口/Backdrop |
| 外观 | 深色扁平键盘 + 浅色/深色液态玻璃（原生 Canvas 自绘 + 窗口模糊子窗口 `TYPE_APPLICATION_MEDIA`，不支持模糊自动回退清晰半透明）；可选圆角、背景不透明度、模糊强度、键盘高度 1.10/1.24/1.38、候选字号 12~18sp、按键预览 |
| 触摸韧性 | 画布级多点触控；按键间隙/行间距由最近键命中并将指针坐标平移进该键，后续 MOVE/UP 沿用同一偏移，消除布局 margin 死区；多指独立跟踪，不依赖 View pressed 状态 |
| 按键/解码线程 | 所有 `NativeBridge` 引擎调用串行到专用 `milanime-engine` 线程（Rust `thread_local` 会话固定归属该线程）；按键热路径异步提交并只应用最新一代快照，主线程不再同步跑词典查询/解码；`SelectionEchoTracker` 忽略自己提交后的迟到选区回声，只有光标明确移出有效组字范围才取消组字；键间空隙由 `KeyHitArea` 最近键命中兜底 |
| 性能基线 | 端侧 `PerformanceMetrics` 内存环形缓冲记录每键延迟、引擎解码耗时与 `FrameMetrics` 帧总耗时，输出 P50/P99 与 jank 比例（不写盘、不记录输入内容）；`scripts/perf-baseline.sh` 提供 adb FrameTimeline/Perfetto 真机采集流程（无设备输出 BLOCKED）；`scripts/perf-regression.sh` 跑主机确定性 FrameTimeline 夹具 + 重排 held-out 评估并对照 `perf/host-frame-baseline.json` 做 P50/P99/掉帧回归门禁（v0.9.70 开发机 x86_64：`host_bench` 1500 键总解码 P50 0.263 ms / P99 0.427 ms，重排层 P50 53 µs / P99 137 µs；多词 3720 键夹具重排 P50 48 µs / P99 97 µs、120/60Hz 虚拟 vsync 掉帧 0；重排 hold-out 成对排序 307/340=90.29%、首位一致 58/68=85.29%；真机数据仍待设备采集） |
| 行为 | 无震动、无音效、不做简繁转换、无统计；候选与上屏固定简体 |

## 目录结构

```
milanime/  （应用名：米兰键盘；英文标识 milanime；包名 com.milanime）
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── dict/            # msime-pinyin.idx（运行时词典，IDXM）/ msime-pinyin.db（最小 schema 壳，约 2.3 MB）/ msime-english.db（引擎初始化强依赖，不查热路径）/ bigram.bin / trigram.bin / msime-rerank.bin / sentence-model.safetensors + 许可证
│       │   └── models/          # pinyin_seq2seq.tflite（离线拼音纠错；英文校对相关资产已移除/留档）
│       ├── java/com/milanime/
│       │   ├── ImeService.kt          # 生命周期、按键状态机、异步引擎线程、JNI 调用、后台预热
│       │   ├── NativeInputView.kt     # 默认键盘表面：候选栏 + 键盘 + 覆盖层宿主（折叠/展开/剪贴板三态等高）
│       │   ├── CandidateBar.kt        # 自绘候选栏 / 展开候选网格（覆盖键区、可滚动、右侧箭头固定锚点）
│       │   ├── KeyboardView.kt        # 自绘键盘（点按、长按连删、空格滑动移光标、按键预览）
│       │   ├── SafeInputView.kt       # 纯原生安全兜底键盘（仅测量异常时启用）
│       │   ├── ImeInputView.kt        # 输入视图统一接口
│       │   ├── ClipboardPanel.kt / ClipboardStore.kt / LearningStorage.kt
│       │   ├── PinyinCorrection.kt / TouchPredecoder.kt / CandidateRanker.kt / CandidateSpacing.kt / CandidateFilter.kt
│       │   ├── ActionCommitPolicy.kt / PreferenceRules.kt / HintLocalePolicy.kt / InsetsPolicy.kt
│       │   ├── PinyinSeq2SeqCorrector.kt / PinyinSeq2SeqCodec.kt（英文校对/英文会话/英文索引源已归档移除）
│       │   ├── NativeBridge.kt / DictInstaller.kt / CrashJournal.kt / Prefs.kt / SettingsActivity.kt
│       │   ├── ImeInsetsAnimation.kt / NativeBackdrop.kt / GlassBlurWindow.kt / BlurRefreshPolicy.kt / InlineSuggestionCompat.kt
│       │   ├── LocalPredictor.kt / TypedHistory.kt / PerformanceMetrics.kt / SelectionEchoTracker.kt / TrimMemoryPolicy.kt
│       │   ├── MilanimeApp.kt / UiConstants.kt
│       │   └── （v0.9.84 已移除：ComposeInputView / KeyboardSkinRenderer / CandidateBarDirtyView / CandidateDiffPlanner / CandidateLayoutCache / KeyHitArea / GlassPreview / SwipeDecoder）
│       └── res/ + jniLibs/arm64-v8a/libmilanime.so
├── rust/
│   ├── src/lib.rs                     # JNI 导出（只做类型转换与转发）
│   ├── src/engine.rs / rerank.rs      # msime-engine 适配层 + Rust 单元测试
│   └── examples/                      # host_bench / host_eval / host_smoke / frame_timeline_bench 等
├── scripts/
│   ├── build-rust.sh / bench-host.sh / check-privacy.sh / verify-all.sh
│   ├── perf-baseline.sh / perf-regression.sh / run-selftest.sh / selftest/RankerSelfTest.java
│   └── export_proofreader_weights.py / train_proofreader_onnx.py / merge-rime-ice.py
├── tools/                             # build_rerank_weights.py / train_pinyin_seq2seq.py
├── README.md / BENCHMARK.md / PERF_BASELINE.md / OPTIMIZATION_LOG.md / OFFLINE_ARCHITECTURE_AUDIT.md / MEMORY_BACKGROUND_AUDIT.md
└── perf/                              # 主机性能基线夹具
```

## 构建与验证

环境：JDK 17、Android SDK（compileSdk/targetSdk 37，minSdk 26，build-tools 37.0.0）、NDK 30.0.16248370、Rust edition 2024 + cargo-ndk。

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$ANDROID_HOME/build-tools/37.0.0:$PATH"

# v0.9.123 起 release 使用独立签名配置：发布机准备 keystore.properties（不入库）或 MILANIME_RELEASE_* 环境变量；
# 密钥沿用既有证书以保证覆盖安装，备份在项目目录 signing/milanime-release.keystore。
bash scripts/check-release-signing.sh


# 1. 交叉编译 Rust 引擎（仅在 Rust 改动时需要）
./scripts/build-rust.sh

# 2. 构建 release APK（已配置 R8 + 资源缩减；v0.9.123 起走独立 release 签名配置，证书与既有版本一致可覆盖安装）
# 交付只构建 release APK，不再构建或交付 debug APK
./gradlew :app:assembleRelease --console=plain

# 3. 验证
cargo test --manifest-path rust/Cargo.toml --offline   # Rust 单元测试
./scripts/run-selftest.sh                               # JVM 逻辑回归（需先构建）
./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk
./scripts/bench-host.sh                                 # host 引擎 7600 键基准

# 4. 安装 / 启用
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell ime enable com.milanime/.ImeService
adb shell ime set com.milanime/.ImeService
```

## 许可证

- 本仓库整体按 GNU GPL v3.0（`LICENSE`）分发。
- 随包词典与模型的逐项来源、署名和许可保存在 `app/src/main/assets/dict/licenses/` 与 `THIRD_PARTY_NOTICES/`；其中 rime-ice 等 GPL-3.0 数据与 CC-BY-SA 4.0 语料对再分发有同许可/署名要求，闭源发布前必须先替换这些数据。详见 `docs/ENGINEERING_REVIEW_RESPONSE_v0.9.123.md`。

## 离线数据与体积

- 词典来源：白霜拼音 `gaboolic/rime-frost`（上游提交 `e69c8d9`）核心表（8105/base/ext/others）与 21 个领域细胞词库正权重词条，叠加项目原创 TSV 词表（`sources/base-rime-frost-e69c8d9.db.gz`，DATA_VERSION 2.2.0）；上游许可 GPL-3.0 与来源说明见 `assets/dict/licenses/rime-frost-NOTICE.md` 与 `GPL-3.0.txt`。
- 整句模型：`msime-bigram.bin` + `msime-trigram.bin`（各约 12 MB，中文维基词序列统计，CC BY-SA 4.0）；缺失时引擎自动降级。
- 离线评测（v0.9.90，v0.9.97 起仅保留中文）：`eval/zh_eval.tsv`（62 条：日常/长句/简拼/错拼/多音字/人名/混输/保护场景）与中文复核/留出集，入口 `scripts/run-eval.sh`（Rust `eval_baseline` / `eval_engine` + JUnit `ZhProductEvalTest`），报告写入 `eval/eval_report_zh.txt` / `eval/eval_report_engine_{on,off}.txt` / `eval/eval_report_zh_product.txt`；全部为合成样例，无真实用户数据。**英文评测资产/脚本/测试已在 v0.9.97 按用户要求暂时移除（历史 `en_eval.tsv` 等仅作留档，不进入 APK/运行路径）**；Kotlin/Rust 拼音音节表已对齐（413 个音节）并由 `SyllableTableConsistencyTest` 强校验；`query_next_words` 增加 64 条 LRU 缓存；隐藏/销毁时停止候选栏 fling/settle/caret/长按与延迟刷新，解绑剪贴板监听。
- 质量与重排评测（v0.9.91，历史英文专项已于 v0.9.97 移除）：原英文前缀排序曾改为统一词频尺度（30 分制）+ 精确词阈值钉首；相关英文资产已移出运行路径。P3-1 A/B 显示 `msime-rerank.bin` 在 62 例中文产品路径评测中 Top1/Top5/Top8/MRR 全部无变化，仅重排 8 条尾部且单键多 ~60-80us，v0.9.91 当时默认关闭（v0.9.96 按用户要求恢复默认开启，设置页仍可关闭）；默认 key 延迟 nihao 205→126us、长句 251→185us。中文短错拼（3..8 字母且无法切分合法音节）经 probe 校验词频更优后将前 2 条纠错提到首位，长句/混输仍只追加尾部。
- 质量与重排评测（v0.9.92）：新增中文产品路径离线评测（Rust 快照经真实 Kotlin CandidateFilter/CandidateRanker/PinyinCorrection 产品层，输出 raw vs product，原标签/人工复核/留出三套数据集）；长句启用 k-best 整句读法（短输入仅保留首条避免挤占短错拼）；收紧短纠错提升阈值并修正已在候选中的纠错词置顶顺序；PrefixIndex 懒校验降低冷启动缺页 ~42–49%；候选首行（平时输入态/展开首行）文字与预编辑左移 5dp，展开第 2–5 行文字左缘逐列锚定首行对应列左缘、行距固定 40dp 紧凑并按实际行数自适应高度。
- 候选栏对齐修复（v0.9.93）：展开首行保留折叠行全部可见候选（单字 8 个或实际可容纳数量），同一批/同一顺序/同一 x/top/centerY，不再被 5 列上限截断把第 6–8 个挤到第二行；第 2 行起列数与首行一致（8 列），逐列复用首行全部文字左缘锚点，长词顺延/跳列不重叠不压箭头，横跨屏幕可用宽消除右半屏空白；继续沿用 40dp 紧凑行距、按实际行数自适应高度及首行固定层下滚动。联想态横滑修复：联想窗口接入 rowOffset/刚性行偏移/拖动平移，点选仍用全局候选下标不串位，滑动手势不误触上屏；候选栏全部图标（展开/收起箭头、联想收起按钮、工具栏）统一对齐首行候选文字绘制 centerY=30dp；键盘底部留白 19.6→13dp，整体键盘降低 6.6dp，键帽宽高比例、行距与触控命中不变。
- 单字候选扩充与首行微调（v0.9.94）：单字母/短拼音（d/s/n/a 等）默认受引擎首字母表 `INITIAL_CANDIDATE_LIMIT=24` 限制，且宿主从未调用引擎 `expand_initial_candidates()`；现单字母组字快照调用宿主展开接口并放宽 vendor「必须恰好 24 行」判断（d/s 宿主过滤后为 22/23 也能展开），在去重/整句过滤后按 `MAX_CANDIDATES=80` 返回。实测 d 22→80、s 23→80、n 23→80、a 24→80，原前 8/22 顺序不变；折叠横滑与展开网格都能查看全部单字（80 单字 8×10 行，首行固定不动、第 2 行起锚定首行 8 列、40dp 紧凑 pitch、可滚动到最后一条）。候选栏第一行文字与右侧图标（展开/收起箭头、工具栏、联想收起）中心由 30dp 同步上移 2dp 到 28dp（槽位 top 16→14dp、bottom 44→42dp，命中区域同步；离键盘更远 2dp），折叠栏总高 45.4dp、预编辑行、键盘高度/键帽与触控映射、首行展开原位/横向锚点/联想滑动/选词映射全部不变。
- 评测驱动质量与单字展开缓存（v0.9.95）：① 声母简拼不再误触「多打一字母」笔误规则（`h'l'l` 不再把 2 字「后来」顶到「回来了」之前）；② 合法音节错拼新增低风险恢复：6 字母及以上相邻换位且音节数不变（`zhonggou→zhongguo`）、末尾重复字母删一字母（`jintiantianqizhenhaoo→…zhenhao`、`wanshanghaoo→wanshanghao`），只作为引擎 probe 候选，需 probe 权重显著更优（重复尾字母按精确音节长度口径 ≥0.5×，其余 ≥3×）才置顶，正常输入（如 `zhongguo`）的换位探针被权重门禁拒绝；③ 修正评测脚本 reviewed/holdout 误用原标签 probes，各数据集读取自身 probe；留出集 typo Top1 1/5→4/5、Top5 2/5→5/5，整体 20/25/25→23/28/28（原标签 42/49/49、复核 43/50/51 不变）；④ 单字母展开缓存：`expanded_initial_cache` 按首字母缓存只读展开行（跨 commit/reset 保留，数据库版本变化时清空），宿主 `expanded_initial` 标记避免同状态重复调用 `expand_initial_candidates`；选词残留单字母也重新展开到 80，前 8 顺序/去重/多字母路径不变。
- 英文输入（v0.9.89，历史实现已于 v0.9.97 暂时移除）：原 `EnglishSession` 轻量会话提供 Top 12k 前缀补全 + Damerau-Levenshtein 纠错 + 上下文排序，`EnglishProofreaderModel`/`NeuralProofreader` 做英文校对，`EnglishTailIndex` 提供 74k 长尾索引；v0.9.97 已按用户要求整体移出源码/运行路径/APK 资产，备份在 `archive/english_v0.9.96/` 可回滚。当前仅保留基础英文直输（字母/标点直接上屏，不显示英文候选、不纠错、不自动替换、不建英文索引）。
- v0.9.97（精简回拼音核心 + 打字速度专项）：① 移除英文专项优化与运行路径：删除 `EnglishSession.kt` / `EnglishInputPolicy.kt` / `EnglishProofreaderModel.kt` / `NeuralProofreader.kt` / `EnglishTailIndex.kt` / `EnglishLexiconStore.kt` / `EnglishWordPolicy.kt` / `EnglishCommonWords.kt` 及对应英文测试与 `msime-english-tail.bin`，清理 `ImeService` 英文候选/纠错/注入/替换/持久化、`CandidateFilter` 英文热词豁免、`CandidateRanker` 英文尾词合成、`TypedHistory` 英文尾词豁免与 `english.rs` 的 74k 英文前缀内存索引（`query_exact`/`query_prefix_into` 不再查 SQLite）；纯拼音路径 `vendor[english]`/`vendor[sql]` 均为 0，mixed 慢路径同步消失；`msime-english.db` 仅因引擎初始化/Generation 强依赖保留但不走热路径查询。② 4.5 MiB 句模型默认开启改为**后台异步评分 + 结果记忆化缓存**：按键线程只做缓存查找/投递（有界队列去重、单后台线程持有 Reranker 前缀 KV），命中立即应用分数，未命中不等待长推理，同状态后续快照可补充稳定排序；保留 `MILANIME_NO_ASYNC_SENTENCE=1` 同步回滚 A/B 开关。③ 修复新装冷启动：引擎初始化时创建空的 `msime_user.db` schema（不写输入内容），消除缺失日志库时每键约 5ms 的失败探测慢路径（host p50 4.93ms→0.27ms）。③ 保留全部既有能力：11 组模糊音、80 单字、UI 几何、长按候选不隐藏、选词映射、联想滑动、神经重排默认开启与 4.5 MiB 模型默认开启。详细基线与前后对照见 `eval/eval_report_v0.9.97.md`。
- 首次启用会后台解压 `assets/dict` 到 `filesDir/dict`，随后引擎复制代次词库到 `filesDir/msime/user/dictionaries/`；之后启动零拷贝。
- v0.9.96：① 恢复并默认启用 4.5 MiB `sentence-model.safetensors`（4,486,280 B，SHA-256 `86ac529510cb3b4968a5e6ade83ec8080f5b34a0a681e75c362accbbd387d1c1`，从 `Milanime-v0.9.86.apk` 的 `assets/dict/sentence-model.safetensors` 按字节恢复），重新加入 `DictInstaller.RUNTIME_FILES` 与 `assets/dict`，`DATA_VERSION=2.0.48`；`engine.rs` `NEURAL_ENABLED` 默认 true；初始化阶段后台预加载 4.5 MiB 模型到进程 LRU（`preload_sentence_model`），`Engine` 持有 `SentenceReranker` 在每键快照上对整键候选真实评分并参与排序（保留全部整句 k-best；不再启用会裁剪整句路径的 vendor `neural_keyboard` 行），`sentence_model_inference_metrics()` 可观测调用/评分数/提升次数/耗时；② `Prefs`/`engine.rs`/`host_bench` 的神经重排默认 true（保留设置页开关、前缀 KV 缓存与 int8 mmap）；③ 英文全量长尾 mmap 索引（`msime-english-tail.bin`，1,031,568 B，73,495 词/17,576 桶）后备接入；④ 模糊音按用户决定保持全部 11 组（含 f/h、r/l）默认开启，修正所有“默认不开”矛盾注释并补测试锁定；⑤ `PinyinCorrection.variants` 增加有界 LRU 32 缓存（key=preedit+触点偏移）；⑥ 多字母纯声母简拼通用整句合成（真实词库 `jp` 索引 DP/beam，不硬编码）；⑦ 候选来源标签（精确/简拼/模糊/纠错/混输/联想/动态）从 Rust 快照经 JNI 打通到 Kotlin 过滤/排序与配额隔离；⑧ `Engine` 内部快照缓冲/去重桶/哈希重排签名跨键复用；⑨ 英文上一词搭配与用户历史排序已有有界持久化（≤200 词/128 bigram/64 next）并补测试。A/B（11 组 vs 去 f/h、r/l 9 组）与延迟/RSS 数据见 `eval/eval_report_v0.9.96.md`。
- 整句重排：`msime-rerank.bin`（36,944 B，VOCAB=1024 / D32 / 1 层 / 2 头，int8 mmap + 前缀 KV 缓存）默认开启（设置页可关闭）；4.5 MiB `sentence-model.safetensors`（4,486,280 B，v0.9.86 原字节恢复）已重新打包并在初始化后台预加载，首次查询真实参与词格重排（`neural_keyboard=true` 默认）。
- 小 LLM 增强包：不随 APK 分发模型权重（避免安装包膨胀与许可证绑定），由用户自备 GGUF 并通过设置页导入到 `filesDir/llm/pack.gguf`（校验 `GGUF` magic 与 ≥4 MB，可一键移除）；运行时为预编译的 `app/src/main/jniLibs/arm64-v8a/libmilanime_llm.so`（由 llama.cpp 纯 CPU 裁剪源码编译，MIT；v0.9.102 起源码树已删除，保留 `THIRD_PARTY_NOTICES/llama.cpp-LICENSE` 与 `THIRD_PARTY_NOTICES/llama.cpp-licenses/`，构建不再调用 CMake），权重经 mmap 映射，不反序列化进 Java 堆。主机 x86_64 2 线程实测 Qwen2.5-0.5B-Instruct-Q4_K_M 批量打分 5 个候选约 1.7–2.0 s（prompt 前向占主要成本，候选间回滚/复用 prompt KV）；Qwen 对“公园/公园里”评分显著高于同音错词（-8.10/-7.59 vs -11.35/-11.28/-11.31）。安卓真机延迟与内存占用因无设备尚未测量（BLOCKED）。
- v0.9.159 修复简拼首选被人名抢占（`h'h` 首选「何欢」）：① `tools/lexicon/common_lexicon.tsv` 中 98 条「常见人名」权重由 6000 降为 2000（仅作候选补充）；② `tools/build_clean_lexicon.py` 校准权重时对 `project_weight*3 < 10000` 的低权重项目补充词保留原低权重、不再抬进 100000 核心层，常用词/成语/地名等仍按原规则进入核心层；③ 重建离线词典（`msime-pinyin.qj` 18,908,032 B 内容更新），`DATA_VERSION` / `DICT_CONTENT_ID` 升至 `2.3.1` / `dict-v2_3_1`；④ 新增 `lexicon_name_penalty_regression.rs`，`h'h` 首选变为「还会」，`何欢` 保留在候选池后部；⑤ 版本 0.9.159 / versionCode 200，重新交叉编译 `libmilanime.so`（8,002,528 B）并打包 Release APK 27090325 B，SHA-256 `20e1de11d08365f1d824a7487baea8c09c8da31b97f3256553a7a927d5a50902`；词典构建单测 7 项、Rust 全量 112 项、Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过。
- v0.9.158 白天键帽改为不透明实色渲染，修正 v0.9.157 键帽仍偏玻璃透染、与参考图不像的问题（面板保持原样不改）：① `glassWhiteColor()` 改为直接返回 `LIGHT_KEY_FILL` `#FDFDFD`，`glassBlueColor()` 返回实色系统蓝，禁用动作键改为不透明 `#C7CBCF`，键帽不再透出底图；② 键帽投影由 9.4%/3dp 收窄为 6%/2.2dp，贴近参考图贴边柔影；③ 面板渐变、毛玻璃子窗口和展开候选背景均保持原逻辑不变；④ 版本 0.9.158 / versionCode 199，打包 Release APK（`.so` 沿用 8,002,528 B），APK 27090345 B，SHA-256 `590fcf76525ef69eb215e879d859f91eb38d3e4f9fdcf9e90065cbd31945a86b`；Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过。
- v0.9.157 白天键盘配色按用户参考图校准：① `KeyboardPalette` 浅色值改为中性白底板 `#F8F8F8`、近白键帽 `#FDFDFD`、近黑主文字 `#151515`、中性灰分隔线 `#E3E3E3`、预测胶囊 `#FDFDFD`、按下态 `#E9E9E9`，去掉旧 `#E2E3E8` 冷蓝底与 `#4A4A4C` 灰字；键盘键顶角标改为参考图实测 `#959595`；② `ToolbarIconTone` 浅色工具栏/候选箭头由 58%~60% 炭灰改为 `#151515` 实色（按压 `#000000`），深色柔白不变；禁用发送键维持参考图 `#C7CBCF` / `#8C9093`；③ 更新色板与工具栏色调单测；④ 版本 0.9.157 / versionCode 198，打包 Release APK（`.so` 沿用 8,002,528 B），APK 27090441 B，SHA-256 `089afe7025dcf909e7f75a5aaf06b8a22c3666192031c601292754810fb2b410`；Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过。
- v0.9.156 前词语境调频：新增 `promote_context_next_word`，从已上屏上下文尾部取最多 4 个汉字前缀后缀，查询 NWX1 `msime-nextword.bin` 下一词表（行数上限 24），若当前候选池存在搭配下一词则把最靠前的一个提到首位，不新增词、不产生重复；例：「会议」后输入 `jiyao` 首选由「既要」变为「纪要」，「手机」后 `haoma` 由「好吗」变为「号码」；无匹配或上下文为空/非汉字时保持原排序；新增回归测试 `previous_committed_word_promotes_its_following_word`；④ 版本 0.9.156 / versionCode 197，重新交叉编译 `libmilanime.so`（8,002,528 B）并打包 Release APK 27090445 B，SHA-256 `da6ac323346e41fc3ac368f86eaeb795f2c9cb9323e9fc65b597a3f81e01147b`；Rust 全量 111 项、Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过。
- v0.9.155 万象式上下文规则：① 新增 `rust/src/context_rules.rs`，实现数字后量词调频——最近上屏上下文以数字结尾且预编辑码匹配量词拼音时，把对应量词候选（个/斤/岁/天/号/元/公里/小时等 37 项）提到首位，例：`3` 后输入 `jin` 首选「斤」，非数字上下文不干预；② 实现回头码掉头——上屏词被整段退格删光后重打同一编码，若首选正是上次所选词，则与第二位互换，方便直接改选；两项均在快照收尾应用于组字态，错音提示之后不重复覆盖；③ 新增 `wanxiang_context_rules_regression.rs` 2 项与模块单测 2 项；④ 版本 0.9.155 / versionCode 196，重新交叉编译 `libmilanime.so` 并打包 Release APK，重新交叉编译 `libmilanime.so`（7,999,544 B）并打包 Release APK 27089137 B，SHA-256 `ed058a53cccad75d313fdbcf78f3b9a84a944a15cb389035ed417e0046403423`；Rust 全量 110 项、Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过。
- v0.9.154 万象式错音提示与 3–4 字短词评测：① 新增 `rust/src/cuoyin.rs`，参考 rime_wanxiang `dicts/cuoyin.dict.yaml`（CC BY 4.0，署见于 `THIRD_PARTY_NOTICES/wanxiang-cuoyin-NOTICE.md`）整理 197 条「错误无调码 → 正确词 + 正音/正字提示」，命中错误码时把目标词（含原词典未收录的错码词，如 `dongyangdao`→东庠岛）提到候选首位，选择时直接上屏并清空预编辑；新增 JNI `cuoyinHint(preedit, word)`；候选栏拼音行右侧显示「读 …」正音提示（空间不足自动隐藏）；② 新增 `short_phrase_eval.rs` 与 `eval/short_phrases_v09154.tsv`，用 73 条 3–4 字短词（常用词/成语/短句组合）验证词格与句模型：Top1 73/73（100%）、Top5 73/73（100%），门槛 Top1≥90%、Top5≥95%；③ 新增 Rust 回归：cuoyin 单测 2 项、集成 2 项、短词评测 1 项；④ 版本 0.9.154 / versionCode 195，重新交叉编译 `libmilanime.so`（7,993,848 B）并打包 Release APK 27,087,145 B，SHA-256 `719b13aef028181e01cf41604084a880e6feddf9601a39e52be2e5a90d2cc0e0`；Rust 全量 106 项、Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过。
- v0.9.153 大写键实心提示：Shift 图标在未激活时保持描边向上箭头，Shift/Caps/句首自动大写生效时改为实心填充箭头；键帽本身仍不加亮；新增源码回归断言 2 项；Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过；Release APK 27078401 B，SHA-256 `0f393e642c1d85207b6046b104c1e3857ed7e9f4b08ff586fa43e3e5487b0519`。
- v0.9.152 键盘按键不再加亮：功能键（Shift / Caps Lock / 数字·符号页 / 英中语言键）激活态取消蓝色填充、描边和亮色前景，统一保持普通键帽中性外观；新增源码回归测试 1 项；仅 Kotlin 变更，沿用 v0.9.151 交叉编译的 `libmilanime.so`，Android 单测 346 项、隐私体检 9 项、v2/v3 签名校验通过；Release APK 27078361 B，SHA-256 `ac0b70fcd90c5fc27ea9cf7978c10583f967f8c726ff58c93e6a7444b00c2e9d`。
- v0.9.151 引擎 P1 收口（对齐青简架构）：① 新增 Rust `correction` 模块，把纠错变体生成（非法拼音一处编辑：模糊音/邻键替换/相邻换位/删除/插入/分隔符分段级纠错，正常完整拼音仅末尾重复删一与 6+ 字母同音节数换位）与加权编辑代价模型整体迁入 Rust，`probeAutoCorrection(modelHint)` 由 Rust 生成变体并与离线 Seq2Seq 提示合并去重后试算，Kotlin `scheduleCorrectionProbe` 不再在主线程调用 `PinyinCorrection.variants`；② 词典查询新增统一音节模式接口：`.qj` 侧 `SyllablePattern`（精确同音节/末音节兄弟扩展/完整音节续接/单音节首字母，支持排除精确键）作为统一查询入口，`PinyinDatabase::query_syllable_pattern` 统一承接，`query_prefix_sibling_rows` 与 `query_longer_phrases` 改走该接口，旧 IDXM 保留等价音节过滤回退；③ 整句重排空闲调度收进 Rust：新增 `poll_rescoring()` 以 `last_key_at`/`rescore_started_at` 实现停键 80ms 防抖、20ms 轮询、2s 超时，并按 0 继续 / 1 刷新候选 / -1 停止返回；Kotlin 移除 5 个固定 240~2800ms 定时任务，改为单一 20ms 轮询 Runnable；④ 新增 Rust 单测 2 项与集成回归 2 项（自动变体探测、防抖/空闲停止）；⑤ 版本 0.9.151 / versionCode 192，重新交叉编译 `libmilanime.so`（7,960,656 B）并打包 Release APK 27,078,637 B，SHA-256 `842dd9f55ef0e208e3b71311bcc83fadf6c89b690b550252c6891d763f64d5e7`；Rust 全量 101 项、Android 单测 345 项、隐私体检 9 项与 v2/v3 签名校验通过。
- v0.9.150 学习写回撤销与纠错门控（对齐青简 P0）：① 学习写回新增「退格删光重打换词」撤销：Rust 记录最近 4 次上屏的上下文/词/剩余字符数，无组字退格经新增 JNI `noteBackspace` 通知引擎，删光后重打同一拼音若换词则先撤回上次累计次数再学习新词，重打同词不重复计数；② `candidate_usage_counts` 后台写线程改为 WAL + `synchronous=FULL` 事务落盘，upsert 改为精确写值以支持计数回退与删行，重启后撤销结果仍生效；③ 纠错探测门控上移进 Rust：仅 4～24 字母的非法拼音或两类高置信可恢复笔误（末尾重复字母、6+ 字母相邻换位）允许进入一处编辑探测，正常完整拼音与纯声母简拼直接跳过；④ 私密输入保持写入静音、读取与排序不变；⑤ 新增 Rust 学习写回/撤销/持久化/私密输入与纠错门控回归，Rust 全量 97 项、Android 单测 345 项通过；⑥ 重新交叉编译 `libmilanime.so`（7,918,824 B）并打包 Release APK 27,071,469 B，SHA-256 `deafa2a8029879bad349e61cd793c8efe0b7aab40497d2b72c146084244a6ef5`，隐私体检 9 项与 v2/v3 签名校验通过。
- v0.9.149 两字词候选扩充：① 混合输入「完整音节 + 末尾声母」（`bei'j` / `da'g` / `an'x` / `ni'h`）的二字节同音节纯汉字词改为按词频取前 24 个（下限 50，超配额仍按 600 兜底），把原本被 600 高门槛裁到只剩 5～13 个的两字词补足，再落到单字兜底；② 整串输入已被完整切分且精确同音词不足一页时（如 `da'yu` 精确键只有 10 个词条），经 `.qj` 音节前缀区间补充末音节扩展的同音节词（`da'yue`/`da'yuan`/`da'yun`…，前缀切分如 `zhong'gu` 不触发），并新增末音节完整音节扩展分类，确保精确词 → 补全两字词 → 单字分层不回归；③ 实测 `bei'j` 两字词 5→24 个、`da'yu` 10→28 个、`da'g` 13→24 个、`an'x` 6→15 个，错误三音节词与词库尾部仍被过滤；④ 更新 Rust 回归并新增两字词覆盖测试，Rust 全量 92 项、Android 单测 345 项通过；⑤ 重新交叉编译 `libmilanime.so`（7,912,152 B）并打包 Release APK 27,069,029 B，SHA-256 `20742d939d9afb80a3dcc2a40d56a243dd8a8bdf7e076eef5361bcb0484603d2`，隐私体检 9 项与 v2/v3 签名校验通过。
- v0.9.148 输入法内核架构升级与暗色键盘校准：① 词典查询迁移到青简 `.qj` Dictionary v1 零拷贝 mmap 后端（`QjIndex`）：按音节前缀区间逐层收窄 `KeyIndex`，模糊音支持同位置多写法并行查（`lookup_pattern_alt` / `lookup_exact_paths`，非笛卡尔积自动回退逐路径），优先 `.qj`、缺失去回退旧 IDXM；随包词典 `msime-pinyin.qj` 18,908,032 B（407,858 词 / 341,034 键，较旧 IDXM 27,540,311 B 缩小约 8.6 MB），同步 `DATA_VERSION=2.3.0` / `DICT_CONTENT_ID=dict-v2_3_0` / `PINYIN_INDEX_BYTES=18_908_032L`；② 候选策略全面收回 Rust Core：私有输入静音学习写入、隐藏词过滤、候选排序与来源配额、纠错合并、已上屏记忆置顶；③ 黑暗模式按截图实测校准：底板 `#060606`、键帽 `#2B2B2B`、主文字 `#EEEEEE`、键顶角标 `#7F7F7F`、禁用发送键 `#3A3C3D` / 文字 `#737576`，候选栏深色同步提亮；④ 验证：Rust 全量 91 项通过、Android 单测 345 项通过、隐私体检与 Release 签名校验通过。
- v0.9.147 词库切换为白霜拼音（rime-frost）：① 新增 `tools/build_rime_frost_base.py` 从 `gaboolic/rime-frost` 提交 `e69c8d9` 确定性生成不可变基线 `sources/base-rime-frost-e69c8d9.db.gz`（705,273 条）：核心表 8105/base/ext/others + 21 个领域细胞词库仅取 weight>0，排除 `corrections`（错音提示）、`composite`（约 62 万低权网络组合短语）、`luna`（全 weight=0）及上游默认未启用的 41448/GB18030-2022/tencent；按 import 顺序对 `(拼音, 词)` 去重，拼音去声调/空格转单引号/ü→v，并附带 8 条项目 `quick_parases.tsv`；② 清洗校准适配 rime-frost 权重尺度：`CORE_MIN` 200,000→100,000，`PROJECT_WEIGHT_SCALE=3`，裁剪多字 `weight<10` 约 28 万条低频长尾（保留全部常用与中频词、消除极低权整词对纠错/补全的干扰并控制体积），项目 TSV 补充/校准「你好/公园/津贴表/公路大桥/回来了/高利贷/安息/安详」等回归保护词；清洗后 407,858 条（单字 3,726 / 3,500 字，多字 404,132），质量门禁 Top1 95.6% / Top5 100% / Top8 100% / noise@8 0%，繁体 0 / 繁简重复 0 / 扩展区 0 / 一级表外单字 0；③ 引擎尺度适配：单音节重切权重门槛 30,000→1,000、混合尾部声母补全门槛 10,000→600、新增完整词典命中权重下限 1,000；混合缩写组合在已有高权整词或「3 字词+虚词」时让位并修正既有虚词补全提权（`g'l'd'q→格力电器/公路大桥`、`g'l'd'd→高利贷的`）；④ `tools/build_nextword_index.py` 的 `MIN_SCORE` 由 500 调整为 50 并补齐「会议认为/制度/服务/系统」搭配，重建 NWX1 42,993 条 / 16,619 前词 / 2,103,304 B；⑤ 重建资产：IDXM 27,540,311 B（verify checked=2000 mismatches=0）、壳库 2,338,816 B、full.db.gz 13,258,935 B；`DATA_VERSION=2.2.0` / `DICT_CONTENT_ID=dict-v2_2_0` / `PINYIN_INDEX_BYTES=27_540_311L`，versionCode 188 / 0.9.147；⑥ 许可证与文档：新增 `rime-frost-NOTICE.md`，移除旧 msime-dictionary/rime-ice 误导性通知；`build_pinyin_index.py` 验证段避免重复切片拷贝（O(n²) 优化）；Python 工具单测 22 项、Rust 全量 57 项、Android 单测 345 项、隐私体检 9 项、Release 签名校验全部通过；Release APK 32,145,738 B，SHA-256 `0b96ea71dee0a8e22d1d6022eb3056af6d4f81547cd9eb231230ee132a0b45ae`；⑦ 覆盖审计：一级字 3,500/3,500，2/3/4/5 字词覆盖 98.3% / 98.3% / 98.9% / 97.6%，成语 6,523/29,502（22.1%）。
- v0.9.146 依赖 / SDK / 词库全量升级：① 构建与语言依赖：Gradle 9.9.4、AGP 9.5.3、JUnit 4.13.2 均为当前最新，TensorFlow Lite 2.16.1→2.17.0；Rust `jni` 0.22.5 / `msime-engine` 0.2.0 均为最新，`rusqlite` 0.40.2 为最新 `msime-engine` 0.2.0 所约束的兼容版本（不可跨 0.40 主版本），Cargo.lock 同步更新 `libc` 0.2.192 / `rustix` 1.1.7，并重新交叉编译 `libmilanime.so`（7,842,512 B）；② Android SDK：安装最新稳定 `build-tools 37.0.0` 并在 `app/build.gradle.kts` 显式固定，`platform 37.2` / `NDK 30.0.16248370` / `platform-tools 37.0.3` / `cmdline-tools 24.0` 均已是当前最新；`check-privacy.sh`、`run-eval.sh` 与 README 路径同步到 build-tools 37.0.0；③ 词库：基线上游由 `msime-dictionary dict-v2.0.41/2.0.55` 升级至最新 `dict-v2.1.21`（2026-12-18，保留既有词条/权重与 rime-ice 合并结果，并合并上游 weight≥500 的 1,687 条高置信新增词条；上游新增的 30 余万条 weight 100–499 专名/长句与 weight≤9 碎片不并入，避免污染候选，重建前已剔除 `谢谢欸`/`冠履颠倒`/`隔离地点` 等低权噪声）；清洗后 533,377 条（单字 3,726，较 v2.0.56 净增 931 条），重建资产 IDXM 35,236,893 B、壳库 2,310,144 B、NWX1 4,046,850 B（84,823 条）、full.db.gz 16,423,498 B；`DATA_VERSION=2.1.22` / `DICT_CONTENT_ID=dict-v2_1_22` / `PINYIN_INDEX_BYTES=35_236_893L`，质量门禁 Top1 95% / Top5 100% / Top8 100% / noise@8 0%，繁体/扩展区/一级表外单字均 0，许可证说明同步至上游 `dict-v2.1.21` 提交 `3e20ff03`；④ 全量验证：Rust 19 个测试目标 56 项、Android 单测 345 项、Python 词库工具单测 19 项、隐私体检 9 项、Release 签名校验全部通过；Release APK 36,277,468 B，SHA-256 `c43ce590724bf568becf9d855baa778b16ac871a78fef9544b8475ec4fd4f9f3`；versionCode 187 / 0.9.146。
- v0.9.145 混合前缀输入候选治理（`da'g` / `an'x` / `ni'h` / `sh'g` 等）：当分段为「完整音节（或 zh/ch/sh 声母）+ 末尾单个声母」时，过滤整串简拼直查混入的音节数不符词（如 档案馆/大阿哥/档案柜、安宁县/埃内西、烧火棍/山海关），并按词频下限 10000 过滤词库尾部生僻/拼凑候选（如 暗匣/鞍形/安溪/谙晓、大公/打狗/大瓜/大盖、外嬖/外坝）；保留用户词与快捷短语、单字兜底及纯简拼/整串缩写（zgr→中国人、sgf→神火股份、payh→平安银行）行为；新增 Rust 真实词库回归 1 项并更新 waib 两字词质量断言；Rust 56 项、Android 单测 345 项、隐私体检 9 项通过，Release 签名一致；Release APK 36,163,132 B，SHA-256 `eae762013853437fd9f81a907da5364cfc366961c0f4bc28d54adb77570e2791`；versionCode 186 / 0.9.145。
- v0.9.144 按键按下不再变灰：移除键盘深/浅色模式的按下态灰底 `#3A3A3C` / `#D8DCE4`、按下黑色罩层、激活态按压提亮，以及非玻璃模式下按下的键帽重绘叠暗；按下时键帽保持原色，仅保留可选的按键放大预览和激活态自身着色；新增按下不变灰源码回归测试 1 项；Android 单测 345 项全部通过、Rust 55 项通过、隐私体检 9 项通过、Release 签名一致；Release APK 36,162,340 B，SHA-256 `51bd1c883a6e15aada2832bf0c316ed2d3eb00b56391c2d4ab8e727774b5c54c`；versionCode 185 / 0.9.144。
- v0.9.143 采用 iOS 27 系统键盘实测色号：新增统一色板 `KeyboardPalette`（深色 Platter `#222223` / 键帽 `#1C1C1E` / 按下态 `#3A3A3C` / 候选文字 `#A3A3A4` / 分隔线 `#323235` / 预测胶囊 `#737373`；浅色 Platter `#E2E3E8` / 键帽 `#FFFFFF` / 按下态 `#D8DCE4` / 候选文字 `#4A4A4C` / 分隔线 `#D3D4D9` / 预测胶囊 `#EBEDF0`；系统动作蓝 `#007AFF`），同步接入键盘按键/玻璃面板/候选栏/分隔线/工具栏与 `GlassSettingsPolicy` 深/浅色面板基色；浅色玻璃按下态改用 `#D8DCE4`；新增色板与接入回归测试 2 项；Android 单测 344 项全部通过、Rust 55 项通过、隐私体检 9 项通过、Release 签名一致；Release APK 36,162,688 B，SHA-256 `89c9ea32e687516706e8fea8b8505d4f7851c0e74b86d7cb51774524b5b08c24`；versionCode 184 / 0.9.143。
- v0.9.142 单音节候选治理：输入完整单音节（如 `liang`）时，Rust 快照过滤由单音节重切得到的低频双字/多字词（`li'ang` 里昂/利昂/李昂/里昂市/利昂内尔/立昂技术，词频阈值 30,000；保留 `xi'an` 西安、`ti'an` 提案、`yu'e` 余额等高频重切词且排除用户词/快捷短语）；Kotlin `CandidateRanker` 对完整单音节执行三层稳定排序：精确单字 → 模糊/其它单字 → 重切多字，常用单字（两/量/良/亮/辆/凉/梁/粮）不再被低频双字词或模糊音挤出首排；新增 Android 排序单测 2 项与 Rust 真实词库回归 1 项；Android 单测 342 项、Rust 19 个测试目标 55 项、隐私体检 9 项、Release 签名一致；Release APK 36,162,664 B，SHA-256 `2c6783868a9828dcf1be27ea529dfe19386b372eefaf58dbdb981c9080feac7d`；versionCode 183 / 0.9.142。
- v0.9.141 高斯模糊改按像素封顶：`GlassSettingsPolicy.MAX_BLUR_PX = 150`，模糊半径直接按像素配置（0 关闭，滑杆 0–150 px，设置页标注 px 并提示 Android 建议磨砂约 80 px、超过 150 px 显著增加 GPU 开销）；新增 `Prefs` 像素键 `blur_strength_px`，旧版 `blur_strength_dp` 落盘值按当前屏幕密度换算并统一封顶 150px（默认 44dp 迁移为对应像素），供 `GlassBlurWindow` 跨窗口模糊与 `NativeBackdrop` 候选面板共用；Android 单测 340 项全部通过（含像素封顶/0 档/旧 dp 迁移单测）、Rust 测试 54 项通过、隐私体检 9 项通过、Release 签名一致；Release APK 36,162,476 B，SHA-256 `3ab2c626ae4d24cb5807de0ff976b4f4cf926e8df2173ae4622d3162074f30ec`；versionCode 182 / 0.9.141。
- v0.9.140 打字期间键盘背景固定：移除按键/选词时暂停跨窗口模糊并在 260ms 后恢复的逻辑（不再把模糊半径切到 0 造成清晰↔模糊跳变），`GlassBlurWindow` 始终保持配置的实时模糊半径；删除 `BlurRefreshPolicy` 及其旧测试，源码回归测试改为断言打字不移除/切换背景模糊；Android 单测 340 项全部通过、Rust 18 个测试目标 54 项通过、隐私体检 9 项通过、Release 签名一致；Release APK 36,162,308 B，SHA-256 `f5d2f9e92b21c950808ef0db758a6b656989e5205e01706870b4f4d2d3acff8d`；versionCode 181 / 0.9.140。
- v0.9.139 词库质量重建（A+B）：① 冻结不可变基线 `sources/base-2.0.55.db.gz` 与 `sources.lock.json`，新增质量审计 `tools/audit_lexicon_quality.py`、1000 条质量评测 `eval/lexicon_quality_v1.tsv`、停用词/413 音节表/多音字覆盖表与 `tools/build_clean_lexicon.py`，`scripts/rebuild-lexicon.sh` 改为只读基线全量重建；② 全量清洗后 532,446 条（单字 3,726 / 3,500 字），含繁体 5,427→0、繁简重复组 3,283→0、非基本区 23,227→0（扩充区 7,022→0）、一级表外单字 38,000→0；保留旧库高频权重基线（平坦噪声簇 zipf<1 删除）并保留多音字全部合法读音（如 都会 dou'hui/du'hui），项目/金融词保序保权；③ 重建资产 `msime-pinyin.idx` 35,169,537 B（`PINYIN_INDEX_BYTES` 同步）、壳库 2,310,144 B、NWX1 4,027,886 B（84,410 条）、full.db.gz 16,394,118 B，重复重建四项哈希一致；④ 质量门禁：1000 条词典质量评测 Top1 95.0% / Top5 100% / Top8 100% / noise@8 0%；中文评测 zh_eval 原始 41/47/48 较 v0.9.138 的 39/45/45 提升；⑤ 全量回归：Rust 18 个测试目标 54 项全部通过、Android 单测 343 项全部通过、host 逐键 p99 97µs（≤5ms）、隐私体检 9 项通过、Release 签名一致；Release APK 36,162,488 B（较 v0.9.138 减少 920,920 B），SHA-256 `d157404174be7295b99fcbac9168ffa65359fc2485feb8ae7c31bd72db95af25`；DATA_VERSION 2.0.56 / `DICT_CONTENT_ID=dict-v2_0_56` / versionCode 180。
- v0.9.138 词库联想质量优化：① 新增 NWX1 完整下一词搭配索引 `msime-nextword.bin`（84,556 条，4,034,886 B），`query_next_words` 优先按词库统计返回完整下一词并过滤单字残片；② 修复本地词对非空时短路引擎异步联想的缺陷，32/96/240ms 轮询回填并过滤单次偶发单字词对；③ 整句候选过滤一级常用字表外的生僻字（`candidate_hygiene` + 3500 字表生成脚本）；④ 审计补入 18 条现代规范常用词（新增 `supplement_common_v2.tsv`），重建 IDXM `37,682,461 B`、nextword 与壳库；⑤ 全量回归：Rust 18 个测试目标全部通过、Android 单测 342 项全部通过、中文评测 Top1/Top5 较基线提升且无回退（原始 42/47→product 45/52，复核 45/54→47/54，留出 typo Top1 40%→100%）、host 逐键 p99 131µs（≤5ms）、隐私体检 9 项通过；Release APK 37,083,408 B（较 v0.9.137 +1.63 MB，≤2.5 MB 门禁），SHA-256 `19ebd1867e17e0a55118b0e19e91d6bfbf42db9ede48882bbc7886f15402f116`。
- v0.9.137 拼音词库调取修复与混合简拼纠错：① IDXM 前缀查询按音节桶 `key_prefix_in_syllables(prefix, segments.len()+extra, limit)` 逐桶取词后合并，长词不再越桶截断；② 混合简拼桶先按权重稳定排序再截断，SQLite 与 IDXM 统一 `weight DESC, key, value` 规范排序（精确/范围/简拼/批量/首字母/混合桶），双后端同权重边界一致；③ 字面混合整词首屏保护（原首位纠错保留第 2 位）；④ 短前缀模糊兜底降为前缀层并让真实整词纠错优先（`nihkao` → 你好），新增近读音整词兜底（≥3 完整音节、编辑距离 1 且非模糊音规则变体，标记纠错来源）；⑤ 新增 `index_bucket_prefix_tests`（6 项）、`lexicon_lookup_regression`（2 项）与 `mixed_literal_helper_tests`（3 项）等回归，全量 Rust 测试 18 个测试目标全部通过。实测混合简拼 400 条 Top1 86.8% / Top40 96.0%，高频全拼 1626 条 Top1 97.2% / Top40 99.9%（唯一未命中「塞巴斯蒂安」两份词库均无）；双后端 mixed 396 / bench 1616 样本非动态时钟候选 0 差异；主机 `renmb` 平均 375.5→179.4µs、P99 1400→290µs，`waijb` 平均 295.7→134.8µs、P99 1010→198µs，`nihao` / `waib` 延迟变化在 ±5% 内，全部满足 P99≤5ms。未改词库数据、索引格式、UI、模糊音默认设置与 Android 排序逻辑。
- v0.9.102 代码库减半：删除 `app/src/main/cpp/llama.cpp` 第三方源码树与 `llm_jni.cpp`/`CMakeLists.txt`（约 27.0 万行代码），改为打包同源编译的预编译 `libmilanime_llm.so`（SHA-256 `228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`，与 v0.9.101 APK 内库逐字节一致）；Kotlin LLM 增强链路与全部功能保持不变。
- v0.9.103 准确纠错硬分层：候选按「精确/简拼/行内 → 模糊/补全 → 纠错 → 辅助」四桶稳定展示，纠错只在无更高优先级候选或桶内补位时前移；Rust 快照先收集 96 候选再分层截到 40，Kotlin `CandidateSources`/`PinyinCorrection`/`PinyinEditCost` 接入来源标签、逐类规则位掩码与代价表加权编辑距离；新增干净输入误改率门禁 `scripts/check_clean_guard.py`（145 条，0 误改 / 0.0000%）。
- v0.9.104 性能复核与精简：确认硬分层为固定 4 桶 O(n) 计数排序（暂存数组、无堆分配；微基准 40 候选 144ns、96 候选 306ns），移除累计频率后多余的收尾分层；累计频率先按候选预取次数再比较（避免比较器内哈希查找）；候选收集在精确/简拼/行内同属的最高桶已满 40 时安全早停；`host_bench` 增加快照 p95/p99 输出。行为与评测快照一致，仅时钟类行内候选随运行时间变化。
- v0.9.105 vendor 组字热路径与测量污染治理：固定位置空表 500ms TTL 快速返回（同进程写入即时失效）；纠错抑制与词典查询的日志文件戳核对统一改为 250ms 节流、空抑制表零分配直接返回；主词典路径解析一次后缓存，消除每键 `symlink_metadata`；profile 开关改 `OnceLock` 且关闭时不调用 `Instant::now()`。固定 CPU 0 三轮中位：长句总 p50/p99 281/460→191/352µs、engine_char p50 206→77µs、vendor session≈74µs、mixed 153→12µs、snapshot 19/44µs、rerank 94µs；`a` p50 160→89µs、`s` 144→91µs。真机 Perfetto 仍因无设备 BLOCKED；跨进程外部 SQLite 写入对节流缓存最多延迟 250/500ms。
- v0.9.106 非引擎 60% 与长句尾部拆解：同主机交替 A/B 确认非引擎主要是 `rerank`（长句 86→35µs）而非分层（分层仅 0.14–0.3µs）。神经重排只评分第 2..8 位中与第 2 候选等长的可重排候选（长句评分次数 38080→24220），跨候选复用一份 prefix KV 不再每候选复制 8KB，prefix token 用栈缓冲，未改序不重算第二次签名；x86_64 点积加 SSE2（整数结果逐位一致测试覆盖），arm64 保留 NEON。定位并修复长句 pos19/23/28 的词典尖峰来自 `mark_autocorrect_candidates` 的 O(候选×切分×长度) 重复折叠：切分/候选读音各折叠一次并复用缓冲（engine p99 229→105µs）；模糊合并改稳定计数排序 + 原地环置换（+8µs/键），长简拼先字节门禁零分配。同主机三轮交替 A/B：长句总 p50/p99 191/347→130/196µs，p99−p50 156→66µs，非引擎占比约 55%→41%；`a` 89/124→66/98µs，`s` 91/121→68/88µs，`nihao` 163/205→112/134µs。snapshot（收集/分层/截断）长句仍约 19µs，40 候选跨 JNI 未在主机基准内，真机 Perfetto 仍 BLOCKED。
- v0.9.107 设置页英文显示名统一改为 `milanime`：页头副标题、关于页「英文名：milanime」与 `app_name_en` 资源同步更新；中文名「米兰键盘」、包名 `com.milanime`、原生库名与技术标识不变。
- v0.9.124 金融/股票离线词库：新增可审计原创词表 `tools/lexicon/finance_stock_lexicon.tsv`（761 条，覆盖股市交易、交易盘口、公司财报、基金理财、银行宏观、商品衍生品与热门公司），并与 `common_lexicon.tsv` 一起合并进完整拼音源；纯汉字净新增 269 条、提权 251 条，`msime-english.db` 补齐 36 个常用缩写/混输展示词；`scripts/rebuild-lexicon.sh` 可幂等重建 `msime-pinyin.full.db.gz`、`msime-pinyin.idx`、壳库与英文库。`DATA_VERSION` 2.0.51→2.0.52、`DICT_CONTENT_ID=dict-v2_0_52`，索引长度 37,665,261 B；版本 0.9.124/versionCode 165。
- v0.9.123 工程审查响应：① release 变体改用独立 release signingConfig（优先环境变量/本地 `keystore.properties`，密钥沿用既有证书以保证覆盖安装，密钥文件已移出 Git）；② 纳入 `.github/workflows/ci.yml`，每次 push/PR 跑单测、release APK、隐私体检与 80 MB 体积门禁（不构建 debug APK）；③ 补齐根目录 GPL-3.0 `LICENSE` 与第三方数据许可索引；④ 两个预编译 `.so` 入库，修复 GitHub 源码树缺原生库无法组装 APK 的问题，并补 `scripts/check-release-signing.sh`；⑤ 敏感输入判定抽成纯 Kotlin `SensitiveInputPolicy` 并加 2 项隐私单测；⑥ `ImeService.composeInput` 更名为 `inputView`。
- v0.9.122 性能深挖与真机口径补齐：① 键盘 onDraw 按 Canvas clip bounds 过滤无关键/按压叠层，静态键面层按脏区源/目标矩形局部拷贝；② 联想回填任务在切输入框/离开输入框/窗口隐藏时立即取消；③ 帧指标新增 P90 并按设备真实刷新率判定掉帧（60Hz 16.67ms、120Hz 8.33ms）；④ Insets 动画清理闭包幂等；⑤ `scripts/perf-baseline.sh` 采集设备元数据、FrameTimeline/Perfetto 与 gfxinfo，解析 P50/P90/P95/P99/掉帧率到 summary.json，并支持同机型基线回归比较（无 adb 仍明确 BLOCKED）；版本 0.9.122/versionCode 163。
- v0.9.121 候选栏图标视觉上移 2dp：展开/收起箭头、工具栏（设置/剪贴板/收起键盘）及联想态收起按钮仍在候选行内，绘制中心由 28dp 调到 26dp，与候选文字保持同一行；热区矩形与展开网格布局不变；版本 0.9.121/versionCode 162。
- v0.9.120 键盘高度再调低：默认高度倍率 1.10→1.00（约降低 9%，411dp 屏幕总高约少 20dp），新增「紧凑 0.92」档与 0.92~1.40 可调区间；旧默认/旧档位自动迁移到 1.00；版本 0.9.120/versionCode 161。
- v0.9.119 拼音纠错硬分层加固：修复神经重排只搬运候选文字、未同步来源标签导致纠错候选冒充精确/首位的缺陷；重复尾字母多打（zhongguoo/shijiee/wanshanghaoo）产生的词库纠错词（中国/世界/晚上好）改归纠错桶，精确字面首选保持层 0；纠错桶内词库整词优先于生成猜句；疑似错拼预留 4 个纠错席位并继续扫描低层候选；新增逐类诊断开关与「纠错召回/干净输入误改率」双评测；版本 0.9.119/versionCode 160。
- v0.9.113 展开候选网格第 2 行起同一行相邻候选恢复 19dp 间隔（与折叠候选行一致），长词顺延/换行时不再贴在一起；版本 0.9.113/versionCode 154。
- v0.9.112 展开候选网格第 2 行起长候选显示截断为最多 8 个字符并加省略号（首行保持折叠槽位原文；实际候选与上屏内容不变），避免整句候选各占一整行、把展开面板挤满；版本 0.9.112/versionCode 153。
- v0.9.111 修复覆盖安装实验索引后单键候选为空：`DATA_VERSION` 2.0.50→2.0.51，`DICT_CONTENT_ID` 同步为 `dict-v2_0_51`；`DictInstaller` 增加 `msime-pinyin.idx` 长度（37,645,674 B）与 `IDXM` 魔数校验，不匹配时自动重装词典，无需手工清数据；版本 0.9.111/versionCode 152，APK 37,515,166 B。
- v0.9.110 系统「管理输入法」列表的米兰键盘子类型副标题由重复的「米兰键盘」改为「中文（中国）」，与系统其他输入法条目一致；应用名「米兰键盘」与英文标识 `milanime` 不变。继续压缩 release APK：`jniLibs.useLegacyPackaging=true` 压缩打包原生库（安装时解压，约减 9 MB）；英文输入已于 v0.9.97 移除，`msime-english.db` 降为 24 KB schema 壳（保留 schema、source_notices 与 `user_version=3`，由 `tools/build_english_shell_db.py` 生成，约减 2.1 MB）；bigram/trigram 各按 `|score|` 保留前 50%（1,000,000 → 500,000 条，MSNG v1 格式不变，由 `tools/prune_ngram_tables.py` 生成，约减 11 MB，62 条复核集候选与裁剪前一致）。`DATA_VERSION=2.0.50` / `DICT_CONTENT_ID=dict-v2_0_50`。release APK 59.92 MB → 37.51 MB（净再减 22.41 MB，较 v0.9.108 的 77.76 MB 累计减 40.25 MB）；详见 `eval/eval_report_v0.9.110.md`。
- v0.9.109 IDXM 成为唯一运行时拼音词典：`msime-pinyin.db` 从 40.5 MB 完整 SQLite 词库替换为 2.3 MB 最小 schema 壳（仅表结构、metadata、quick_parases，不复制也不打包 581,480 条词条），完整词库压缩留存 `tools/lexicon/msime-pinyin.full.db.gz`（17.8 MB，供离线重建 IDXM / 壳库，不进 APK）；`msime-pinyin.idx`（IDXM v1，36 MB）承担全部内置拼音查询。补齐 `query_initial`、`query_next_words`（含后台联想预取）、`han_char_exists`、`find_weight` 的 IDXM 分支，避免空壳表导致首字母展开/续词/单字校验失效；壳库生成脚本 `tools/build_runtime_shell_db.py`。`DATA_VERSION=2.0.49` / `DICT_CONTENT_ID=dict-v2_0_49`，安装新数据版本时清理旧代次副本；修复初版 70.5 MB 大 blob 历史后 GitHub 大文件告警消除，release APK 体积 77.76 MB → 59.92 MB（净减 17.84 MB），设备解压主词库 40.5 MB → 2.3 MB；详见 `eval/eval_report_v0.9.109.md`。
- v0.9.108 全英文应用标识统一为 `milanime`：`applicationId` / `namespace` 改为 `com.milanime`，Kotlin 包路径、`MilanimeApp`、Rust crate `milanime`、JNI 导出 `Java_com_milanime_NativeBridge_*` / `Java_com_milanime_LlmNative_*`、原生库 `libmilanime.so` / `libmilanime_llm.so`（预编译 LLM 库等长修补 JNI 符号、SONAME、GNU hash 与内部线程标识）、SharedPreferences 前缀 `milanime_*`、proguard 规则、文档脚本与交付 APK 文件名统一为 `milanime`；中文名保持「米兰键盘」。因包名变更，旧版本无法覆盖安装。
- 当前 release APK 约 **36 MB**（含 4.49 MB `sentence-model.safetensors`；arm64-v8a 单 ABI；R8 压缩后，含 5.1 MB 可选 `libmilanime_llm.so`；v0.9.97 已移除英文长尾索引并精简英文源码，精确大小见交付报告）。

## 设计约束

- 无 INTERNET / 网络状态权限，无遥测、云联想、账号体系。
- 偏好直接保存在本机 SharedPreferences；学习数据可在设置页一键重置（自动清空学习目录、隐藏词表与本地词对缓存）。
- 候选栏固定高度、字号全行统一 19sp、行间距固定 19dp、不压缩字形；展开候选 5×5 首行复用折叠行位置、下方按实际宽度左对齐排布且行 pitch 统一，固定箭头两态同锚点。
- 无震动、无按键音、无系统彩色 emoji；不做繁体转换。
- 已知限制：真机 TalkBack 完整走查与 Android 17 QPR2 展开候选视觉验收仍待真机完成；首次词典解压期间的按键会排队回放（最多 64 个），不再丢失；无 adb 真机时 FrameTimeline/Perfetto 基线记为 BLOCKED，当前只有主机侧基准与端侧聚合采集代码。
- 路线状态（v0.9.72）：按《内存与生命周期 / 功耗与后台 / 按键路径 / 候选栏与网格》完成逐项审计（见 `MEMORY_BACKGROUND_AUDIT.md`）：新增 `LlmPendingQueue` 单飞背压（同时最多 1 个执行中 + 1 个待执行，旧请求覆盖丢弃）与 `CandidateLayoutCache` 候选栏槽位几何跨帧缓存；确认 `onTrimMemory` 仅真实内存压力释放小 LLM、`UI_HIDDEN` 保留暖缓存，隐藏期间无周期轮询；26 键无九键路径；候选上限 80 且单 Canvas 绘制，无需批量建 View；词库 SQLite `mmap_size`、n-gram/gram 索引与重排/GGUF 权重均只读 mmap；整句模型 4.5 MB 仍由第三方引擎读入，列为剩余优化项。
- 路线状态（v0.9.71）：新增可选小 LLM 语义增强包（默认关闭、需本地导入 GGUF；独立线程+单飞背压，失败/关闭自动回落现有 n-gram/整句重排基线）；`onTrimMemory` 区分 `UI_HIDDEN` 与真实内存压力，隐藏时仅停异步任务并保留暖缓存，内存压力才释放模型，窗口重新可见按需重载。无真机，真机内存/延迟/耗电仍 BLOCKED。
- 路线状态（v0.9.70）：已落地主线程外解码/异步预解码缓存/选区回声与键间死区/候选栏脏矩形差分绘制/每键独立按压小层/独立皮肤渲染线程；因果 Transformer 重排层（VOCAB=1024、36,944 B mmap int8 权重、高频汉字查表、前缀 KV 缓存复用、log-Z 回归头、NEON）已接入并测得主机重排 P50 48–53 µs/P99 97–137 µs；权重由本地词典字频统计离线构建（非随机），hold-out 成对排序 90.29%、首位一致 85.29%，并纳入 `scripts/perf-regression.sh` 回归门禁。限制：语义重排当前由 36,944 B 的 `msime-rerank.bin` 小 Transformer 与 n-gram 展示先验承担，未启用 4M int8 整句重排；TFLite Seq2Seq 纠错仅按需懒加载；真机 FrameTimeline/Perfetto 与每键 P50/P99 因无 adb 设备仍 BLOCKED，主机确定性夹具不能替代真机轨迹。
- P1/P2 收尾（v0.9.47）：自动学习/自动造词开关、学习库 20 万条/20MB 自动淘汰、个人短语后台同步、Rime `.dict.yaml` 词库导入已完成。
- 整句模型状态更正（v0.9.96）：用户明确要求恢复 4.5 MiB `sentence-model.safetensors` 并默认启用；已从 v0.9.86 APK 按字节恢复并校验 SHA-256，随包打包、首次安装复制到 `filesDir/dict`，引擎初始化预加载并由 `neural_keyboard=true` 接入查询路径；此前“已废弃/默认关闭”说明作废。
