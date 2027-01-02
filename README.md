# 米兰键盘（milanime）

> 当前正式中文名「米兰键盘」，英文标识与设置页英文显示名统一为 `milanime`（全小写）。v0.9.108 起包名 `com.milanime`、Rust crate、JNI 导出、原生库 `libmilanime.so` 与交付 APK 文件名全部统一为 `milanime`。

本地离线、默认最多 8 候选、带端侧整句模型 / 神经重排 / 拼音纠错 / 已上屏记忆的安卓拼音输入法（`v0.9.287` / `versionCode 328`，包名 `com.milanime`，中文名「米兰键盘」）。

- **包名**：`com.milanime`（v0.9.108 起由旧包名统一改为 `com.milanime`；因包名变更，旧版无法覆盖安装，旧学习数据不迁移）
- **技术路线**：Kotlin 输入法服务 + 纯原生 View/Canvas 自绘键盘表面（`NativeInputView` = `CandidateBar` + `KeyboardView`；不依赖 Compose）+ Rust 拼音引擎（水杉主仓 `metasequoiaime/msime` 的 `crates/engine` 本地 vendor，基线提交 `d10a01bc`，位于 `rust/vendor/msime-engine`，合并保留本项目 QJ 零拷贝词典索引 / NWX1 搭配索引 / 定点 log 权重编码 / 可选英文库等定制；见 `docs/ENGINE_VENDOR_PROVENANCE.md`）+ JNI
- **零业务权限**：不声明麦克风/`RECORD_AUDIO`、INTERNET、网络状态、存储、震动等任何业务权限（仅保留输入法服务必需的 `BIND_INPUT_METHOD` 保护）；`allowBackup=false`、`usesCleartextTraffic=false`
- **完全离线**：中文词库、bigram/trigram 整句模型、11.4 MiB octagram `.gram` 搭配模型（v0.9.186 起，只读 mmap 静态查表）、4.5 MiB 本地整句重排模型（默认开启，v0.9.97 起后台异步评分 + 结果缓存，按键线程不等待长推理；v0.9.282 起同一模型在空闲刷新时按最近 64 字上文重排上屏后下一词联想，静态+神经混合分只在置信领先时改首选）、36.9 KB int8 神经重排（默认开启，可手动关闭）、双桶纠错门控（精确桶/容错桶分离、短串两处编辑与强精确词库命中加严）、纯 Kotlin 端侧拼音校对、v0.9.284 起可选 PhonoP2C 端侧整句候选（arm64-v8a，模型 CC BY-NC 4.0，默认开启可关闭）、下一词联想、自学习与已上屏记忆全部在本机运行；无账号、无遥测、无广告 SDK
- **无障碍与跟手性**：按键抬手容错、多指独立跟踪、点按/长按连删/空格滑动移光标/字母上滑键顶符号/逗号长按常用标点浮层均原生自绘手势实现（v0.9.84 起已移除滑行输入）；所有按键按下只出现 140ms 短涟漪动画，不叠灰色按压底色（可关、跟随系统动画缩放）；候选栏与键盘均提供 TalkBack 虚拟节点与手势描述
- **原生 Backdrop 液态玻璃**：编译目标升级到 Android 17 QPR2（SDK 37.2），候选栏展开网格使用 `View.setBackdropRenderEffect()` 实时模糊下方键帽并提升饱和度，叠加半透明磨砂底；旧系统自动回退实色底。键盘背后的其他 App 仍由跨窗口背景模糊（`setBackgroundBlurRadius`）处理
- **键帽视觉（v0.9.281 参考截图对齐）**：深色主题按用户参考截图重做键帽——底板 `#161616`、字母/逗号/空格/拼英键 `#393939`、Shift/退格/123/动作键 `#242424`、`0.8dp` `#414141` 细描边；主文字 `#ECECEC`、键顶符号 `#868686`、禁用动作文字 `#5C5C5C`；键宽/键高 `104:140px @density3.25`（比例 1.346）、横向间隙 5.5dp、行距 10.8dp、左右边距 8.3dp、圆角 8dp；底行语言键与逗号键同宽（1.21 权重）、空格键中央改为参考图波形图标（仅装饰，点击仍输入空格），工具栏圆钮与字母键同色 `#393939`
- **Insets 驱动的显隐动效**：Android 17 QPR2 使用 `ViewTreeObserver.WindowInsetsAnimationListener`（仅 `onPrepare`/`onEnd`，无逐帧回调）观察键盘过渡，并通过 `InputMethodManager.setImeShow/HideAnimationDurationOverrideMillis()` 请求 220ms/180ms 显隐时长；API 30–36 回退到 `View.setWindowInsetsAnimationCallback`，`onProgress` 只透传 Insets 不触发布局
- **内联自动填充建议**：`res/xml-v30/method.xml` 开启 `supportsInlineSuggestions`（API 26–29 使用不带该属性的 `res/xml/method.xml`）；Android 11+ 通过 `onCreateInlineSuggestionsRequest()` 请求最多 5 枚轻量芯片，`onInlineSuggestionsResponse()` 把系统自动填充服务返回的 `InlineContentView` 承载在候选栏位置，不新增权限、不读取/记录建议内容；开始输入、切换输入框或隐藏键盘时自动清空
- **hintLocales 语言预切换与输入框强制英文**：进入新输入框时读取 `EditorInfo.hintLocales`（`zh-CN` → 中文全拼、`en-US` → 英文），展示对应键盘输入链路与词库；无提示时对邮箱/URI 输入类型及 `IME_FLAG_FORCE_ASCII` 兜底英文；v0.9.280 起密码/邮箱/URI 输入框强制英文直输（不走拼音组字与中文候选、忽略框内中英切换，离开后恢复用户原语言），邮箱/URI/密码框关闭句首自动大写；同一输入框内 `restarting=true` 不覆盖用户手动切换
- **多 ABI**：`arm64-v8a`（真机主目标）/ `armeabi-v7a`（32 位旧设备）/ `x86_64`（模拟器），三份预编译 `libmilanime.so` 均带源码指纹校验；TensorFlow Lite 依赖包同步提供对应 ABI 库
- **JNI 边界**：只传 `String` / `String[]` / `int` / `boolean`，不传复杂对象；错音提示随快照第 4 槽返回（`cuoyinHint` 导出已删除）；除 v0.9.234 起的轻量同步方案状态机 `schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit` 外主线程不直接调用 NativeBridge（这 4 个调用已带输入会话 token 校验并计入 schemeJni 耗时指标）
- **依赖白名单**：TensorFlow Lite 2.17.0（仅端侧拼音纠错推理，随 APK 内置 arm64-v8a / armeabi-v7a / x86_64 库）；测试期仅 JUnit 4.13.2 与 Robolectric 4.18.1（不进入 APK）；Rust 仅 `jni 0.22.5`（全部导出使用 `EnvUnowned + with_env + ErrorPolicy`）、vendored `msime-engine 0.2.0`（`Cargo.toml` 声明 SPDX：MPL-2.0 AND BSD-3-Clause AND BSD-2-Clause AND CC-BY-3.0 AND Unicode-3.0 AND Apache-2.0 AND Apache-2.0 WITH LLVM-exception AND MIT AND WTFPL；`metasequoiaime/msime` 主仓 `crates/engine` 基线 `d10a01bc` + 本地定制，离线路径依赖）、`rusqlite 0.43.0`（bundled SQLite 3.54.1，`THREADSAFE=1`）；`Cargo.lock` 共 115 个传递 crate，完整清单见 `THIRD_PARTY_NOTICES/rust-cargo-lock-sbom.json`（由 `tools/generate_rust_sbom.py` 生成）；无 Compose、无 Vitro、无 ONNX Runtime、无网络库；**v0.9.284 起 arm64-v8a 额外打包** PhonoP2C 模型 `assets/phono`（beta01-rvq96-r3，CC BY-NC 4.0，仅限非商业使用）与 `libphono_core.so`（Apache-2.0）/ `libmilanime_phono.so`（仓库内 C 桥）/ `libc++_shared.so`（Apache-2.0 WITH LLVM-exception），其它 ABI 与缺失资产自动回退现有引擎；完整许可文本见 `THIRD_PARTY_NOTICES/phono-core/` 与 `assets/licenses/PhonoP2C-CC-BY-NC-4.0.txt`

## 已实现能力

| 能力 | 说明 |
|---|---|
| 全拼输入 | 26 键全键盘 + 10 组模糊音默认开启；v0.9.237 补入多音姓氏单字读音（曾/单/解/区/查/仇/乐/缪/覃/朴/尉/万/俟/仝/缴/笪）、复姓/称呼与易错地名（单县/歙县/黟县/鄄城/浚县/蔚县/乐清/乐亭/番禺/大埔/犍为/尉氏/洪洞/解州/繁峙/会稽/尉迟/万俟），除 `zeng` 按姓氏场景把「曾」提到首选外不改写既有高频词首选（zh/z、ch/c、sh/s、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang、un/ong；v0.9.228 取消 n/l，v0.9.229 取消 f/h；设置页可整体开关）；首帧后后台初始化引擎，SQLite 主词库首次后台原子落盘 + fsync；`.qj/.bin/.gram/.safetensors` 以 APK 未压缩资产直接 mmap 切片，不再整份解压 |
| 中文标点后按空格转换 | v0.9.230 学习水杉输入法 0.11.0（默认关闭，设置页「标点」开关）：中文空闲时刚上屏的单个中文标点（`，。！？；：`）后紧接按空格，删除中文标点并改写为 ASCII 标点 + 一个空格，括号、引号、书名号、顿号只转 ASCII 不补空格；v0.9.231 补齐顿号 `、` 与直角引号 `「」『』〖〗〈〉`；仅在会话一致、未组字、光标前真实字符仍是该标点时触发，其他按键/上屏、切换输入框、真实光标移动都会清除，删除后同步选区回声与 `contextHistory` |
| 智能标点上下文 | v0.9.231 学习水杉输入法 0.11.0（默认开启，设置页「标点」开关）：中文空闲且光标紧跟 ASCII 数字/字母时，`,` `.` `:` 保持半角（`3.14`、`12:30`、`v1.2`、`gmail.com`）；其余标点仍中文映射；2 秒内再按同一键把刚输出的半角 `, . :` 改为中文 `，。：`，仅当光标前仍是该半角字符、无组字、无候选且会话未切换时生效 |
| 中文双击空格补句号 | v0.9.231（中文默认关闭，设置页「标点」开关；英文始终启用）：空闲时 500ms 内连按两次空格，若前文为非空白字符加一个半角空格，则删除该空格并写回 `。`（英文 `. `）；组字、空格转换、行首/空白后、切换输入框、真实光标移动、退格或其他上屏都会清除状态 |
| 成对标点自动补全 | v0.9.231（默认关闭，设置页「标点」开关）：中文模式输入 `（）《》〈〉【】「」『』〖〗“”‘’` 的左半边时自动补右半边，光标停在中间；再按对应右半边且光标后仍是刚补的符号时跨过它；最多 16 层栈按输入会话隔离，光标移走/退格/切框/读不到后文清栈并照常输入 |
| 引擎方案化、宿主薄壳化（v0.9.234） | 全拼按键路由、中文/英文标点映射、智能标点上下文、重复标点、空格转换、成对标点自动补全/跨过、双击空格、退格/空格/组字语义全部由 Rust `scheme.rs` 状态机决策；JNI `schemeKey` 返回动作脚本，Android 宿主只收集光标上下文与偏好、操作 `InputConnection` 和生命周期/展示；同一份状态机带 16 个 Rust 单测。同步移除本地工具面板与工具栏第 4 按钮（日期/拆字/文本编辑），恢复三按钮工具栏，并修复剪贴板面板字段初始化顺序 NPE |
| 邮箱后缀候选（v0.9.232） | 默认开启，可在设置「输入辅助」关闭：光标在 `xxx@` 后显示匹配的常用后缀（`@qq.com`/`@163.com`/`@gmail.com` 等），按已打域名前缀过滤，不区分大小写；已完整时不提示；点按替换域名；只读光标前 ≤64 ASCII 字符、不联网、不落盘，密码框不触发 |
| 算式结果候选（v0.9.232） | 默认开启，可在设置「输入辅助」关闭：光标前是完整四则算式（`+ - × ÷`、括号、小数、全角数字/运算符）时显示 `=结果`（如 `12*12 → =144`，BigDecimal 精确小数，除不尽保留 10 位），点按上屏；算式后已有 `=` 只上屏结果；日期/电话号码不触发，除零/过大不显示，密码框不触发 |
| 退格加速与上滑快删（v0.9.232） | 连删三段加速：按住 420ms 后 8×70ms → 12×45ms → 30ms；按住退格向上滑 8dp 进入快删待命、松手清空光标前文本（最多 256 轮×4096 字符），滑回 3dp 内取消；设置可关 |
| 设置体验（v0.9.232） | 设置项长说明折叠为可点开的「ⓘ 说明」弹窗，搜索框按关键词定位（不筛选/不改值，支持匹配折叠说明全文）；新增「关于与开源许可」弹窗；现场诊断支持系统文件选择器导出 ZIP（只含设备/阶段/异常摘要，不含输入内容/剪贴板/词频/凭据）；新增直角引号样式开关 |
| 候选栏 | 固定高度两行（上拼音/下候选），字号固定 19.0sp 不压缩；折叠态最多显示设置所选个数（默认 8，可选 4~8），按候选实际文字宽度 + 固定间距分配槽位，长词时自然减少本行可见数、可横滑查看后续候选；首选高亮块 + 展开网格（最多 40 个，首行沿用折叠态原位槽位，第 2 行起同列锚定首行、最多 8 列，首行固定、下方滚动，高度按行数自适应） |
| 候选重排 | 生产候选卫生过滤、排序/来源配额、纠错合并与已上屏记忆提升全部由 Rust `candidate_ranker`/`engine` 管线执行：精确匹配置顶、末尾重复字母纠错（`zhong'guoo`/`shijiee` → 中国/世界）、本地搭配前置、重复去重；来源标签贯穿快照并在排序/配额层隔离；英文混输补全/英文尾词合成已移除（`wo'yao'meeting` 不再合成 `我要meeting`） |
| 拼音纠错（Seq2Seq） | 内置 `models/pinyin_seq2seq.tflite`（271 KB，动态范围 int8，约 5.3M MACs）：Encoder 自注意力 + 每字符 3 槽位的交叉注意力 Decoder，对切不成合法全拼的含噪串（如 `zhonngguo` → `zhongguo`、`nihoa` → `nihao`）在拼音层做序列转录；v0.9.283 用完整基线词库重新训练为 26 键真实手误分布（邻键替换 30%、换位 22%、重复键 16%、漏键 14%、插键 8%，1–2 处编辑，不再混入模糊音/合法恒等冲突样本）；输出串作为提示交给 Rust `correction`/引擎与规则纠错变体合并后结合词频/上下文试算，模型不可用时静默降级；TFLite 推理放到按键之外的单线程后台预计算并缓存结果，按键路径只查内存，完成后回主线程刷新候选；不联网、不记录输入内容 |
| PhonoP2C 备选整句候选（v0.9.284） | arm64-v8a 可选实验路径（默认开启，设置「联想与学习」可关闭）：内置 `assets/phono`（PhonoP2C beta01-rvq96-r3，44 MB zip / 解包 48 MB）与 `libphono_core.so` 0.2.0 + C JNI 桥 `libmilanime_phono.so`；仅在中文组字态、非敏感框、连续全拼可完整切分为 3–32 个合法音节且停键 180ms 后，在单线程有界队列推理「中文上文 + 连续拼音 → 整句汉字」；结果按「拼音+上文」LRU 缓存，最多 3 条作为本地专属候选（`displayMap=-1`）插在引擎前 8 个候选之后，不改变引擎 Top1/Top5/Top8 排序；含笔误/简拼/超长串直接跳过，交回 Rust/TFLite 纠错；非 arm64 或资产缺失按预期回退，arm64 初始化/推理异常会记录一次原因日志（v0.9.286 起）并回退。模型权重 CC BY-NC 4.0（仅限非商业使用），未随包分发 GPL-3.0 基础词典（仅模型推理）；不联网、不记录输入内容 |
| 本地学习 | 仅保留自学习词库（已取消个人词库）：引擎词频、next-word prediction、`LocalPredictor` 本地词对（最多 600 对）；`TypedHistory` 记录同一拼音上次上屏的字/词，下次输入自动置顶（最多 300 组，600ms 防抖落盘）；密码 / `IME_FLAG_NO_PERSONALIZED_LEARNING` 输入框关闭学习、联想、上下文与校对 |
| 英文 / 拼音核心 | **v0.9.97：英文专项优化已按用户要求移除，仅保留基础直输 / 拼音核心**。中文组字不再并入英文候选、不做英文前缀补全/纠错/上下文排序/英文校对/英文索引；`拼/英` 切换键保留时英文模式只做字母直接上屏与标点直输（候选栏为空、无纠错/自动替换）。v0.9.219 起引擎把英文库改为可选资源：`msime-english.db` 与 SCOWL 许可文本不再随包，`prepare_runtime_paths_without_english` / `replay_without_english` / `reset_learned_data_without_english` 覆盖初始化、回放与重置；升级安装会清理旧残留文件 |
| 剪贴板历史 | 本地最多 100 条（单条上限 10,000 UTF-16 字 / 100,000 UTF-8 字节，v0.9.232 由 30 条提升），后台也持续采集（不依赖键盘可见；密码/验证码 `privateInput` 输入框不采集），去重、自动持久化、带时间与固定元数据；面板支持点选上屏 / 固定 / 删除 / 清空 / 空态隐私说明 / 搜索（内置 26 字母小键盘，不依赖系统软键盘） |
| 渲染优化 | `CandidateBar` / `KeyboardView` 使用原生 Canvas 自绘与槽位/宽度缓存，主线程提交帧；按键预览层与键盘分层绘制，展开候选网格仅覆盖键区且不自增高窗口；液态玻璃模糊走原生 Backdrop 或 `TYPE_APPLICATION_MEDIA` 子窗口，不支持时自动回退实色/半透明底 |
| 外观 | 深色扁平键盘 + 浅色/深色液态玻璃（原生 Canvas 自绘 + 窗口模糊子窗口 `TYPE_APPLICATION_MEDIA`，不支持模糊自动回退清晰半透明）；可选圆角、背景不透明度、模糊强度、键盘高度 0.92/1.00/1.14/1.28、候选字号固定 19.0sp、按键预览 |
| 触摸韧性 | 画布级多点触控；按键间隙/行间距由最近键命中兜底（16dp 容差内按最近矩形边），抬手仍在容差内时始终按初始按下键生效，消除布局 margin 死区；多指独立跟踪，不依赖 View pressed 状态 |
| 按键反馈与动效（v0.9.233 / v0.9.236） | 所有键（字母/功能/数字/标点/动作）按下只播放前 140ms 从键心扩散的短涟漪（多指各自独立、只重绘按键脏区），v0.9.236 起不再叠灰色/白色按压底色；系统 `ANIMATOR_DURATION_SCALE=0` 或设置关闭时不绘制反馈；不发声、不震动 |
| 字母上滑符号与逗号标点层（v0.9.233） | 字母键按住向上滑过 14dp 输出键顶符号/数字（预览气泡同步显示将输入字符），组字中自动禁用避免选词误触；长按逗号 450ms 弹 `。！？、；：` 浮层，默认 `。`，手指右滑每 18dp 切换、松手上屏；TalkBack 描述同步补充新手势 |
| 按键/解码线程 | 词典/解码/学习等 `NativeBridge` 引擎调用串行到专用 `milanime-engine` 线程（Rust `thread_local` 会话固定归属该线程）；按键热路径异步提交并只应用最新一代快照，错音提示由 Rust 快照携带；主线程只同步调用轻量 Rust 输入方案状态机（`schemeKey/schemeReset/schemeCursorMoved/schemeExternalCommit`，带 session token 校验，耗时计入 PerformanceMetrics.schemeJni）；`SelectionEchoTracker` 忽略自己提交后的迟到选区回声，只有光标明确移出有效组字范围才取消组字；键间空隙由 `KeyboardView` 最近键命中兜底 |
| 性能基线 | 端侧 `PerformanceMetrics` 内存环形缓冲记录每键延迟、引擎解码耗时与 `FrameMetrics` 帧总耗时，输出 P50/P99 与 jank 比例（不写盘、不记录输入内容）；`scripts/perf-baseline.sh` 提供 adb FrameTimeline/Perfetto 真机采集流程（无设备输出 BLOCKED）；`scripts/perf-regression.sh` 跑主机确定性 FrameTimeline 夹具 + 重排 held-out 评估并对照 `perf/host-frame-baseline.json` 做 P50/P99/掉帧回归门禁 |
| 行为 | 无震动、无音效、不做简繁转换、无统计；候选与上屏固定简体 |

## 目录结构

```
milanime/  （应用名：米兰键盘；英文标识 milanime；包名 com.milanime）
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── dict/            # msime-pinyin.qj / msime-pinyin.db（最小 schema 壳）/ msime-bigram.bin / msime-trigram.bin / msime-nextword.bin / msime-contextlm.bin / msime-rerank.bin / sentence-model.safetensors / qwen14b-zh-hans.gram + dict_manifest.json + 许可证；全部文件按精确大小 + SHA-256 校验
│       │   ├── models/          # pinyin_seq2seq.tflite（离线拼音纠错）
│       │   ├── phono/           # v0.9.284 arm64 可选 PhonoP2C 模型（manifest.json + bins/ + vocabs/，首次使用解包到 filesDir/phono/；CC BY-NC 4.0）
│       │   └── licenses/        # v0.9.284 PhonoP2C 许可文本（CC BY-NC 4.0 / notice）
│       ├── java/com/milanime/
│       │   ├── ImeService.kt          # 生命周期、按键状态机、异步引擎线程、快照应用、后台预热
│       │   ├── ImeClipboardController.kt # v0.9.255 从 ImeService 拆出的剪贴板历史/面板/监听协调器
│       │   ├── ImeIdleAssistController.kt # v0.9.256 从 ImeService 拆出的空闲态本地助手（邮箱/算式）协调器
│       │   ├── ImeCorrectionController.kt # v0.9.257 从 ImeService 拆出的纠错词/TFLite 提示缓存/异步探测协调器
│       │   ├── ImeAppearanceController.kt # v0.9.258 从 ImeService 拆出的深浅色/面板/毛玻璃子窗口/底部避让协调器
│       │   ├── ImePresentationController.kt # v0.9.259 从 ImeService 拆出的快照解码/展示代次/长句轮询/联想回填协调器
│       │   ├── ImeEngineController.kt # v0.9.260 从 ImeService 拆出的引擎执行器/初始化单飞/冷启动按键暂存/学习库维护协调器
│       │   ├── ImeTextController.kt   # v0.9.261 从 ImeService 拆出的上屏/退格/成对标点/上下文与本地记忆协调器
│       │   ├── ImeSchemeController.kt # v0.9.262 从 ImeService 拆出的按键入口/Rust 方案命令/Rust scheme JNI 宿主
│       │   ├── ImeActionController.kt # v0.9.262 从 ImeService 拆出的中英切换/动作键门控/候选选择控制器
│       │   ├── ImeAuxTextController.kt # v0.9.265 从 ImeService 拆出的字母入队/组字收拢上屏/编辑器动作控制器
│       │   ├── ImePrefsController.kt   # v0.9.266 学习/联想/模糊音/纠错/神经重排开关同步
│       │   ├── ImeInputSessionController.kt # v0.9.266 输入会话/选区回声/自动大写/动作键可用态
│       │   ├── ImeInputViewController.kt # v0.9.266 输入视图创建/首帧守门/窗口兜底/内联建议
│       │   ├── ImeLifecycleController.kt # v0.9.266 onTrimMemory/学习重置/隐藏与设置动作/onDestroy 收尾
│       │   ├── TextContextOps.kt      # v0.9.261 文本上下文 64 字符裁剪/代理对退格/末尾汉语词提取纯 JVM 辅助
│       │   ├── NativeInputView.kt     # 默认键盘表面：候选栏 + 键盘 + 覆盖层宿主（折叠/展开/剪贴板三态等高）
│       │   ├── KeyboardView.kt        # 自绘键盘（点按、长按连删、空格滑动移光标、按键预览）
│       │   ├── SafeInputView.kt / ImeInputView.kt
│       │   ├── ClipboardPanel.kt / ClipboardStore.kt / LearningStorage.kt
│       │   ├── CandidateBar.kt / CandidateSpacing.kt / CandidateClipPolicy.kt / PinyinSegmenter.kt
│       │   ├── *Policy.kt / PreferenceRules.kt / UiConstants.kt（纯函数策略，便于单测）
│       │   ├── PinyinSeq2SeqCorrector.kt / PinyinSeq2SeqCodec.kt
│       │   ├── NativeBridge.kt / DictInstaller.kt / DictManifestData.kt / CrashJournal.kt / Prefs.kt / SettingsActivity.kt
│       │   ├── ImeInsetsAnimation.kt / NativeBackdrop.kt / GlassBlurWindow.kt / LiquidGlassEffect.kt / InlineSuggestionCompat.kt
│       │   ├── LocalPredictor.kt / TypedHistory.kt / PerformanceMetrics.kt / SelectionEchoTracker.kt / TrimMemoryPolicy.kt
│       │   └── MilanimeApp.kt
│       └── res/ + jniLibs/{arm64-v8a,armeabi-v7a,x86_64}/libmilanime.so
├── rust/
│   ├── src/lib.rs                     # JNI 导出（只做类型转换与转发）
│   ├── src/engine.rs / rerank.rs      # msime-engine 适配层 + Rust 单元测试
│   ├── vendor/msime-engine/           # 水杉主仓 crates/engine 基线 d10a01bc + 本地定制（MPL-2.0，QJ/NWX1/log 权重，可选英文库）
│   └── examples/                      # host_bench / host_eval / host_smoke / frame_timeline_bench 等
├── scripts/
│   ├── fetch-repo-assets.sh           # 克隆后恢复 Release 中的词典/模型/预编译 .so/词库源数据（SHA-256 校验，只补齐缺失文件不覆盖已有文件）
│   ├── required-repo-assets.txt       # Gradle ensureRepoAssets 与 bootstrap-assets.sh 共用的必需资产单一清单
│   ├── build-rust.sh / bench-host.sh / check-privacy.sh / verify-all.sh
│   ├── perf-baseline.sh / perf-regression.sh / run-selftest.sh / selftest/RankerSelfTest.java
│   └── run-eval.sh / run-correction-eval.sh / rebuild-lexicon.sh / verify-rust-lib.sh
├── tools/                             # 词库构建与回归工具（build_clean_lexicon.py / build_rime_frost_base.py / generate_dict_manifest.py / lexicon/ Qwen v8~v12 统一管线与门禁）+ train_pinyin_seq2seq.py
├── docs/                              # AUDIT_v*.md、LEXICON_DIFF/REGRESSION_*.md、历史归档 ARCHIVE
├── README.md / BENCHMARK.md / PERF_BASELINE.md / OPTIMIZATION_LOG.md / OFFLINE_ARCHITECTURE_AUDIT.md / MEMORY_BACKGROUND_AUDIT.md
└── perf/                              # 主机性能基线夹具
```

## 构建与验证

环境：JDK 17、Android SDK（compileSdk/targetSdk 37，minSdk 26，build-tools 37.0.0）、NDK 30.0.16248370、Rust edition 2024 + cargo-ndk 4.1.2；`scripts/build-rust.sh` 会把 `minSdk=26` 显式传给 `cargo-ndk -P`，clang 目标为 `aarch64-linux-android26`。

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$ANDROID_HOME/build-tools/37.0.0:$PATH"

# v0.9.123 起 release 使用独立签名配置；v0.9.213 起固定沿用最早 debug 证书（SHA-256 e99ca0...c3ba7）
bash scripts/check-release-signing.sh

# 1. 交叉编译 Rust 引擎（仅在 Rust 改动时需要；同时写入 .so 源码指纹 stamp）
./scripts/build-rust.sh

# 2. 构建 release APK（R8 + 资源缩减；缺 release 签名直接 fail-fast；只交付 release APK）
./gradlew :app:assembleRelease --console=plain

# 3. 验证
bash scripts/check-release-signing.sh
bash scripts/verify-rust-lib.sh
cargo test --manifest-path rust/Cargo.toml --offline
./gradlew :app:testDebugUnitTest --console=plain --no-daemon
python3 -m unittest discover -s tools -p 'test_*.py'
bash scripts/verify-all.sh
./scripts/run-selftest.sh
./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk
```

## 许可证

- 本仓库整体按 GNU GPL v3.0（`LICENSE`）分发。
- 内置 Rust 引擎 `rust/vendor/msime-engine` 以水杉主仓 `metasequoiaime/msime` 的 `crates/engine`（提交 `d10a01bc5710b853a979da911535c09ed5b21283`，版本仍为 0.2.0）为上游基线，三方合并保留本项目本地定制，按 vendor `Cargo.toml` 声明的多许可组合分发（MPL-2.0 AND BSD-3-Clause AND BSD-2-Clause AND CC-BY-3.0 AND Unicode-3.0 AND Apache-2.0 AND Apache-2.0 WITH LLVM-exception AND MIT AND WTFPL；MPL-2.0 的 Exhibit B 未附加，可与 GPL-3.0 代码组合；完整传递依赖见 `THIRD_PARTY_NOTICES/rust-cargo-lock-sbom.json`；许可文本 `rust/vendor/msime-engine/LICENSE`，来源与修改见 `docs/ENGINE_VENDOR_PROVENANCE.md`、`THIRD_PARTY_NOTICES/msime-engine-NOTICE.md`）。
- 随包词典与模型的逐项来源、署名和许可保存在 `app/src/main/assets/dict/licenses/` 与 `THIRD_PARTY_NOTICES/`：当前词源为 rime-frost（GPL-3.0）、rime-qwen-freq（MIT，含 octagram 模型与 v8~v12 派生产物）、rime-wanxiang（CC-BY-4.0，仅少量派生校准词）、中文维基语料（CC BY-SA 4.0，ngram/上下文统计）及项目原创 TSV；GPL-3.0 与 CC-BY-SA 4.0 数据对再分发有同许可/署名要求，闭源发布前必须先替换这些数据。`msime-english.db` 与 SCOWL 许可文本已自 v0.9.219 起移除。

## 离线数据与体积

- 词典来源：白霜拼音 `gaboolic/rime-frost`（上游提交 `bd804bd6bc95c02b3b3dcc6e2018725841f13992`，2026-12-27）核心表（8105/base/ext/others）与 21 个领域细胞词库正权重词条，叠加项目原创 TSV 词表；基线库 `tools/lexicon/sources/base-rime-frost-bd804bd.db.gz` 内嵌 `hotword_batches`（31 个批次共 275 条「知乎热榜缺词」weight=0 热词）与 `hotword_qwen_signals`（Qwen 通用四源 zhwiki/zhwiktionary/moegirl/web_slang 对每条热词的多源信号），构建期自动识别并按保守权重分配/同音保护；Qwen 侧使用 rime-qwen-freq v0.4.1 资产，通过 `tools/lexicon/build_qwen_pipeline.py` 统一可重跑 v8~v12 补充/校准（v12 67 条），`check_qwen_calibration.py` 做指纹/可选重算门禁。当前 `DICT_VERSION` 2.4.39，完整词库 415,126 条（v2.4.39 新增 `H2IX` 2 音节键哈希直查段、`msime-word-attrs.tsv` 词条领域/语体属性表（2,366 词）、同音组语料重估（仅调权不改词条数）与下一词蒸馏扩充 NWX1 405,979→416,173 条；v2.4.38 为离线派生索引段 `JPIX/NSIX/HANS`，不增删词条；v2.4.37 校准 415,077→415,126；v2.4.36 补入 通义千问/胖东来/新型工业化 并抬升 数智化/干饭/风电，同键 Top1 调整 2 处（`gan'fan` 干翻→干饭、`feng'dian` 疯癫→风电）；v2.4.35 补入现代语境词 团播/深度求索/前置仓/基因编辑 并抬升 山姆/智谱，同键 Top1 仅 1 处调整；v2.4.34 新增 32 条姓氏/地名读音与称呼词，同键 Top1 仅 9 处调整、其中高权重首选 1 处（`zeng` 增→曾），姓氏/地名/未打完韵母评测集 23/23 进 Top8；v2.4.33 将「等急了」补入日常口语并提升权重，`deng'ji'le` 全拼首选改为「等急了」，`deng'ji'l` 混合末声母输入同时给出 等急了/登记了/登机了；v2.4.32 新增 167 条聊天口语与常用词；v2.4.30/2.4.31 已补入口语与「嗯嗯 / 嗯呢 / 嗯呐」）；版本/指纹/清单由 `tools/lexicon/DICT_VERSION` → `tools/generate_dict_manifest.py` 单一真源生成；上游更新执行 `python3 tools/update_upstream_lexicon.py`（`--check-only` 有更新返回 2、已最新返回 0）。
- 整句模型：`msime-bigram.bin` + `msime-trigram.bin`（各 6,000,016 B，中文维基词序列统计，CC BY-SA 4.0）；缺失时引擎自动降级。上下文二级特征 `msime-contextlm.bin`（921,440 B，v0.9.222 起纯 CLM1 字符 bigram，已移除 WFQ1 维基词频先验，中文维基语料 CC BY-SA 4.0）。
- octagram 搭配模型（v0.9.186）：`qwen14b-zh-hans.gram`（11,935,788 B，SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d`，Rime octagram Darts 只读 mmap，MIT，许可文本 `licenses/rime-qwen-freq-MIT.txt`）；默认作为 `SentenceAssociationOptions.collocation_model` 注入整句词格，不引入运行时大模型，文件缺失或 `MILANIME_NO_GRAM=1` 自动回退。
- 整句重排：`sentence-model.safetensors`（4,486,280 B，4.5 MiB，后台异步评分 + 结果记忆化缓存）；`msime-rerank.bin`（36,944 B，VOCAB=1024 / D32 / 1 层 / 2 头，int8 mmap + 前缀 KV 缓存）默认开启（设置页可关闭）。
- 离线评测：`eval/zh_eval.tsv`（62 条）与长句/短词/词库回归集，入口 `scripts/run-eval.sh`（Rust `eval_baseline` / `eval_engine` / `eval_snapshots`），报告写入 `eval/`；全部为合成样例，无真实用户数据。词库发布另有 `tools/lexicon_diff_gate.py` 与 `lexicon_regression_gate.py`（diff、热词生存集、同音保护集、noise@8、生僻字率、Top1 位移）接入 `scripts/rebuild-lexicon.sh` 与 `verify-all.sh`。
- 词库工具链说明与来源逐项许可见 `tools/lexicon/SOURCES.md`；旧审计/遗留脚本已删除，历史细节以 git tag 为准。

## 更新日志（近期，历史版本压缩）

| 版本 | 要点 |
|---|---|
| v0.9.287 | 审计收尾（静态审计后的工作流/引擎治理）：Rust 会话 `enabled_schemes` 收窄为仅 `Quanpin`，不再构造双拼/五笔/日文 provider（避免重复打开主词库与 n-gram 预热），新增 `product_enabled_schemes_only_allows_quanpin` 单测；`verify-all.sh` 缺少 release classes 时由 `[SKIP]` 改为 FAIL，并加入源码级 `check-privacy.sh` 门禁；新增 `scripts/required-repo-assets.txt` 作为 Gradle `ensureRepoAssets` 与 `bootstrap-assets.sh` 共用清单（覆盖全部词典/Phono/Rust/工具数据）；仓库资产包刷新为 `milanime-repo-assets-v0.9.287.tar.gz`，`fetch-repo-assets.sh` 默认只补齐缺失文件不覆盖已有文件；CI workflow 的 `concurrency`、`paths-ignore`、显式 NDK 与 Cargo/NDK 缓存等改进因当前 GitHub 凭据缺少 `workflow` scope 未随本版本推送，保留在本地分支 `pending/ci-workflow-v0.9.287`；退役已失修的孤立 `check_clean_guard.py` 与旧基线，清理历史 llama.cpp 许可残留；修正 README/BENCHMARK/MEMORY/OPTIMIZATION 文档冲突；无新增权限/依赖，词库不变（`DICT_VERSION` 2.4.39）；见 `docs/AUDIT_v0.9.287.md` |
| v0.9.286 | 黑盒静默失败审计：修复 `NativeInputView` / `SafeInputView` 首次测量过渡态误报「键盘高度测量异常：键盘被量为 0 高」并永久顶高面板的问题，改为 `KeyboardHeightDiagnosticPolicy` 连续 150ms 探针确认稳定零高后才显示、恢复健康后自动隐藏；补上 arm64 PhonoP2C 初始化/推理失败日志、原生 Backdrop 挂载失败日志、键盘基础层/玻璃层位图分配失败日志（均只记首次原因，避免刷屏）；新增 `KeyboardHeightDiagnosticPolicyTest`、`SilentFailureAuditV09286Test`；无新增权限/依赖/资产，词库不变（`DICT_VERSION` 2.4.39） |
| v0.9.285 | 黑盒实测修复液态玻璃静默退化：`LiquidGlassShader` 的 `tint` 声明为普通 `half4`，此前误用 `setColorUniform` 在 Android 13+ 抛 `IllegalArgumentException: attempting to set a color uniform using the non-color specific APIs: tint`，预热与建链都被 catch 后回退纯模糊，AGSL 液态透镜自 v0.9.277 起实际从未生效；改为 `setFloatUniform` 写 4 个浮点分量（`TINT_R/G/B/A`），模拟器 API 34 实测预热/建链无警告、液态透镜生效；新增 `LiquidGlassTintUniformV09285Test` 静态回归；无新增权限/依赖/资产，词库不变（`DICT_VERSION` 2.4.39） |
| v0.9.284 | 接入 P2 备选架构 PhonoP2C + phono-core（arm64-v8a 可选、默认开启、可关闭）：新增 `PhonoBridge`（JNI 懒加载 + 仅首次初始化）、`PhonoInstaller`（assets/phono 首次解包到 filesDir/phono/beta01-rvq96-r3）、`PhonoAssistController`（180ms 防抖、单线程队列、LRU 16 缓存、代次/输入会话/预编辑校验）、`PhonoCandidateMerger`（最多 3 条本地专属候选，插在引擎前 8 候选之后，不改变引擎 Top1/Top5/Top8）；仅在 3–32 个合法音节的干净全拼启用，笔误/简拼走原 Rust/TFLite 纠错；新增 `scripts/build-phono.sh`、`PhonoCandidateMergerTest` 单测、verify-all Phono JNI/许可门禁；arm64 打包 `libphono_core.so` + `libmilanime_phono.so` + `libc++_shared.so`，模型权重 CC BY-NC 4.0（非商业）与 Apache-2.0 许可文本随包披露；仓库资产包刷新为 `milanime-repo-assets-v0.9.284.tar.gz`（含 Phono 模型与库），`.apk-size-limit-mb` 80→132；真实 Linux JNI+模型验证 4–11ms/次，zh_eval 纯模型 top1 35/62（低于当前引擎基线 42/62），因此仅作增量候选不抢占首位；见 `docs/AUDIT_v0.9.284.md` |
| v0.9.283 | 离线拼音纠错小模型重训：`tools/train_pinyin_seq2seq.py` 修复运行时壳库无 `tbl_%` 数据时的静默空集问题（自动回退完整基线库 `base-rime-frost-bd804bd.db.gz`，并支持 `.db.gz` 直读）；合成噪声改为 26 键真实手误权重（邻键替换/换位/重复尾键/漏键/插键，1–2 处编辑、seed 固定、默认 6 epochs），移除与引擎 10 组模糊音冲突的模糊音/干净恒等样本；同一 2000 条留出合成手误集 exact-match 由 32.9% 提升到 39.3%，示例 `nihoa → nihao`、`pengyo → pengyou`、`haoo → haoo` 转录恢复正确；模型仍为 271,648 B 动态范围 int8，接口/端侧推理与缓存路径不变；纠错引擎评测保持 18/18 召回、Top1 16/18、79 条干净输入改坏 0/0.00%；无新增依赖/权限，词库不变（`DICT_VERSION` 2.4.39） |
| v0.9.282 | 拼音联想与纠错双升级：① `CorrectionIndex` 暴露 `CorrectionBucket`（Exact/FaultTolerant）与 `top_cost`，宿主 `probe_corrections` 先独立查精确桶，容错桶需超过校准余量（非法输入 250、合法可恢复笔误 500）才允许翻盘，4 字母短串两处编辑无压倒收益时拒绝、强精确词库命中需多 150 分，既有 18/18 纠错召回与 79 条干净输入 0 误改保持不变；② 4.5 MiB 句模型接入上屏后神经下一词联想：空闲刷新时以最近 64 字上下文按候选总对数概率重排前 12 条，领先原首选 0.35 nat 才改序并同步来源，按键路径不推理、重复刷新稳定不闪烁；③ 整句重排升级为静态词频 + 神经分的单调混合组合器（λ 默认 0.7，可用 `MILANIME_SENTENCE_LAMBDA` 离线扫描），只在综合分明确领先时改首选；④ 修复异步联想 `poll_prediction` 就绪后旧快照不失效的问题；新增 `rust/tests/v09282_upgrades.rs` 与 2 项单元测试；无新增权限/依赖、词库不变（`DICT_VERSION` 2.4.39） |
| v0.9.242 | 拼音/词库第六批：物理单键误触救援（`womeb` → 我们、`yigw` → 一个、`yinweu` → 因为、`dqnshi` → 但是、`supyi` → 所以、`uaishi` → 还是、`yinfi` → 因此、`nave` → 那个）：仅对非合法完整拼音生成 QWERTY 相邻键替换/相邻换位变体，查询完整音节切分整词并按高频权重前置；`zh_typo_physical_v1` 398/579/613 → 551/695/720（neighbor 179/195/196、transpose 169/190/193）；其余评测集与 2.4.36 词库全部持平；新增物理误触回归测试；无新增权限/依赖 |
| v0.9.243 | 性能专项：`.qj` 索引支持混合音节宽度路径分组查询（不再整批回退 SQLite）、简拼精确码 `jp_exact` 改为按首字母码排序的下标二分（5 字母生僻简拼从 ~20ms 降到亚毫秒）。所有评测集命中率与 v0.9.242 完全持平；`zh_typo_physical_v1` 800 例延迟 p50 9.1→3.6ms、p95 47.4→12.3ms、p99 86.1→17.5ms、max 184→59ms；见 `docs/AUDIT_v0.9.243.md` |
| v0.9.246 | 纠错底层重构：移除有限变体枚举/高频词表/多层阈值，改为直接在 `.qj` 排序键索引上做带权编辑距离搜索，按「对数词频 − λ×编辑代价 − 词长/首音节先验」统一打分；纠错 Top5 18/18、Top1 16/18，p50 38.9ms→29.8ms |
| v0.9.247 | 运行速度与内存专项：修复未打完单个音节（`zhon`→`zhong`）被误判为混合简拼而触发整句合成 DP 的 3ms 尖刺，`zhonggou` 逐键 p95 3.23ms→0.39ms、p99 3.45ms→0.43ms、每键分配 147KB→43KB；按全拼实际热度下调九键遗留的 lattice/行/整句/二元记忆缓存容量，400 轮混合输入 RSS 24.8MB→22.3MB；纠错探针改为共用运行代次 `.qj` 同一文件，并收紧 SQLite 页缓存上限；见 `docs/AUDIT_v0.9.247.md` |
| v0.9.248 | 暗黑模式按用户截图校准：底板 `#2C2E2F`、字母/空格键 `#5C5E5F`、功能键 `#3A3C3D`、动作键蓝 `#5789DA`、主文字纯白；工具栏圆钮改深灰底 + 高对比近白图标；候选栏首候选/光标同步新蓝，桌面与键盘深色外观统一 |
| v0.9.249 | 修复暗黑模式偏暗：默认 50% 不透明度此前把实色色板二次半透明（键帽 `#5C5E5F` 叠成 `#434645`、底板 `#2C2E2F` 叠成 `#282B2A`）。深色模式改为固定实色底板与键帽、不挂毛玻璃子窗口，不透明度滑杆仅作用于浅色玻璃主题；暗色外观与参考截图一致 |
| v0.9.250 | 长拼音输入性能专项：词库最长 7 音节，长句逐键不再对 8+ 音节前缀做无效精确回查、模糊展开和近音整词查询；模糊前缀预算只花在 1..7 音节有效前缀上，并扩容整句解码缓存避免长句逐键循环未命中。68 字母长句 host 基准逐键平均 709→378us、p99 1.6–1.9ms→1.05ms、分配 4970→1493 次/键、内存分配 356→130KB/键；136 字母超长句平均 3254→535us；见 `docs/AUDIT_v0.9.250.md` |
| v0.9.251 | 修复首次「完整音节 + 未完成声母」输入卡顿与错位生成整句抢首选：简拼索引由首次全库排序改为按首字母分桶惰性构建、首字母压 u64 整数二分并跳过含 i/u/v 的无效声母码（`ni'y` 末键 322ms→0.32ms、`ka'y` 310ms→1.8ms、`zgr/sgf` 首次 2.5–2.7ms）；生成整句 exact 判定要求音节切分与展示输入一致，`ka'yixia` 首位由「卡以西啊」修正为「看一下」；见 `docs/AUDIT_v0.9.251.md` |
| v0.9.272 | 混合前导声母候选排序（`s'chen`）：前导声母 + 后续完整音节（如 `s'chen`、`z'guo`）且无精确全拼候选时，简拼读法与模糊音读法都读完整条输入，不再把模糊整词一律后置到简拼之后，而是两类整词按词典词频同台降序排列（同权保持上游顺序）；`s'chen` 由「深沉…神尘」15 个简拼词压在「生成/俗称/声称/商城/速成…」之前，变为常用整词置顶（生成、速成、上层、三层、深层、声称、商城、俗称…）；完整全拼 `shen'chen` 仍保持深沉首选、模糊后置；见 `docs/AUDIT_v0.9.272.md` |
| v0.9.273 | 白天（浅色）透明磨砂键盘：与深色同一套玻璃结构——顶部 19dp 圆角（圆角外不再露方形模糊）+ 背后圆角裁剪真模糊 + 半透明白背板渐变 + 顶部白色三层柔边（左右两侧不画亮边）+ 半透明白键帽与 8% 黑细边 + 半透明工具栏圆钮/展开候选底；模糊不可用时浅底抬到 92% 兜底可读；修复 `s'chen` 同款混合输入见 v0.9.272；见 `docs/AUDIT_v0.9.273.md` |
| v0.9.274 | 玻璃面板再升级：键帽顶部镜面高光渐变（深浅色两套，静态烘焙零热路径开销、动作键/Shift 走缓存 shader）+ 低帧降级联动毛玻璃子窗口按档位收窄系统背景模糊半径（NORMAL 原值 / REDUCED 60% / OFF 35%，下限 12px）+ 玻璃层签名移除 glassOpacity 避免拖动透明度滑杆重烘焙整键盘 + 投影 BlurMaskFilter 复用；见 `docs/AUDIT_v0.9.274.md` |
| v0.9.275 | 白天（浅色）玻璃对比参考图修正：键帽白色由 68% 降到 55% 并收淡顶光（背景模糊色可透出键帽）、键帽/工具栏圆钮描边由 8% 黑灰线改为 40% 白玻璃高光边、键帽圆角 6dp→7.5dp 对齐参考图圆润度、浅色键投影收窄（1.6dp/4.3% 黑）消除键缝灰带、浅色工具栏圆钮加白高光边且投影减淡；见 `docs/AUDIT_v0.9.275.md` |
| v0.9.276 | 液态玻璃（Android 17 QPR2 原生 Backdrop AGSL 透镜）升级：修正 tint alpha 权重（0xFF→0x14，此前 `mix(...,tint.a)` 会把整个 backdrop 刷成不透明 #F5F7FF）、边缘折射带由固定 14px 改为按密度 10dp 传入、圆角按面板 19dp 传入（不再按视图短边 18% 估算）、新增边缘内侧细高光唇线、展开候选栏在 onSizeChanged 用最终尺寸重建 Backdrop 链；见 `docs/AUDIT_v0.9.276.md` |
| v0.9.277 | 液态玻璃（官方 API 优先：Android 17 QPR2 原生 Backdrop + AGSL）再升级：透镜前级模糊与面板模糊解耦（封顶 12dp 轻模糊，保留折射细节）、折射带宽度取 10dp 与短边 6% 较大值、折射剖面改为 band² 向内部二次衰减并新增凸透镜放大（采样点向中心收拢，边缘更强）、tint 按背景亮度自适应（混白 0.65×~1.45×，复用已采样 base 不增采样）；新增交互式玻璃高光（键盘键帽 / 候选格 / 工具圆钮按下时叠跟随触点的白色柔光，Canvas 叠加零 shader 重建、只在按下期间绘制）；见 `docs/AUDIT_v0.9.277.md` |
| v0.9.278 | 液态玻璃交互再升级（官方 RuntimeShader uniform 实时驱动）：展开候选栏交互高光从单格 Canvas 裁剪升级为整块玻璃表面 AGSL 连续受光——`LiquidGlassEffect.ChainHandle` 持有 RuntimeShader，`NativeBackdrop.setTouch()` 只更新 `touchPoint/touchStrength` uniform、不重建 RenderEffect；触点移动 ≥8dp 才节流更新并刷新；抬手 strength=0 清光斑；不支持 Backdrop 时仍回退 v0.9.277 Canvas 格子高光；见 `docs/AUDIT_v0.9.278.md` |
| v0.9.279 | 词库与拼音质量批次：双键物理误触有界救援（`qpmen`→我们，5–10 键非完整拼音、每位置 QWERTY 最近 2 邻键、最多 96 变体一次批量查词、最多补 2 条）、QWERTY 几何距离替换代价（330+120×d）、Seq2Seq 模型提示真正参与纠错融合（`exact_lookup` + 250 融合先验与编辑距离解码器竞争）、跨句上下文（上一句末 12 字拼接送入整句重排；候选池维持 16、重排候选维持 8，32/16 试跑会挤出近音兜底 Top40 已回退）、内置符号名混输（171 条英文/拼音名称，`zhengfu` 政府后补 ±）、词条领域/语体属性位表按上下文局部换位、同音组语料相对重估（仅下调有语料证据但弱于组内最强的词、零证据不降权，会改写 Top1 的 5 组整组跳过，更新 2,317 词）、下一词索引蒸馏扩充至 416,173 条、`H2IX` 2 音节键 O(1) 哈希直查段（+2 MiB 词库）、多音字候选审计；同机对比 v0.9.278 源码：`zh_typo_physical_v1` 470/592/613 持平、长句 41/52/53 持平、`zh_eval` 51/53/53 持平、现代词 113/117/118 持平，纠错 Top1 16/18、Top5 18/18、干净输入误改 0/79；新增质量能力以单测/回归与门禁覆盖（本轮全量评测未见退化也未见额外命中增益）；零新增依赖/权限，见 `docs/AUDIT_v0.9.279.md` |
| v0.9.271 | 深色透明键盘柔边只留顶部：`TopOnlyDrawable` 把三层柔边裁剪在面板上沿到顶部圆角与竖边相切处（高度=圆角半径），左右两侧与底部不再有亮边；背板填充、19dp 圆角与键帽样式不变；见 `docs/AUDIT_v0.9.271.md` |
| v0.9.270 | 深色透明键盘柔边：去掉深色玻璃面板 0.8dp 亮发丝描边（纯黑背景上会把 19dp 顶部圆角勾成生硬亮弧），改为三层同心、由外向内渐淡的柔边（`DARK_GLASS_RIM_OUTER/MID/INNER`，约 5.5%/3.1%/1.6% 白），保留半透明背板与 19dp 圆角；键帽圆角与细描边不变；见 `docs/AUDIT_v0.9.270.md` |
| v0.9.269 | 深色透明键盘圆角修正：面板顶部圆角 26dp→19dp（按参考截图弧线实测约 66–67px@3.5x 校准）；毛玻璃子窗口背景改为自定义 `BlurWindowBackground`（统一圆角 Outline，供系统 BackgroundBlurDrawable 按 `Outline.getRadius()` 裁剪模糊），并配合 decorView `clipToOutline`，让系统按圆角裁剪模糊区域，修复左上/右上圆角外仍露出方形模糊底色的问题；见 `docs/AUDIT_v0.9.269.md` |
| v0.9.268 | 深色模式透明磨砂键盘：背板改为 #0E0F11 半透明暗罩 + 背后 GlassBlurWindow 真模糊（透明度滑杆直接映射 0~255，模糊不可用时自动抬到 88% 可读兜底），顶部 26dp 圆角与 0.8dp 发丝线；键帽统一为 15% 白半透明玻璃 + 0.8dp 细描边，圆角 7.5dp，动作键保留 #5789DA 蓝；候选栏/工具栏圆钮/展开网格/逗号浮层/按键预览同步深色玻璃配色，白字白图标；深色不再退回实色底板；见 `docs/AUDIT_v0.9.268.md` |
| v0.9.267 | `ni'hao` 候选准确度：补全层噪声治理（仅作用于 COMPLETION 来源，不影响精确词/用户词）——5 字及以上补全短语剔除、机械重复与低俗字补全剔除、4 字以上前缀碎片剔除（保留「手机号/一个人」等三字自然词与量词重叠）；`ni'hao` 23 词→13 词，尾部标题/口号/低俗玩梗不再出现，唯一排序回归；新增单测与 `typing_quality_regression` 断言；见 `docs/AUDIT_v0.9.267.md` |
| v0.9.266 | 2/5/7/9 收尾：① APK 体积：`.qj/.safetensors` 与 `msime-bigram/trigram/rerank.bin` 保持未压缩直连 mmap（5 项），`msime-nextword.bin`/`msime-contextlm.bin`/`qwen14b-zh-hans.gram` 改回首次落盘（压缩省约 9.6 MB，APK 69.2 MB），`noCompress` 改精确文件名；Rust 映射登记改为 `RwLock` 可重登记并校验绝对路径/普通文件/越界与清单大小，新增 `apk_asset_map` 双用例（重登记替换、坏条目拒绝、本地文件优先）；② `ImeService` 1731→1198 行：拆出 `ImePrefsController`、`ImeInputSessionController`、`ImeInputViewController`、`ImeLifecycleController`；③ 仓库瘦身：大体积词典/模型、预编译 `.so` 与词库源数据不入 Git 历史，`.git` 97 MB→8.6 MB，`scripts/fetch-repo-assets.sh` 从 Release 资产校验恢复；见 `docs/AUDIT_v0.9.266.md` |
| v0.9.265 | 评估报告收尾：① P1-3 `DictInstaller` 只落盘可写 SQLite 主库与小清单，其余 `.qj/.bin/.gram/.safetensors` 设为 APK 未压缩（`noCompress`），按 `AssetManager.openFd` 生成 `apk_assets.tsv` 偏移表（name/apk/offset/length）；Rust 新增 `msime_engine::map_asset_or_file` 统一只读映射入口（文件在场优先整文件 mmap，缺席则 mmap APK 切片），`.qj`/NWX1/IDXM/ngram/octagram/safetensors/CLM1/rerank 加载器全部切换，`runtime_dict_content_id` 不再整读 22 MB `.qj`，代次准备跳过 APK 资产副本并清理旧解压副本；`isInstalledFast` 校验偏移表 + `openFd` 长度 + `.qj` 魔数，`verifyInstalled` 流式 SHA-256 校验 APK 资产；② P2-3 `ImeService` 继续拆分 `ImeAuxTextController`（`pushLetter`/`commitAuxiliaryText`/`applyEditorAction`），`ImeService` 1779→1731 行；vendor 清理内联测试模块（-1.8 MB）、examples 与 `Cargo.toml.orig`；③ P2-5 重写 Git 历史，仅保留当前版本大资产 blob、剔除历史退役 `.idx`/旧 `.qj`/旧 `.db.gz` 快照并 `gc --prune=now` 强推；见 `docs/AUDIT_v0.9.265.md` |
| v0.9.263 | 评估报告 P1-1：接入 Robolectric 4.18.1 平台矩阵测试（仅 `testImplementation`，不进入 APK；`testOptions.unitTests.isIncludeAndroidResources=true`），在 Android 8.0（API 26，minSdk）与 Android 14（API 34）两档 SDK 上覆盖 SharedPreferences 偏好边界、`TypedHistoryStore`/`LocalPredictor` 持久化重载、`ImeTextController` 真实 `BaseInputConnection` 上屏/选区回声/上下文/成对标点；新增 `PlatformMatrixRobolectricTest` 6 个矩阵用例，`verify-all.sh` 增加接入校验，仓库依赖源顺序改为直连 Maven Central 失败再回退 Google 镜像；见 `docs/AUDIT_v0.9.263.md` |
| v0.9.262 | 继续拆分 `ImeService`：① 按键方案子系统迁出到 `ImeSchemeController`——`onKey` 上下文收集（光标前后/偏好位/组字与联想态/会话代次）、`schemeKey` JNI 耗时计量与异常兜底、方案命令脚本顺序执行（组字/选首选/上屏/辅助文本/成对跨过/退格/替换/关闭预测）、`schemeReset/schemeCursorMoved/schemeExternalCommit` 全部收敛；② 交互子系统迁出到 `ImeActionController`——中英切换、动作键 `ActionKeyCommitPolicy` 计划执行与门控（`actionCommitPending/pendingActionToken`）、`onSelect/selectCandidate` 异步选词与在途/会话防重、本地联想词上屏全部收敛，服务保留同名属性/薄方法委托；`ImeService` 1960→1779 行；新增 `ImeSchemeDelegationSourceTest`/`ImeActionDelegationSourceTest`，同步更新 `LocalToolsIntegrationTest`/`EngineOrderingTest`/`LongPressCancelAndSJMappingTest`/`ImeIdleAssistDelegationSourceTest` 断言；见 `docs/AUDIT_v0.9.262.md` |
| v0.9.261 | 继续拆分 `ImeService`：文本编辑与上下文子系统迁出到 `ImeTextController`（Host 接口回连服务）——上屏提交（外部提交通知/选区回声预期/下一词学习/64 字符上下文裁剪/重排同步）、退格与上滑快删、成对标点自动补全与跨过、方案删除替换、光标前后文本读取、`LocalPredictor`/`TypedHistoryStore`/`lastCommittedToken` 懒加载与引擎同步全部收敛；纯 JVM 上下文逻辑抽到 `TextContextOps`（修正 `trimTail` 代理对边界判断为检查裁剪边界低位代理）并新增 `TextContextOpsTest`/`ImeTextDelegationSourceTest`；`ImeService` 2152→1960 行；见 `docs/AUDIT_v0.9.261.md` |
| v0.9.260 | 继续拆分 `ImeService`：引擎生命周期与执行器子系统整体迁出到 `ImeEngineController`（Host 接口回连服务）——有界单线程引擎队列 512、首帧后 + 500ms 兜底单飞启动、词典准备/重排模型补齐/代次硬链接去重、native 会话初始化与失败复位、冷启动 64 键暂存与满队列一次性提示/就绪回放、隐藏时学习库容量维护全部收敛；`ImeService` 2338→2153 行；新增 `ImeEngineDelegationSourceTest`，`AutocorrectToggleV09161Test` 断言更新；见 `docs/AUDIT_v0.9.260.md` |
| v0.9.259 | 继续拆分 `ImeService`：候选展示子系统整体迁出到 `ImePresentationController`（Host 接口回连服务）——按键异步解码 `pushSnapshotAsync` 与展示代次、native 快照解码/去重摘要/本地联想合并 `applySnapshot`、长句句模型 20ms 空闲轮询、联想异步就绪 32/96/240ms 三次回填、候选栏刷新与组字态/当前拼音/显示映射全部收敛；`ImeService` 2579→2339 行，保留同名薄委托保持调用点稳定；新增 `ImePresentationDelegationSourceTest`，同步更新 `CandidateCap40ProtocolTest`/`EngineOrderingTest`/`LongPressCancelAndSJMappingTest`/`PredictionRefillSourceTest` 断言到新控制器；见 `docs/AUDIT_v0.9.259.md` |
| v0.9.258 | 继续拆分 `ImeService`：外观与窗口避让子系统整体迁出到 `ImeAppearanceController`（Host 接口回连服务）——深浅色 `darkTheme/glassEnabled`、面板背景与换肤、`GlassBlurWindow` 毛玻璃子窗口（定位/降级/隐藏释放）、`InsetsRefreshGate` 与底部导航栏避让、设置页外观广播注册/注销全部收敛；`ImeService` 3022→2580 行；新增 `ImeAppearanceDelegationSourceTest`，`Ios27KeyboardPaletteTest`/`LifecycleCleanupSourceTest` 断言同步到新控制器；见 `docs/AUDIT_v0.9.258.md` |
| v0.9.257 | 继续拆分 `ImeService`：拼音纠错子系统整体迁出到 `ImeCorrectionController`（Host 接口回连服务）——包含纠错词缓存（preedit → words）与 native 同步、TFLite Seq2Seq 提示的后台预计算与 64 条 LRU 缓存（值为 null 也缓存，避免重复调度；在途上限沿用引擎模型队列容量，满载跳过不阻塞按键）、引擎线程异步纠错探测及主线程代次/preedit 校验后回填候选与刷新；`ImeService` 3022→2916 行；`ModelHintCache` 独立可单测并新增 `ImeCorrectionDelegationSourceTest`，`AutocorrectToggleV09161Test` 断言迁到控制器门控；见 `docs/AUDIT_v0.9.257.md` |
| v0.9.256 | 继续拆分 `ImeService`：① 空闲态本地助手（邮箱后缀/算式结果）整体迁出到 `ImeIdleAssistController`（Host 接口回连服务，保留只读光标前 ≤64 字符、不写盘/不联网、密码框不触发及点击拦截语义），`ImeService` 3054→3022 行；② 清理无消费者的触点偏移双端队列 `recentTouchDx/Dy` 及逐键 `onKeyTouchListener` 回调，减少键盘热路径无谓写入；③ 修正 `ImeService` 注释中引擎队列容量 256→512 的过期描述；新增 `ImeIdleAssistDelegationSourceTest`；见 `docs/AUDIT_v0.9.256.md` |
| v0.9.255 | 评估报告架构遗留项继续推进：① P2-3 拆分 `ImeService`：剪贴板历史/采集/落盘/覆盖面板/系统监听整体迁出到 `ImeClipboardController`（Host 接口回连服务），`ImeService` 只保留薄委托，3262→3108 行，隐私边界（默认关闭、仅可见且非敏感框采集、隐藏/离开/销毁即注销监听）不变；② P3-1 多 ABI：新增 `armeabi-v7a`（6,297,564 B）与 `x86_64`（9,711,856 B）预编译 `libmilanime.so`，与 `arm64-v8a`（8,614,064 B）一并打包，`build-rust.sh` 逐 ABI 构建并写源码指纹，`verify-rust-lib.sh/.py`、`check_dependency_provenance.py` 校验全部三份库，`check-privacy.sh` 改为白名单校验且强制包含 `arm64-v8a`；见 `docs/AUDIT_v0.9.255.md` |
| v0.9.254 | 评估报告遗留项深化：① `EngineExecutor` 去掉队列满时 200ms 阻塞等待，改为有界队列（512）立即拒绝并计数 `rejectedCount()`，主线程不再被反压阻塞，保留严格 FIFO/同线程嵌套执行；② 新增 `GenerationLinker`，启动准备代次后把 `dictionary/<content_id>` 中 `msime-pinyin.qj`/`msime-nextword.bin`/`msime-bigram.bin`/`msime-trigram.bin`（45,441,101 B）替换为指向 `filesDir/dict` 的硬链接，已有安装下次启动自动回收约 45.4MB 重复存储，硬链接不可用时保留副本；③ `DictInstaller.replaceAtomically` 降级路径由「先删目标」改为 `.bak` 备份交换并失败回滚，消除无恢复窗口；④ `res/xml/method.xml` 与 `xml-v30/method.xml` 开启 `supportsSwitchingToNextInputMethod=true`；⑤ 设置页跟随系统深浅色（`SettingsPalette` + `values-night` 主题/颜色资源），修正兜底错误页仍外露异常 message/堆栈；⑥ 新增 `NativeBridge.diagnosticStats()`（29 个 JNI 导出），诊断 ZIP 增加 `native-stats.txt`，输出快照/句模型缓存命中与丢弃、`usage_write_dropped`、热路径与 vendor 阶段耗时；见 `docs/AUDIT_v0.9.254.md` |
| v0.9.253 | 评估报告修复专项：① 剪贴板历史默认关闭、新增设置开关，仅键盘可见且非密码/纯数字/敏感框时采集，注销后台监听、`onFinishInput` 复位敏感态，过滤 4~8 位纯数字验证码；② 新增 `.gitattributes` 全仓 LF 与 Windows 友好 `verify-rust-lib.py`，`generate_dict_manifest.py --check` 改原始字节比对；③ 主线程 scheme JNI 补 session token 校验与 `schemeJni` 耗时指标并同步文档；④ CI 显式安装 NDK、移除 Gradle 3 次静默重试、接入性能/评测/纠错门禁；⑤ 学习库 prune 门禁修正、`ClipboardStore.save` 返回成功且仅成功后递增代次、诊断异常摘要彻底脱敏、设置页/兜底界面不再外露堆栈；⑥ 文档事实与许可口径补齐 115 crate SBOM，新增 `check_docs_consistency.py` 门禁；见 `docs/AUDIT_v0.9.253.md` |
| v0.9.252 | 根治输入热路径惰性构建派生索引：`.qj` 新增离线只读段 `JPIX`（简拼排序键下标）/`NSIX`（去空格归一排序键下标）/`HANS`（单字码点表），词库升到 2.4.38；运行时 mmap 零拷贝二分，旧资产缺失段保留惰性回退。冷启动 `contains_single_char` 37.4ms→0.03–0.09ms、纠错 `decode` 465.5ms→26.6–29.3ms（去掉首次 34.6 万键全量排序）、`jp_exact` 0.5–0.7ms；1,643 个简拼码与 8 个纠错输入新旧结果逐项一致；见 `docs/AUDIT_v0.9.252.md` |
| v0.9.245 | 质量专项：长句候选池 6→16、领域词扩充与同音校准（词典 2.4.37，415,077→415,126）、联想搭配 +204 条、纠错加入高频词两处编辑召回并按对数域 ln3 门槛保护一处编辑修复；长句 Top1 60.9%→65.6%、Top8 78.1%，纠错 Top1 11/18→14/18、Top5 18/18，联想候选 +17.6% |
| v0.9.244 | 性能收尾：漏元音路径搜索改为静态前缀/漏元音匹配表（每节点一次哈希查找，替代线性扫 400 音节）、稀疏路径走 `.qj` 逐个完整键二分（不再回退 SQLite）。`zh_typo_physical_v1` 800 例延迟 p50 3.1ms / p95 10.2ms / p99 16.8ms（进入单帧）/ max 29.3ms；典型 5 字母简拼模糊查询 `shi'y'l'n'g` 25.7ms → 0.2ms（>100x）；所有评测集命中率持平 |
| v0.9.241 | 拼音/词库第五批：漏中间元音与整词漏元音恢复（`niho` → 你好、`zhnggu` → 中国、`shanghi` → 上海、`zhng` → 中、`shng` → 上、`chng` → 成）：新增仅漏元音的 1~2 字符子序列匹配与 1~4 段整词路径回溯（要求至少一段真实漏元音），首位仍是原文照读全拼时不抢位；`zh_incomplete_final_v1.tsv` 扩至 61 例 Top1 50/61、Top5/Top8 61/61（100%）；`zh_typo_physical_v1` 398/579/613（+20/+19/+17），其余评测集与 2.4.36 词库全部持平；修复 `sh` 与 `zengzong` 精确首位回归并补回归测试；无新增权限/依赖 |
| v0.9.240 | 拼音/词库第四批：多音节未打完韵母补齐整词（`zhon'gu` / `zhongu` / `zhonguo` → 中国）：从原始键入串还原每段未完成音节前缀，枚举完整音节组合精确查词并按词频前置，解决 `中古/终古` 等同音节短词挡住 `中国`；`zh_incomplete_final_v1.tsv` 扩至 54 例 Top1 43/54、Top5/Top8 54/54（100%）；所有既有评测集与 2.4.36 词库不回退；新增多音节未打完韵母回归；无新增权限/依赖 |
| v0.9.239 | 拼音/词库第三批：单音节未打完韵母输入（如 `chon`）中，本键前缀直接补全（canonical 以键入串开头）稳定先于模糊展开候选，`chon` 的「冲/重/充」进前三，`zh_incomplete_final_v1.tsv` Top5 50→51（100%）；`modern_common_v10.tsv` 新增 通义千问/胖东来/新型工业化，`modern_domain_calibration_v10.tsv` 抬升 数智化/干饭/风电，`DICT_VERSION` 2.4.36（415,074→415,077，同键 Top1 调整 2 处）；`zh_modern_terms_v1.tsv` Top1 110→112、Top8 118/118；新增 `rust/tests/modern_context_v10.rs`、`tools/test_modern_context_v10.py` 与单音节前缀回归；无新增权限/依赖 |
| v0.9.238 | 拼音/词库第二批：修复未打完韵母被精确同音词/整词模糊替换压到首屏外的问题（完整消费的多音节输入始终查询末音节前缀补全，首位仍保留读音完全一致的最重同音词，其余按词频竞争；`ni'ha→你好` 压过整词模糊替换与替补整句）；新增 `eval/zh_incomplete_final_v1.tsv`（51 例 Top8 51/51）与 `eval/zh_modern_terms_v1.tsv`（118 例 Top8 118/118）；`modern_common_v9.tsv` 补入 团播/深度求索/前置仓/基因编辑/山姆/智谱，`DICT_VERSION` 2.4.35（415,071→415,074）；新增 `rust/tests/incomplete_final_completion.rs` 与 `tools/test_modern_context_v9.py`；无新增权限/依赖 |
| v0.9.237 | 拼音/词库第一批：新增 `surname_place_calibration_v1.tsv` 精确落位机制（`exact-*` 来源不参与 wordfreq 求值），补充多音姓氏单字读音、复姓/称呼与易错地名；`polyphone_overrides.tsv` 增补词级读音；`DICT_VERSION` 2.4.34（415,040→415,071，新增 32 / 删除 1 个错误旧键，同键 Top1 变更 9、高权重首选改写 1（`zeng` 增→曾））；新增 `eval/zh_surname_place_v1.tsv`（Top8 23/23）与 Python 词库回归测试；无新增权限/依赖 |
| v0.9.236 | 按键按下不再叠灰色按压底色，只保留 140ms 短涟漪；同步更新 `KeyPressAnimationPolicy` 与单测；`DICT_VERSION` 仍 2.4.33，无新增权限/依赖 |
| v0.9.235 | 修复 CI 门禁：三个无返回值输入方案 JNI 入口（`schemeReset`/`schemeExternalCommit`/`schemeCursorMoved`）统一走 `EnvUnowned.with_env(...).resolve::<ThrowRuntimeExAndDefault>()`，JNI 依赖来源校验 28/28 通过；纯壳层对齐，无功能/词库/权限/依赖变化 |
| v0.9.234 | 引擎方案化、宿主薄壳化：新增 Rust `scheme.rs` 输入方案状态机（`schemeKey/schemeReset/schemeExternalCommit/schemeCursorMoved` JNI），全拼按键路由/标点映射/空格转换/重复标点/成对补全跨过/双击空格从 Kotlin 迁入 Rust（16 项 Rust 单测），Kotlin 只执行返回命令；移除本地工具面板、工具栏工具按钮、日期/拆字 JNI/文本编辑，恢复三按钮工具栏；修复 `ClipboardPanel` `searchKeyButtons` 在 `init` 后初始化导致的剪贴板打不开 NPE；新增 JUnit 源码回归；`DICT_VERSION` 仍 2.4.33，无新增权限/依赖 |
| v0.9.233 | 对照水杉 0.11.0 深挖触控/无障碍/词格与重排（`docs/RESEARCH_MSIME_TOUCH_ENGINE_2026-12-29.md`、`docs/AUDIT_v0.9.233.md`）：所有键按下即时按压底色 + 140ms 短涟漪脏区动画（可关，跟随系统动画缩放）；字母键上滑 14dp 输入键顶符号/数字（组字中禁用，预览同步）；逗号长按常用标点浮层（右滑选择、默认句号）；补全空格/退格/逗号/字母 TalkBack 手势描述；新增 Rust 回归锁定词格整句、bigram/trigram、octagram `.gram`、safetensors 神经重排与粗口后备表资产；`DICT_VERSION` 仍 2.4.33，无新增权限/依赖 |
| v0.9.232 | 按《水杉输入法全模块对比》只做全拼、其余可做项首批落地（`docs/RESEARCH_MSIME_FULL_MODULES_2026-12-28.md`、`docs/AUDIT_v0.9.232.md`）：本地工具面板（日期/时间/星期、拆字 JNI `queryChaizi`、4×4 文本编辑）+ 工具栏第 4 按钮；邮箱后缀与算式结果空闲候选；退格三段加速 + 上滑快删；剪贴板 100 条 / 单条 10k 字上限 / 内置小键盘搜索 / 空态隐私说明；设置页折叠说明、关键词定位、关于与开源许可、诊断 ZIP 导出；直角引号样式；`DICT_VERSION` 仍为 2.4.33，零新增权限 |
| v0.9.231 | 学习水杉输入法 0.11.0 全面落地（`docs/RESEARCH_MSIME_0.11.0.md`、`docs/AUDIT_v0.9.231.md`）：P0 智能标点上下文默认开启 + 2 秒重复标点转中文；P0 模糊整词不被纠错候选后置（完整合法拼音下 `CORRECTION` 不再算强候选，`xinqiyi/xinqisi/xinqiliu` 首选，`sahng→上` 等错拼保持纠错强候选），新增 `eval/zh_msime_0_11_regressions.tsv` 回归集；`usage_store` 增 `use_count DESC, updated_at DESC` 部分索引并自动迁移旧库；`SpaceConvertPolicy` 补齐顿号/直角引号；中文空闲双击空格补句号（默认关，英文始终开）；成对标点自动闭合与跨过（默认关灰度）；`DICT_VERSION` 仍为 2.4.33 |
| v0.9.230 | 学习水杉输入法 0.11.0 的「空格转换」：新增 `SpaceConvertPolicy.kt`（纯 Kotlin 策略 + JVM 单测）、`Prefs.KEY_SPACE_CONVERT`（默认关闭）与设置页「标点」开关；`ImeService` 在标点上屏后 arm、空格时校验会话/模式/光标前真实字符并改写为 ASCII（`，。！？；：` 补一个空格，括号/引号/书名号不补），其他按键/上屏、切换输入框、真实光标移动清除快照，删除旧标点后修正选区回声与上下文历史；行为对齐上游 0.11.0，无词库变更（DICT_VERSION 2.4.33）；`docs/AUDIT_v0.9.230.md` |
| v0.9.229 | 取消 f/h 模糊音：`engine_policy.rs` 默认模糊音位掩码移除 `F_H`（11 组→10 组，保留 zh/z、ch/c、sh/s、r/l、前后鼻音、uan/uang、un/ong），宿主纠错 `FUZZY_SINGLE` 同步移除 f/h（仅保留 r/l）；`fang` 不再召回 `航/行`；设置页文案、README 与回归测试同步；无词库变更（DICT_VERSION 2.4.33）；`docs/AUDIT_v0.9.229.md` |
| v0.9.228 | 取消 n/l 模糊音：`engine_policy.rs` 默认模糊音位掩码移除 `N_L`（12 组→11 组，保留 zh/z、ch/c、sh/s、f/h、r/l、前后鼻音、uan/uang、un/ong），宿主纠错 `FUZZY_SINGLE` 同步移除 n/l；`ne` 不再召回 `了`、`ni` 不再召回 `里/理`；设置页文案、README 与回归测试同步；无词库变更（DICT_VERSION 2.4.33）；`docs/AUDIT_v0.9.228.md` |
| v0.9.227 | 混合末声母候选修复：`deng'ji'l` 只给「登记了」、`deng'ji'le` 中「等急了」排第三；① `engine.rs` 的混合末声母 raw 50 权重门槛仅对二字节词生效，三字及以上同键整词按配额保留；② `daily_common_v3.tsv` 补入「等急了」提升口语权重，`deng'ji'le` 首选「等急了」、`deng'ji'l` 前三为 等急了/登记了/登机了；DATA_VERSION 2.4.33（词条数 415,040 不变，1 条提权、1 处 Top1 变更）；`docs/AUDIT_v0.9.227.md` |
| v0.9.226 | 常用词与口语词扩展：新增 167 条（124 条聊天口语 + 43 条常用生活/数码/出行词），包括 咋搞的/最近咋样/不要闹了/打视频/转文字/去冰/热点名称 等；回归测试 `common_spoken_phrases_are_direct_top1_candidates` 补充覆盖；移除会抢占「写个」的「谢咯」；DATA_VERSION 2.4.32（414,873→415,042，新增 167、删除 0、既有权重零变化，Top1 变化 5 处）；`docs/AUDIT_v0.9.226.md` |
| v0.9.225 | 补回「嗯嗯 / 嗯呢 / 嗯呐」3 条语气口语：`build_clean_lexicon.py` 的逐字读音校验接受 `polyphone_overrides.tsv` 词级审定读音，`嗯` 按 413 音节表的 `en` 输入（`en'en`→嗯嗯、`en'ne`→嗯呢、`en'na`→嗯呐）；DATA_VERSION 2.4.31（414,870→414,873，Top1 零变化）；回归测试并入 `common_spoken_phrases_are_direct_top1_candidates`；`docs/AUDIT_v0.9.225.md` |
| v0.9.224 | 词库口语扩展：在 `daily_common_v3.tsv` 补入 121 条高频聊天口语短语（在吗/你咋啦/没事呀/好好好/谢谢谢谢/晚点见/我在呢 等），修复原词库缺少常用口语的问题；新增回归 `lexicon_lookup_regression::common_spoken_phrases_are_direct_top1_candidates`；DATA_VERSION 2.4.30（414,749→414,870，删除 0、既有权重零变化，Top1 变化 6 处、高权重 3 处）；`docs/AUDIT_v0.9.224.md` |
| v0.9.223 | 词库日常口语补词：新增「你人呢 / 我人呢 / 他们呢 / 她们呢」，修复混合缩写 `ni'r'n` 首选落入模糊音节候选、打不出「你人呢」的问题；`ni'ren'ne` 全拼同样首选「你人呢」；回归测试 `abbrev_phrase_regression::colloquial_three_char_pronoun_phrase_is_composable`；DATA_VERSION 2.4.29（414,745→414,749，既有词条零变化）；`docs/AUDIT_v0.9.223.md` |
| v0.9.222 | 取消 WFQ1 维基词频先验：`msime-contextlm.bin` 剥离 WFQ1 尾段，只保留纯 CLM1 字符 bigram（2,069,664→921,440 B）；`context_reranker` 删除 `word_alpha`/`DEFAULT_WORD_ALPHA`/`MILANIME_CONTEXT_WORD_ALPHA`，`context_charlm` 删除 `word_log_prob` 并拒绝旧 WFQ1 尾段；`build_context_charlm.py` 不再依赖 jieba/词库词频统计；DATA_VERSION 2.4.28，词条零变化；`docs/AUDIT_v0.9.222.md` |
| v0.9.221 | 单音节模糊保护：精确单字词频高于模糊候选一个数量级以内时保留精确首选，修复「你自己 + ne」首选「了」应为「呢」（`si → 是` 等低置信精确仍允许高频模糊接管）；`host_policy::prefer_exact_single_over_fuzzy` 与回归测试见 `docs/AUDIT_v0.9.221.md` |
| v0.9.220 | 上下文重排修复：二级 charLM 仅允许含语料直接观察到字符 bigram 的候选提首，禁止 WFQ1 维基词频先验在无观察到搭配时改写词库顺序（修复「你自己 + ma」把低频「马」提到高频「吗」前）；`run-eval.sh` 5 个 example 改用无英文库初始化入口；`docs/AUDIT_v0.9.220.md` |
| v0.9.219 | ① 零主线程 JNI：删除 `NativeBridge.cuoyinHint` 与 `source_digits`，错音提示随快照第 4 槽返回，JNI 快照去掉 `sources` 字段；② 彻底去掉 `msime-english.db` 与 SCOWL 许可文本资产及引擎强制初始化依赖（vendor 增加可选英文库路径 `prepare_runtime_paths_without_english` / `replay_without_english` / `reset_learned_data_without_english`，`DictInstaller` 升级清理旧文件）；③ Qwen 管线 stage lock 移入工作目录并显式 `--root`；`update_upstream_lexicon.py --check-only` 有更新返回 2；④ 删除 6 个遗留脚本（`merge-common-lexicon.py`、`merge-rime-ice.py`、`build-english-tail-index.py`、`audit-dict-coverage.py`、`gen_english_common.py`、`build_english_shell_db.py`）；⑤ 压缩历史日志与旧审计文档为归档指针；⑥ DATA_VERSION 2.4.27（仅 bump 触发重装/清理），词条 414,745 不变。验证与产物见 `docs/AUDIT_v0.9.219.md` |
| v0.9.218 | 全仓库工程审计与清理（versionCode 259）：删除个人短语表/退役 JNI、主线程外移 native 调用、脚本去硬编码路径、文档同步；见 `docs/AUDIT_v0.9.218.md` |
| v0.9.217 | 白霜热词接入 Qwen 多源共识（2.4.26，414,745 条）；基线内嵌 `hotword_qwen_signals`；详见 `docs/AUDIT_ARCHIVE_v0.9.209-217.md` |
| v0.9.216 | 白霜热词/Qwen 校准纳入构建、词库回归门禁、宿主策略归拢（2.4.25） |
| v0.9.215 | 词库发布单一真源 + 上游自动升级（2.4.24） |
| v0.9.214 | 刷新白霜与 Qwen 词库（2.4.23） |
| v0.9.213 | 恢复最早 debug 发布证书（`e99ca024…cc3ba7`），可覆盖安装 v0.9.209 及更早版本 |
| v0.9.209–v0.9.212 | 全仓库审计修复、迁移水杉 vendor 引擎、数字键盘发送键修复与一次已撤回的签名更换；详见 `docs/AUDIT_ARCHIVE_v0.9.209-217.md` |

更早版本（v0.9.40–v0.9.208）的逐版本说明已压缩归档，完整内容请查 `git log` 与对应 tag。

## 设计约束

- 无 INTERNET / 网络状态权限，无遥测、云联想、账号体系。
- 偏好直接保存在本机 SharedPreferences；学习数据可在设置页一键重置（清空学习目录与本地词对缓存）。
- 候选栏固定高度、字号全行统一 19sp、行间距固定 19dp、不压缩字形；展开候选最多 40 个、首行复用折叠行位置、下方按实际宽度排布且下方可滚动。
- 无震动、无按键音、无系统彩色 emoji；不做繁体转换。
- 字母页仅 26 键全拼（无九键拼音、无滑行、无语音；另有纯数字九宫格页与符号页）；`msime-english.db` 已移除，英文模式仅直输。
- 已知限制：真机 TalkBack 完整走查与 Android 17 QPR2 展开候选视觉验收仍待真机完成；首次词典解压期间的按键会排队回放（最多 64 个）。
