# 米兰键盘（milanime）离线架构评估（对照「顶级本地离线输入法」蓝图）

> **历史归档说明（v0.9.218 标注）**：本文记录的是当时版本（v0.9.40）的实测与设计状态，其中提到的 ONNX Runtime、英文校对/英文滑行、`pushSequenceSnapshot`、个人短语表等均已在后续版本移除或替换；当前性能门禁请以 `scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh` 与最新 `README.md` 为准。

版本基准：v0.9.40 / versionCode 82（工程打磨版：修复候选 6 档位与重复尾字母纠错、词典原子安装、预测缓存失效；后台预热滑行/校对；有界编辑距离与零分配滑行解码；文档与自动化测试补齐，见 `V0.9.36_ENGINEERING_POLISH_REPORT.md`）。本报告只记录可由源码、构建产物或实测脚本复核的事实。

## 结论速览

| 蓝图支柱 | 状态 | 依据 |
|---|---|---|
| 零网络权限、硬隔离 | ✅ 已落地 | Manifest **无 INTERNET / 网络状态 / 存储权限**；`allowBackup="false"`、`usesCleartextTraffic="false"`；唯一权限为可选 `RECORD_AUDIO`（仅点麦克风时申请，离线语音专用）；`check-privacy.sh` 9/9 通过并强制禁止 `createSpeechRecognizer`（只能 `createOnDeviceSpeechRecognizer`） |
| 功能全离线、飞行模式一致 | ✅ 已落地 | 整句 n-gram、rime-ice 词库、纠错、联想、纯 Kotlin 英文校对、英文滑行词表、语音识别全部本机运行；语音仅调用系统 Android 12+ 离线识别包，无网络回退 |
| 输入数据零留存/零上传 | ✅ 已落地 | `VERBOSE=false` 关闭按键热路径日志（release 经 R8 裁剪）；密码/禁用个性化字段关闭学习、联想、上下文与语音；无统计/广告/账号 SDK；本地学习数据可一键重置 |
| 端侧整句模型与精准纠错 | ✅ 已落地 | 打包 `msime-bigram.bin` + `msime-trigram.bin`（各 12 MB）参与整句词格打分；规则纠错（邻键误触/颠倒/漏多打/整句纠错）+ 纯 Kotlin 端侧神经拼写校对 |
| 滑动输入 | ✅ 已落地 | `KeyboardView.onSwipeListener` 记录滑过字母轨迹；中文模式送入本地全拼引擎出候选，英文模式由 `SwipeDecoder` 用本地 SCOWL 词表解码 8 候选 |
| 端侧校对（纯 Kotlin） | ✅ 已落地 | `NeuralProofreader` 读取本地词表，使用 `EnglishProofreaderModel` 纯 Kotlin 推理 10 维特征 → MLP 打分；权重由 `assets/models/english_proofreader.onnx` 离线导出并通过 5 组 parity 校验；已移除 ONNX Runtime（APK 缩减 18.5 MB） |
| 离线语音识别 | ✅ 已落地 | `OfflineVoiceInput` 使用 `SpeechRecognizer.createOnDeviceSpeechRecognizer()`（Android 12+）zh-CN + `EXTRA_PREFER_OFFLINE=true`，无离线圈时明确提示且绝不回退联网识别；工具栏麦克风按钮 + 透明授权页 |
| 低延迟与内存实测 | ✅ 有实测 | host 整句输入 7600 键：avg 207.5 µs / P95 267 µs / max 2239 µs，峰值 RSS 41.3 MB；ONNX 单次推理 avg 0.026 ms / P95 0.033 ms；见 `BENCHMARK.md` 与 `scripts/bench-host.sh` |
| 深度个性化不上传 | ✅ 已落地 | 个人短语表、个人词频置顶、本地连续词对预测（上限 600 对，本机 SharedPreferences） |
| 无障碍与系统集成 | ◐ 部分 | 深色模式、编辑器 action、剪贴板面板、液态玻璃已适配；Canvas 自绘键盘的 TalkBack 虚拟节点语义仍待补 |

## 1. 隐私与安全架构

- **权限面**：除 `RECORD_AUDIO` 外不声明任何权限，**永不声明 `INTERNET`**。`usesCleartextTraffic="false"` 额外阻断明文流量；`allowBackup="false"` 禁止系统备份。`scripts/check-privacy.sh` 校验 Manifest、APK 实际权限、Gradle/Cargo 依赖白名单、无 URL 字面量、无震动/音效 API、仅 arm64-v8a，并新增检查语音只能走 `createOnDeviceSpeechRecognizer()`。
- **语音离线边界**：`OfflineVoiceInput` 在 `isOnDeviceRecognitionAvailable()` 为 false 时直接提示缺少离线语音包，不会调用可能联网的 `createSpeechRecognizer()`；识别语言 `zh-CN`、`EXTRA_PREFER_OFFLINE=true`。麦克风权限只在用户点击工具栏麦克风时通过透明 `VoicePermissionActivity` 申请；密码/敏感输入框禁用语音入口。
- **密码与敏感字段**：`ImeService.isSensitiveInput()` 覆盖 `IME_FLAG_NO_PERSONALIZED_LEARNING`、文本/Web/可见密码、数字密码；进入敏感框时关闭学习、清空上下文、关闭联想，并跳过英文神经校对与语音。
- **日志最小化**：`VERBOSE=false`，`logv` 为 inline lambda；其余日志不含用户输入正文。

## 2. 离线核心与 AI 能力

### 2.1 端侧整句模型
`msime-bigram.bin`（SHA-256 `59479c09…`）与 `msime-trigram.bin`（SHA-256 `a62ade20…`）随 APK 打包到 `assets/dict/`，由 `DictInstaller.RUNTIME_FILES` 安装到私有目录，参与整句词格打分与长句消歧；来源为中文维基百科词序列统计（CC BY-SA 4.0，见 `licenses/wikipedia-ngram-CC-BY-SA-4.0.md`）。拼音词库 581,359 条（合并 rime-ice 后），SQLite 完整性 ok。

### 2.2 逐键热路径零分配优化（v0.9.40）
- `CandidateFilter`：无隐藏词、无英文候选可后移时直接返回原候选列表引用，不再每键构造 ArrayList/IntArray；顺序未变化时同样复用原列表，让 `CandidateBar` 的引用缓存命中。
- `CandidateRanker`：中英混输尾词 / 英文完全匹配 / 重复尾字母 / 本机搭配 / 重复候选均不存在时，零分配快速返回 null；去重语义仍由重复探测兜底（新增引用复用自测，自测 48 项）。
- 结合 v0.9.39 的展开网格原生 Backdrop，逐键打字只做候选字符串判断，不增加 GPU effect。

### 2.2 原生 Backdrop 液态玻璃（v0.9.39）
- 编译目标升级为 Android 17 QPR2（`compileSdk` 37，`minorApiLevel = 2`），调用官方新 API `View.setBackdropRenderEffect(RenderEffect)`（`SDK_INT_FULL >= 3700002` 才启用）。
- 候选栏展开网格：对同窗口内覆盖在键盘上方的自身 View 设置 `Blur + ColorMatrix 饱和度` 渲染链，实时采样模糊下方键帽，再叠加半透明磨砂底（`0xB8F7F7F5`）形成液态玻璃；折叠/收起/离开窗口时清除 effect，旧系统回退不透明底色。
- 边界说明：View Backdrop 只采样同一窗口内已绘制内容，不能跨 App 窗口；输入法面板背后的其他 App 继续用 `GlassBlurWindow` 的跨窗口 `setBackgroundBlurRadius()`（Android 17 QPR2 起 SurfaceFlinger 在所有设备支持窗口模糊）。

### 2.2 端侧无障碍与候选体验（v0.9.38）
- 键盘 / 候选栏均实现 `AccessibilityNodeProvider` 虚拟节点：按键包含朗读标签、屏幕坐标、选中态与点击/长按动作；候选栏支持逐条候选朗读、展开/收起、工具栏按钮操作。
- 完整拼音输入（如 `ni` / `shi` / `zhongguo`）时，`CandidateFilter` 将引擎混入的纯英文候选稳定移到末尾；英文召回前缀门槛提升到 3 字母，避免短拼音第 2 位被英文词占据，`meeting` / `wifi` / `PDF` 等非完整拼音混输保留。
- 抬手热路径在 16dp 容错半径内直接采用按下键，省去 40 键整页命中扫描。

### 2.2 端侧神经校对（ONNX 权重 + 纯 Kotlin 推理）
- 模型：`assets/models/english_proofreader.onnx`（1,051 字节，10→16→1 MLP，opset 17，单线程 CPU）。
- 训练/导出：`scripts/train_proofreader_onnx.py`，仅用项目自带 SCOWL 词频表构造键盘邻键错键样本，结果为本地 ONNX，无联网依赖。
- 推理：`NeuralProofreader` 从本地词表生成编辑距离 ≤2 候选，提取 10 维特征调用 `EnglishProofreaderModel.score`（纯 Kotlin，无原生依赖）；`MIN_SCORE=0.88` 且领先次优才改写，模型缺失/异常自动静默降级。仅作用于英文模式空格上屏前，不改写已是合法词的内容，敏感输入框跳过。
- 效果抽查与延迟见 `BENCHMARK.md`。

### 2.3 滑动输入
- `KeyboardView` 在主手指按压字母键时记录轨迹距离与依次经过的字母键，超过 42dp 且至少 2 个不同字母后标记为滑行，抬手回传轨迹。
- 中文模式：把轨迹字母按顺序喂给全拼引擎并刷新候选，用户点选上屏。
- 英文模式：`SwipeDecoder` 用本地 SCOWL 词表（前 12000 高频词）按 LCS 轨迹覆盖、首尾键、键盘邻键、长度与词频打分，候选栏显示最多 8 个词供点选；无候选时提示「未识别滑行轨迹」。

### 2.4 离线语音
- 工具栏新增麦克风图标（`CandidateBar.TOOL_VOICE`），点击调用 `startVoiceInput()`。
- Android 12+ 若本机有离线语音包：使用 `createOnDeviceSpeechRecognizer`，设置 `zh-CN` + `EXTRA_PREFER_OFFLINE`，结果显示后直接上屏；无离线包、无中文包或识别失败时给出明确提示，绝不切换到网络识别。
- 权限：仅 `RECORD_AUDIO`，透明授权页获得授权后立即进入离线识别；拒绝授权则提示且不启动。

### 2.5 低延迟与内存
`BENCHMARK.md` 记录可复现数据：整句输入 7600 键平均 207.5 µs、P95 267 µs、最大 2239 µs，峰值 RSS 41.3 MB；ONNX 单次推理平均 0.026 ms、P95 0.033 ms。脚本 `scripts/bench-host.sh` 可重跑。
- 自动化验证：`cargo test --manifest-path rust/Cargo.toml --offline` 3 项通过；`./scripts/run-selftest.sh` 48 项逻辑断言通过；`./scripts/verify-all.sh` 全门禁通过；`./scripts/check-privacy.sh app-release.apk` 9/9 通过。

## 3. 个性化与系统集成

- 个人短语由 `NativeBridge.setUserPhrases()` 注入引擎；个人词频置顶；`LocalPredictor` 在本地记录连续词对（上限 600 对，可重置）；全部数据只存本机。
- 英文神经校对与滑行状态不落盘，切换输入框/语言/退格/标点自动清理。
- 待办：Canvas 键盘 TalkBack 虚拟节点与朗读反馈；真机 arm64 长时输入内存/温升抽样复测。

## 4. 体积说明

v0.9.37 已移除 ONNX Runtime（约 -18.5 MB），APK 从 68.0 MB 降至 49.5 MB；bigram/trigram 仍保留（各 12 MB）保障整句质量。后续若需继续瘦身，可评估 n-gram 量化或只保留 bigram，但需重新验证离线整句精度。
