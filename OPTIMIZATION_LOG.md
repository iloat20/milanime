# OPTIMIZATION_LOG

> **历史归档说明（v0.9.218 标注）**：本文记录的是当时版本（v0.9.x 开发期）的实测与设计状态，其中提到的 ONNX Runtime、英文校对/英文滑行、`pushSequenceSnapshot`、个人短语表等均已在后续版本移除或替换；当前性能门禁请以 `scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh` 与最新 `README.md` 为准。

## 基线 2026-12-18 00:20 CST
- 命令：`./gradlew :app:assembleDebug` / `:app:testDebugUnitTest` / `:app:lintDebug`
- assembleDebug：SUCCESS，1m23s，APK 63,968,618 B
- testDebugUnitTest：SUCCESS 但 NO-SOURCE
- lintDebug：FAILED，11 errors + 41 warnings（11 errors 均为 NewApi，位于 GlassBlurWindow.kt）
- TODO/FIXME：0；adb：不可用
- 结论：建立基线，进入 R1 修复 lint 严重错误。

## R1 2026-12-18 约 00:23–00:25 CST — 修复 lint NewApi 严重错误
- 问题：lintDebug 失败，11 个 NewApi error 全在 GlassBlurWindow.kt（API 28/30/31 调用直接暴露给 minSdk 26）。
- 假设：加 Build.VERSION.SDK_INT 守卫后 lint errors 11→0，API 31+ 毛玻璃行为不变，低版本安全回退透明玻璃。
- 改动：GlassBlurWindow.kt 仅加版本守卫（ensureAvailability/unregisterAvailability/setDecorFitsSystemWindows/layoutInDisplayCutoutMode/setFitInsetsTypes/setBackgroundBlurRadius），+28/-11。
- 验证：`./gradlew :app:lintDebug --console=plain --no-daemon` → BUILD SUCCESSFUL；errors 0，warnings 41。
- 指标：lint errors 11 → 0；lint warnings 41 → 41；未新增依赖/权限。
- 结论：保留。风险：低（API 31+ 原路径不变，低版本此前会潜在崩溃）。
## R2 2026-12-18 约 00:25–00:27 CST — 日志脱敏（禁止记录按键/上屏/剪贴板内容）
- 问题：ImeService 的 logv/Log.w 在按键入队、上屏、剪贴板上屏、未知按键处拼接用户输入原文；虽然 VERBOSE=false 当前不输出，但源码仍存在记录用户输入内容的隐私风险。
- 假设：改为仅记录长度/字符数，不改变任何输入逻辑；验证 assembleDebug 成功且 grep 不再有内容拼接日志。
- 改动：ImeService.kt 6 处日志脱敏（key→length、上屏 text→chars、剪贴板→chars、未知按键→长度），+6/-6。
- 验证：`./gradlew :app:assembleDebug` → BUILD SUCCESSFUL（1m2s）；下一步 verify-all 静态隐私门禁。
- 指标：源码中用户内容日志点 4 → 0；lint errors 保持 0。
- 结论：保留。风险：极低（仅日志格式）。
## R3 2026-12-18 约 00:27–00:29 CST — LocalPredictor 预热与版本未变跳过重复解析
- 问题：onStartInput 每次切输入框都调用 localPredictor.reload()，首次会触发懒加载构造 + 再次 reload（重复解析最多 600 条词对，主线程 SharedPreferences 读取）；每次切框都会清空并重新 split 全部词对。预热仅覆盖神经校对/滑行解码，未覆盖本地联想。
- 假设：把 LocalPredictor 首次构造加入 initWorker 预热；onStartInput 仅在已初始化时 reload；reload 在 hidden_words_ver 未变时只清缓存直接返回。预期切框时词对解析次数 600 条/次 → 0，首次主线程解析 2 次 → 0（后台预热 1 次）。
- 改动：LocalPredictor.kt +2（版本相同早退）；ImeService.kt +9/-1（initWorker 预热 localPredictor，onStartInput 条件 reload）。共 +11/-1。
- 验证：`./gradlew :app:assembleDebug` → BUILD SUCCESSFUL（1m1s）；`scripts/verify-all.sh` 全 OK，JVM selftest 96 checks passed，Rust 4 passed。
- 指标：输入框切换时重复解析词对 600 条 → 0；assembleDebug 成功；selftest 96/96；lint errors 0（未回归）。
- 结论：保留。风险：低（学习版本变化仍走完整重载；后台预热与主线程共用 Lazy 锁，仅首次可能等待数毫秒）。
## R4 2026-12-18 约 00:29–00:32 CST — 剪贴板历史 JSON 加载异步化
- 问题：ImeService.onCreate 在主线程调用 ClipboardStore.load(this) 读取并 JSON 解析 SharedPreferences 中的剪贴板历史；首次创建服务时阻塞主线程。
- 假设：将 load 移到 initWorker，主线程只接收结果并刷新面板；加载完成前跳过 captureClipboard，避免空列表先保存覆盖旧历史；用 generation 判断加载期间是否被设置页清空。
- 改动：ImeService.kt 新增 clipLoaded；onCreate 异步 load + 主线程回填；captureClipboard 增加 !clipLoaded 守卫。+15/-3。
- 验证：`./gradlew :app:assembleDebug :app:lintDebug` → BUILD SUCCESSFUL（1m54s）；lint errors 0，warnings 41。
- 指标：onCreate 主线程 JSON/SharedPreferences 读取 1 处 → 0；剪贴板历史保留逻辑不变；lint 无新增。
- 结论：保留。风险：低（若加载完成前打开面板，加载完成后自动 refresh；用户旧历史不会被空列表覆盖）。
## R5 2026-12-18 约 00:32–00:35 CST — 移除 NeuralProofreader 静态单例的 Context 字段
- 问题：lint StaticFieldLeak 警告：companion 静态持有 NeuralProofreader 实例，而实例带 private val context 字段，存在 Context 泄漏风险。
- 假设：构造参数只用于初始化 wordsByLen，不保存为字段；静态单例不再持有任何 Context 引用，同时词表加载行为不变。
- 改动：NeuralProofreader.kt：构造参数去掉 val，loadWords(context) 改用 applicationContext。+3/-3。
- 验证：`./gradlew :app:assembleDebug :app:lintDebug` → BUILD SUCCESSFUL（1m47s）；lint errors 0，warnings 41 → 40；StaticFieldLeak 消失。
- 指标：lint warnings 41 → 40；StaticFieldLeak 1 → 0；assembleDebug 成功。
- 结论：保留。风险：极低（loadWords 只使用 applicationContext，且原 get() 已传 applicationContext）。
## R6 2026-12-18 约 00:35–00:39 CST — 自定义 View 补齐 performClick 可访问性处理
- 问题：lint ClickableViewAccessibility 2 处警告：CandidateBar / KeyboardView 重写 onTouchEvent 但未实现并在点击时调用 performClick。
- 假设：补充 performClick 覆盖，并在候选栏正常抬起、键盘 ACTION_UP 时调用，不改变按键/候选选择逻辑，同时满足无障碍点击事件语义。
- 改动：CandidateBar.kt、KeyboardView.kt 各加 performClick 覆盖与 ACTION_UP 调用；+14/-2。
- 验证：`./gradlew :app:lintDebug` → BUILD SUCCESSFUL；errors 0，warnings 40 → 38；ClickableViewAccessibility 消失。
- 指标：lint warnings 40 → 38；ClickableViewAccessibility 2 → 0；lint errors 0。
- 结论：保留。风险：低（performClick 只发标准点击/无障碍事件，无 OnClickListener，不改变输入逻辑；真机 TalkBack 未验证，已列 BLOCKED）。
## R7 2026-12-18 约 00:39–00:43 CST — 补齐 Android 8–11 备份排除规则
- 问题：lint DataExtractionRules 警告；Manifest 仅配置 API 31+ 的 dataExtractionRules（虽然 allowBackup=false，仍缺少 API 26–30 的 fullBackupContent 声明），存在旧系统备份规则不明确的隐私风险。
- 假设：新增 res/xml/backup_rules.xml 排除 root/file/database/sharedpref/external，并在 Manifest 声明 fullBackupContent，与 dataExtractionRules 语义一致，不改变运行时行为。
- 改动：新增 backup_rules.xml（6 行）；AndroidManifest.xml 增加 fullBackupContent 属性。首次误写 cache domain 触发 FullBackupContent lint error 后已修正为合法 domain。
- 验证：`./gradlew :app:lintDebug` → BUILD SUCCESSFUL；errors 0，warnings 38 → 37，DataExtractionRules/FullBackupContent 警告消失。
- 指标：lint warnings 38 → 37；隐私备份排除覆盖 API 26–37。
- 结论：保留。风险：极低（allowBackup=false 不变，仅补齐旧系统排除声明）。
## R8 2026-12-18 约 00:43–00:45 CST — 设置页 4 处硬编码文案资源化
- 问题：lint SetTextI18n 4 处警告（滑块标签拼接、神经重排开关文案、个人词库词条行拼接）。
- 假设：把格式串/文案迁到 strings.xml（settings_slider_label / settings_neural_rerank / settings_phrase_line），用 getString 占位符输出，文案与数值完全不变，消除硬编码并便于多语言。
- 改动：strings.xml +3 条；SettingsActivity.kt 4 处改用 getString 占位符；+19/-5。
- 验证：`./gradlew :app:lintDebug` → BUILD SUCCESSFUL；errors 0，warnings 37 → 33，SetTextI18n 4 → 0。
- 指标：lint warnings 37 → 33（累计 41 → 33）；assembleDebug 待 R9 最终复验。
- 结论：保留。风险：极低（仅文案资源化，格式参数不变）。
## R9 2026-12-18 约 00:45–00:48 CST — 修复 layoutInDisplayCutoutMode 常量 API 守卫
- 问题：lint InlinedApi 2 警告：LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS 常量要求 API 30，但守卫只判断到 API 28。
- 假设：将守卫提升到 Build.VERSION_CODES.R（API 30），API 28–29 不设置该常量，API 30+ 行为不变；消除 InlinedApi 警告和潜在旧系统兼容问题。
- 改动：GlassBlurWindow.kt 1 行守卫 P → R。
- 验证：`./gradlew :app:lintDebug` → BUILD SUCCESSFUL；errors 0，warnings 33 → 31（InlinedApi 2 → 0）。
- 结论：保留。风险：极低（仅影响 API 28–29 的子窗口刘海模式；键盘为底部输入法窗口）。
- 注：R9 之前已执行过 assembleRelease/check-privacy/selftest/debug 基线验证；R9 后重新执行最终验证。

## Checkpoint 2026-12-18 约 00:48 CST（开始后约 30 分钟）
- 已完成 R1–R9，全部保留，无回滚提交；lint errors 11 → 0，warnings 41 → 31。
- assembleDebug/release 成功，privacy 9/9，selftest 96/96，Rust 4/4，TODO 0。
- 高优先级项（lint 严重问题、日志脱敏、主线程 IO、内存静态泄漏警告）已完成且指标达标；无 adb/设备导致 connected/真机冒烟 BLOCKED，进入收尾并生成 MORNING_REPORT.md。

## R10 2026-12-18 约 00:49–00:55 CST — 最终验证与收尾
- `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease --console=plain --no-daemon` → BUILD SUCCESSFUL（2m34s；testDebugUnitTest NO-SOURCE）。
- check-privacy.sh 9/9；run-selftest.sh 96/96；verify-all.sh 全 OK；TODO 0。
- 最终大小：debug 64,141,305 B；release 53,559,435 B。
- 停止条件：高优先级优化项完成且指标达标；设备测试/冒烟按 BLOCKED 记录。
- 生成 MORNING_REPORT.md。

## R11 2026-12-18 08:38 CST — 离线语音在离开输入框/隐藏键盘时取消并延后销毁识别器
- 来源：只读审计问题 3、18（高/低）。
- 问题：onFinishInput/onWindowHidden 未取消离线语音，键盘隐藏后 SpeechRecognizer 可能继续持有录音与监听器；识别回调栈内同步 stop/cancel/destroy 存在重入风险。
- 改动：ImeService.kt onFinishInput/onWindowHidden 各增加 offlineVoice?.cancel()（+2）；OfflineVoiceInput.kt onError/onResults 改为 mainHandler.post { cancel() }（+8/-2）。
- 验证：`./gradlew :app:assembleDebug` → BUILD SUCCESSFUL（1m20s）；verify-all 全 OK，selftest 96/96。
- 指标：语音会话在 2 个额外退出路径被清理；主线程回调销毁重入风险消除。
- 结论：保留。风险：低（权限/联网规则不变）。

## R12 2026-12-18 08:41 CST — 剪贴板仅在键盘可见时采集
- 来源：只读审计问题 4（高，隐私）。
- 问题：OnPrimaryClipChangedListener 在键盘不可见时仍调用 captureClipboard 读取系统剪贴板并持久化，可能记录其它 App 的密码/验证码。
- 改动：ImeService.captureClipboard 增加 `!isInputViewShown` 守卫（+2/-1）。
- 验证：`:app:compileDebugKotlin` BUILD SUCCESSFUL（1m1s）；不新增权限/联网。
- 指标：后台剪贴板采集路径 1 → 0；打开剪贴板面板/键盘可见时采集行为保持。
- 结论：保留。风险：低；用户复制内容后若键盘始终未显示，不会进入历史，符合隐私边界。

## R13 2026-12-18 08:43 CST — 辅助解码器去掉 lazy 锁，后台预热未完成时主线程降级跳过
- 来源：只读审计问题 2（高）。
- 问题：neuralProofreader/swipeDecoder 使用默认 SYNCHRONIZED lazy；后台 initWorker 构造期间主线程首次访问会阻塞等锁（首次可能 SQLite 12k 行读取）。
- 改动：ImeService.kt 改为 @Volatile 可空引用；initWorker 构造完成后赋值；主线程 maybeProofreadEnglishWord 未就绪直接跳过校对，handleSwipe 英文未就绪直接刷新并忽略本次滑行（同步 +20/-6）。
- 验证：`:app:compileDebugKotlin` BUILD SUCCESSFUL（1m）。
- 指标：主线程等待 lazy 初始化锁的路径 2 → 0；就绪前自动降级不崩溃。
- 结论：保留。风险：低（预热通常极短；未就绪时英文校对/滑行会跳过而非卡顿，中文滑行不受影响）。

## R14 2026-12-18 08:45 CST — 输入视图重建清理、监听器反注册与位图失败路径修复
- 来源：只读审计问题 7、13、14、16、17（中/低）。
- 问题：onCreateInputView 重建时未清 clipboardPanel/clipboardOpen（新面板可能挂旧容器）；decor 布局监听器未反注册、onDestroy 未置空 View 引用；CandidateBar 分离时 settle 动画/可见标志未复位；KeyboardView 位图创建失败时 catch 返回已 recycled 或过期 Bitmap 可能崩溃；onDestroy 未等待 initWorker 结束就 native shutdown。
- 改动：ImeService.kt（视图重建清理、保存/移除 decor listener、onDestroy 置空引用并 awaitTermination 300ms）；CandidateBar.kt（onDetached 清 settleRunnable/windowVisible）；KeyboardView.kt（位图创建失败回收旧图、置空并返回 null 走 drawKey 兜底）。共 +39/-3。
- 验证：`:app:compileDebugKotlin` BUILD SUCCESSFUL（1m6s）。
- 指标：视图重建后旧面板引用 1 → 0；decor listener 泄漏 1 → 0；recycled bitmap 绘制崩溃路径 2 → 0。
- 结论：保留。风险：低（await 最多等 300ms；位图失败走已有 drawKey 兜底）。

## R15 2026-12-18 08:48 CST — 设置页弹窗生命周期与学习占用线程治理
- 来源：只读审计问题 9、10（中）。
- 问题：AlertDialog 未在 Activity 销毁时 dismiss 可能 WindowLeaked；refreshLearningSize 每次 new Thread 强持有 Activity 且无取消。
- 改动：SettingsActivity.kt 新增 activeDialog + showManagedDialog + onDestroy dismiss；新增单线程 ioWorker 并在 onDestroy shutdownNow；refreshLearningSize 改用 ioWorker。+26/-8。
- 验证：`:app:compileDebugKotlin` BUILD SUCCESSFUL（57s）。
- 指标：弹窗泄漏路径 2 → 0；每次刷新新建线程 1 → 复用单线程且随 Activity 销毁关闭。
- 结论：保留。风险：低（后台目录扫描结束前 onDestroy 会 shutdownNow，回调仍检查 isFinishing/isDestroyed）。

## R16 2026-12-18 08:51 CST — 个人词库导入文件读取/解析后台化
- 来源：只读审计问题 8 前半（中）。
- 问题：importPhrasesFrom 在主线程读取最多 64KB 文本并执行 PhraseImport.parse，大文件导入会阻塞设置页 UI。
- 改动：SettingsActivity.kt 使用现有 ioWorker 读取/解析，主线程仅做 UserPhrases.load/merge/save 与 refreshPhrases/Toast；异常与销毁状态均做保护。+55/-31。
- 验证：`:app:compileDebugKotlin` BUILD SUCCESSFUL（57s）。
- 指标：导入主线程文件 IO + 解析 1 → 0；词库合并仍在主线程，避免与用户手动编辑并发覆盖。
- 结论：保留。风险：低（空文件/异常行为与旧版一致；不新增权限，仍走系统文件选择器）。

## R16 后最终验证（约 08:55 CST）
- `assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleRelease` → BUILD SUCCESSFUL（3m53s；testDebugUnitTest NO-SOURCE）
- lint 0 errors / 31 warnings；check-privacy 9/9；run-selftest 96/96；verify-all 全 OK
- 用户「全部你来决定」的决策已写入 MORNING_REPORT.md 补充章节与 BLOCKED.md


## R17 2026-12-18 12:50 CST — 内置注意力 Seq2Seq 拼音纠错模型（v0.9.64）
- 目标：把轻量离线拼音纠错模型接入 Rust 引擎既有纠错试算链路，作为默认纠错引擎，随 APK 内置。
- 训练：`tools/train_pinyin_seq2seq.py` 从本地 `msime-pinyin.db` 高频 key 合成噪声（重复/漏字/颠倒/邻键替换/插入），训练 Encoder 自注意力 + 每输入字符 3 槽位交叉注意力 Decoder（vocab 27、d_model 64、2 层、共享输入复制先验），动态范围 int8 量化导出到 `assets/models/pinyin_seq2seq.tflite`（271,648 B，约 5.3M MACs）。
- 接入：`PinyinSeq2SeqCorrector`（TFLite 2.16.1，单线程，无网络/磁盘写入）+ `PinyinSeq2SeqCodec`；仅处理切不成合法全拼的串，模型纠正串优先于规则变体，经 `NativeBridge.probeCorrections` 在引擎原会话结合词频/上下文择优；模型缺失/异常静默回退现有规则纠错。
- 验证：32 → 36 项 JUnit（新增 4 项编解码单测）、Rust 4 项、selftest 93 项、lint、verify-all、隐私体检 9/9 通过；TFLite sanity `zhonngguo→zhongguo`、`nihoa→nihao`、`shijiee→shijie`、`woshinihao→woshinihao`。
- 指标：APK +约 3.68 MB（TFLite arm64 原生库 3.4 MB + 模型 271 KB）；模型大小约为目标 1.5 MB 的 18%。held-out 合成噪声 exact-match 451/2000（22.55%，测试集随机 1–2 编辑、存在多个合法拼音歧义；模型输出仅作为候选之一由引擎重排）。
- 结论：保留。风险：中低；无真机 adb，端侧延迟与真实键盘候选命中率待真机验证。


## R18 2026-12-18 13:05 CST — 拼音纠错模型移出按键路径（v0.9.65）
- 目标：把重计算放到按键之外，避免 TFLite 推理与首次模型加载占用主线程按键/候选刷新。
- 改动：ImeService 新增单线程 `correctionWorker` 与 64 条 LRU 纠错缓存；`pinyinModelHint` 按键路径只查内存缓存，未命中时提交后台 `PinyinSeq2SeqCorrector.correct`，完成后回主线程刷新当前候选；`warmAuxiliaryDecoders` 在引擎 initWorker 中预热模型加载与一次推理；onDestroy 关闭 worker 并清理缓存。+约 70 行。
- 验证：Debug/Release 构建、36 项 JUnit、lint、verify-all、隐私体检通过。
- 指标：主线程上的 TFLite 推理次数 1 → 0（缓存命中后为 0 次推理；首次未命中由后台计算并异步刷新）；按键路径仅保留纯 Kotlin 规则变体与原有 JNI 试算。
- 结论：保留。风险：低；异步结果到达前候选栏先显示规则/引擎候选，到达后刷新一次；模型结果仍只作为候选串交给引擎择优，不直接覆盖候选。


## R19 2026-12-18 13:20 CST — 键间空隙最近键命中，消除触摸死区（v0.9.66）
- 来源：触摸韧性分析（msime 键间空隙死区）。
- 问题：Compose 键盘 `onPointerDown` 仅在 `PlacedKey.contains` 精确命中时记录按键，落在键间距/行间距（margin）的触摸得到 `key=null`，抬起被丢弃。
- 改动：新增 `KeyHitArea.kt` 的 `locateKey`：精确命中优先，空隙按到键矩形最近距离选键并返回把指针钳制进键内的偏移；`Press` 记录 `shiftX/shiftY`，`onPointerDown` 用最近键，`onPointerMove`/`onPointerUp` 用同一偏移做后续命中；新增 4 项 JVM 单测。+约 85 行。
- 验证：Debug/Release 构建、40 项 JUnit、Rust 4 项、selftest 93 项、lint、verify-all、隐私体检 9/9 通过。
- 指标：键间空隙触摸丢弃路径 1 → 0；布局和绘制不变。另核对：当前 Compose 指针状态机不依赖 View `pressed` 状态，不存在同键连按被迟到 `setPressed(false)` 吞掉的问题；`onUpdateSelection` 在中文模式直接返回，不会因迟到选区回报取消组字。
- 结论：保留。风险：低；尚未解决的是 Rust `msime-engine` 同步解码仍在主线程，需独立引擎线程/请求队列重构。


## R20 2026-12-18 13:35 CST — 渲染热路径：候选布局缓存与绘制对象复用（v0.9.67）
- 来源：渲染层流畅性分析（候选宽度计算耗时、每帧重绘与对象分配）。
- 改动：ComposeInputView 新增 `CandidateLayoutCache`，按候选列表/宽度/密度/字号/可见数/preedit 缓存折叠候选栏槽位、展开键位置和可见数，光标闪烁重绘不再重复 measureText/distributeWidths；候选栏把 caret/divider/text/chip/chevron Paint 与 chevron Path 提升为 remembered 并每帧仅改属性；键盘新增 `KeyboardPaints` 复用 Paint/iconPath，移除按键循环内每键创建 shadow/pressed/预览 Paint 的分配。已有键盘与候选栏为两个独立 ComposeCanvas，候选变化不触发键盘重绘。
- 验证：Debug/Release 构建、40 项 JUnit、Rust 4 项、selftest 93 项、lint（0 error）、verify-all、隐私体检 9/9 通过。
- 指标：候选栏每帧 measureText 从多次降为缓存未命中时一次；按键绘制每帧新分配 Paint 从每个按键数个降为 0（复用 remembered 对象）。
- 结论：保留。风险：低；候选缓存以内容/尺寸为键，候选、字号、宽度或 preedit 变化会重建；真机帧率仍待设备验证。


## R21 2026-12-18 14:20 CST — 引擎线程迁移、选区回声、分层局部重绘与性能基线（v0.9.68）
- 来源：用户「落地优先级建议」/goal 第一步、第三步与持续项。
- 改动：
  1. `ImeService` 新增专用单线程 `engineWorker`，全部 `NativeBridge` 引擎调用串行到该线程（满足 Rust `thread_local` 会话归属）；`pushLetter`/退格/滑行改为异步快照，按键序号 `engineInputGeneration` 只应用最新一代，主线程不等待词典查询/解码。init/prune/select/setContext 等控制路径也迁移到引擎线程；`onDestroy` 在引擎线程 `shutdown` 后再关闭执行器。
  2. 新增 `SelectionEchoTracker`（纯 Kotlin + 5 项单测）并接入 `onUpdateSelection`/`commitText`：匹配预期光标或组字范围的迟到回报视为回声忽略；只有系统给出有效候选范围且光标落在范围外才取消组字。`KeyHitArea` 最近键命中沿用 v0.9.66。
  3. 渲染分层：候选栏拆为内容层 Canvas + 光标层 Canvas（光标闪烁不再重绘候选文字）；键盘拆为静态键面层 + 按压/预览层（按下/抬起只重绘轻量覆盖层）；液态玻璃模糊继续走独立子窗口/Backdrop 链路。
  4. 新增 `PerformanceMetrics`（P50/P99 环形缓冲，4 项单测）并在 `ImeService` 记录每键延迟、引擎解码耗时、`Window.OnFrameMetricsAvailableListener` 帧总耗时与 jank 率；Rust `host_bench` 增加 P99；新增 `scripts/perf-baseline.sh`（无 adb 时输出 BLOCKED）。
  5. 版本 0.9.68 / 110；README 同步。
- 验证：`:app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleRelease` BUILD SUCCESSFUL（3m57s）；JUnit 49 项全通过（新增 SelectionEchoTracker 5 + PerformanceMetrics 4）；Rust 4 项通过；selftest 93 项通过；lint 0 error / 35 warning；`verify-all.sh` 全 OK；隐私体检 9/9；APK 57,278,772 B。
- 指标：`host_bench`（开发机 x86_64，含 4 MB int8 神经整句重排）`nihao` 300 轮 / 1500 键：avg 0.150 ms，P50 0.168 ms，P95 0.194 ms，P99 0.241 ms，max 1.299 ms；主线程同步引擎调用降为 0（按键热路径异步提交），`scripts/perf-baseline.sh` 在本机无 adb 输出 BLOCKED。
- 结论：保留。风险：中低；引擎线程迁移改变调用时序为串行队列，需真机验证快速连打与选词交互；真机 FrameTimeline/Perfetto 基线无 adb 仍 BLOCKED；KV 缓存复用与 0.14 ms log-Z 重排层未实现。


## R22 2026-12-18 14:25 CST — KV 缓存重排层、真正脏矩形差分绘制与独立皮肤线程（v0.9.69）
- 来源：/goal 第二步 KV 缓存复用 + 0.14 ms 量级重排层、第三步候选栏差分绘制/复杂皮肤独立链路，以及用户对“只重绘变化的键区域”的批注确认。
- 改动：
  1. Rust 新增 `rerank.rs`：单层因果 Transformer（VOCAB 64/D_MODEL 32/HEADS 2/MAX_LEN 32），只读 mmap int8 权重（6,224 B `msime-rerank.bin`）、NEON `sdot` 行点积、log-Z 回归头、前缀 KV 缓存（最长公共前缀复用，只解码新增 token）；`Engine` 在快照路径应用，保留首选仅尾部按阈值改序；`host_bench` 输出重排 P50/P99 与 KV 复用计数；`DictInstaller` 仅补拷 6 KB 模型不触发 80 MB 整包重装。
  2. 候选栏改为自绘 `CandidateBarDirtyView`（AndroidView 承载）与纯 Kotlin `CandidateDiffPlanner`：内容缓存 ARGB Bitmap，按槽位新旧矩形并集做脏矩形 clip/CLEAR/局部重画 + `View.invalidate(l,t,r,b)`；光标闪烁独立小矩形 invalidate，不进入内容层；新增 5 项 JVM 单测。
  3. 键盘按压层从整张覆盖层改为每键独立 `graphicsLayer` 小 Canvas（`derivedStateOf` 隔离每键按压态），仅被按键重绘；预览层拆为独立重组作用域 `KeyboardPreviewOverlay`；新增 `KeyboardSkinRenderer`（专用 `milanime-skin` 线程离线渲染静态键面 Bitmap，代际计数丢弃过期请求，主线程只 blit，旧 Bitmap 延迟 200 ms 回收）；`perf-baseline.sh` 自动探测 SDK platform-tools 内 adb。
  4. 版本 0.9.69 / 111；README、PERF_BASELINE 更新。
- 验证：`:app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleRelease` BUILD SUCCESSFUL（4m13s）；JUnit 54/54（新增 CandidateDiffPlannerTest 5）；Rust 7/7（新增 rerank 3）；selftest 93/93；lint 0 error / 43 warning；`verify-all.sh` 全 OK；隐私体检 9/9；APK 57,348,706 B，sha256 `18ecba08cbe1f57cc6871b081b8fb76126a20c21b9a52e6d8772e69882962764`，versionCode 111 / versionName 0.9.69，包名与零权限不变。
- 指标：`host_bench`（x86_64 开发机，`nihao` 300 轮 / 1500 键）总解码 avg 194.0 µs / P50 219 µs / P95 252 µs / P99 258 µs / max 298 µs；重排层 P50 45 µs / P99 74 µs；`prefix_kv_reused=4159`、`prefix_computed=1601`、`reranked_snapshots=960`。候选差分单候选变化仅脏对应槽位，光标闪烁 0 脏区。
- 结论：保留。限制：重排权重为确定性生成、未训练，语义重排质量未评估；真机（云主机与本地 Windows 主机 adb 均无设备）每键/帧异常基线、皮肤线程与每键小层帧时间仍 BLOCKED，需连接设备后跑 `scripts/perf-baseline.sh`。

## R23 2026-12-18 15:10 CST — 统计先验重排权重、hold-out 语义评估与主机 FrameTimeline 回归门禁（v0.9.70）
- 来源：/goal 自动判定第 2 次未通过的两点——重排权重为随机生成且离线语义能力未评估；「持续」项 FrameTimeline+Perfetto 每键/帧异常 P50/P99 基线未建立。
- 改动：
  1. 重排层词表从 VOCAB=64 扩到 1024（token 类型 u8→u16）：`tools/build_rerank_weights.py` 读取本地词典 23 表字频，生成 `rust/src/common_chars_table.rs`（960 个高频汉字独立 token，按 codepoint 排序供二分查表；其余汉字 hash 到 32 个桶）并离线导出 36,944 B `msime-rerank.bin`；嵌入 dim0 编码 log1p 字频、dim1 恒偏置，零 Q/K + 单层 V/O 单位阵实现均匀因果池化，head 取负 → log-Z 为字频先验分数；删除随机权重生成脚本与两次失败训练脚本（`gen_rerank_weights.py`、`train_rerank_head.rs`、`train_rerank_transformer.py`）。
  2. 新增 `rust/examples/eval_rerank.rs` 用真实量化前向评估候选池；新增 `rust/examples/dump_rerank_data.rs`（335 keys，FNV 80/20 切分）；新增 `rust/examples/frame_timeline_bench.rs`（真实引擎每键耗时驱动 120/60Hz 虚拟 vsync，输出 JSON P50/P99/jank/KV 计数）；`perf/host-frame-baseline.json` 固化为基线；新增 `scripts/perf-regression.sh` 对 P50/P99/jank 与 hold-out 指标做回归门禁。
  3. `DictInstaller.ensureRerankModel` 改为按 36,944 B 长度校验，旧 6,224 B 权重升级时自动原子替换；`ImeService` 注释同步；版本 0.9.70 / 112；README、PERF_BASELINE 更新。
- 验证：Gradle 四任务 BUILD SUCCESSFUL（3m22s）；JUnit 54/54；Rust 7/7；selftest 93/93；lint 0 error / 43 warning；verify-all 全 OK；隐私体检 9/9；APK 57,344,758 B，sha256 `575aec439acbefc2334feb89f183a3925c54a44037140fe747336467fdde18a8`，versionCode 112 / versionName 0.9.70，包名/权限不变，内含 36,944 B 重排模型。
- 指标：`host_bench` 1500 键总解码 avg 243.3 µs / P50 263 µs / P95 355 µs / P99 427 µs，重排层 P50 53 µs / P99 137 µs，KV 复用 4159 / 新算 1601 / 重排触发 320；多词 3720 键 `frame_timeline_bench` 重排 P50 48 µs / P99 97 µs，引擎 P50 247.8 µs / P99 1107.0 µs，120Hz/60Hz 虚拟帧 P50/P99 8333.3/16666.7 µs、jank 0；hold-out 成对排序 307/340=90.29%、首位一致 58/68=85.29%；`perf-regression.sh` 全部 PASS。
- 结论：保留。限制：真机 FrameTimeline+Perfetto 仍因无 adb 设备 BLOCKED（脚本保留并在无设备时输出 BLOCKED），主机夹具不能替代真机轨迹；重排权重为字频先验统计编码而非深度语义训练，通用语义仍依赖 4 MB 整句模型与 TFLite 纠错。

## R24 2026-12-18 16:25 CST — 可选小 LLM 增强包与内存/可见性生命周期（v0.9.71）
- 来源：用户指令「增加小 LLM 增强包」及「内存与生命周期：区分键盘隐藏和内存紧张」。
- 改动：
  1. 新增 `app/src/main/cpp/llama.cpp`（裁剪 llama.cpp CPU 源码，保留许可证）与 `llm_jni.cpp`：静态编译 llama/ggml 为 `libmilanime_llm.so`（arm64-v8a，纯 CPU、零网络），JNI 提供模型加载/卸载与批量候选打分；`llama_backend_init` 只初始化一次；prompt 仅前向一次并复制末位 logits，候选间回滚/复用 prompt KV，权重默认只读 mmap，最终 APK 原生库 5,085,176 B，APK 62,456,635 B。
  2. 新增 `LlmNative`/`LlmPack`/`LlmEnhancer`/`LlmRerankPolicy`：设置页经系统 SAF `OpenDocument` 导入本地 GGUF 到 `filesDir/llm/pack.gguf`（校验 GGUF magic 与 ≥4 MB），可开关/移除；默认关闭。独立 `milanime-llm` 单线程按需加载，普通输入框停顿 380 ms 后对前 5 候选批量打分，按键不等待、序号过期丢弃（单飞背压）；仅当候选超过引擎首选 0.35 平均 log-prob 裕量才改首位，否则只重排尾部；敏感输入框/英文模式/窗口隐藏禁用，不改引擎与词库；无新增依赖与权限。
  3. 新增 `TrimMemoryPolicy` 并接入 `ImeService.onTrimMemory/onWindowHidden/onWindowShown`：`UI_HIDDEN` 只停异步重排并保留暖缓存；真实内存压力（RUNNING_MODERATE/LOW/CRITICAL、BACKGROUND、COMPLETE）释放模型，窗口再次可见按需重载，失败回落基线。项目无周期性轮询，唯一周期候选路径为按键触发。
  4. 新增 JUnit `LlmRerankPolicyTest`(4)、`TrimMemoryPolicyTest`(3)；版本 0.9.71 / 113；README、`.gitignore` 同步。
- 验证：`:app:assembleRelease` BUILD SUCCESSFUL；`:app:testDebugUnitTest` 61/61；selftest 93/93；隐私体检 9/9（零权限、仅 arm64-v8a）；zipalign 16KB 页对齐通过，`libmilanime_llm.so` LOAD 对齐 0x4000；包名 `.ImeService`/签名不变。宿主机同源 JNI 冒烟：极小 GGUF 打分有限且可区分；Qwen2.5-0.5B-Instruct-Q4_K_M（491,400,032 B）2 线程 5 候选批量打分约 1.3–2.0 s，语义分数合理（公园/公园里 -8.10/-7.59，公员/工院/供圆 -11.35/-11.28/-11.31），卸载后重载分数一致。
- 指标：APK 57,344,758 → 62,456,635 B（+5.1 MB，模型不随包）；sha256 `738f7b434d89189080439d2d51fb53121247b61ea906bc19af7d9b9ebc7435fa`。
- 结论：保留。限制：不内置 GGUF，用户需自备模型；安卓真机延迟/内存（约 300–500 MB 映射页，实际物理占用取决于 OS 页回收）/耗电与 SAF 导入流程尚无设备可验证（BLOCKED）；当前宿主实测延迟对即时重排偏高，仅在停顿后异步生效、连打时存在被下一键丢弃的可能。

## R25 2026-12-18 17:05 CST — 按键热路径与内存后台逐项审计（v0.9.72）
- 来源：用户追加《内存与生命周期 / 功耗与后台 / 按键路径 / 候选栏与网格 / 架构韧性》并作为工程依据。
- 改动：
  1. 新增 `LlmPendingQueue` 并重构 `LlmEnhancer` 为「单 worker + 唯一待执行槽位」：执行期间快速连打的提交只覆盖待执行项，旧序号丢弃，线程池不再堆积过时重排任务；取消/配置/销毁同步清空。
  2. 新增 `CandidateLayoutCache` 并接入 `CandidateBarDirtyView`：按候选列表、空闲态、inline、宽度、密度、字号、可见槽数缓存槽位几何与 chevron 判定，preedit 文本变化与光标闪烁命中缓存不重测文本；与既有 Bitmap + `CandidateDiffPlanner` 脏矩形互补。
  3. 新增 `MEMORY_BACKGROUND_AUDIT.md`：逐项记录 `TrimMemoryPolicy`、`onWindowHidden/Shown`、无周期轮询、26 键无九键、前缀不单独解整句、候选上限 30 且单 Canvas 无批量 View、SQLite/索引/重排/GGUF mmap、整句模型剩余项、线程级隔离回退的证据；新增 `CandidateLayoutCacheTest`(3)、`LlmPendingQueueTest`(4)。
  4. 版本 0.9.72 / 114，README 路线状态同步。
- 验证：`:app:testDebugUnitTest :app:assembleRelease` BUILD SUCCESSFUL（4m07s）；JUnit 68/68（新增 CandidateLayoutCacheTest 3、LlmPendingQueueTest 4）；selftest 93/93；隐私体检 9/9；zipalign 16KB 页对齐通过；APK 62,456,635 B，sha256 `db1c0dd42d27f416a2e79a6462ab15b65f4cb400e951de7dfbbbe6f60cf5dc86`，versionCode 114 / versionName 0.9.72，包名/零权限/arm64-v8a 不变。
- 结论：保留。限制：整句模型 `sentence-model.safetensors` 仍由 `msime-engine` 一次读入；独立推理进程未拆（线程级隔离 + 失败回落）；真机内存/耗电/帧时间仍 BLOCKED。

## R26 2026-12-18 — 修复输入法启动崩溃：小 LLM 移入独立 :llm 推理进程（v0.9.73）
- 来源：用户反馈 v0.9.72 输入法启动不了。
- 根因与修复：主进程在 `ImeService.onStartInput/onWindowShown` 与 `SettingsActivity.onCreate` 直接触发 `LlmNative` 加载，并在 IME 主进程 worker 加载/打分 GGUF；原生库加载或模型推理异常会直接杀死主进程/设置页。新增 `LlmService`（`android:process=":llm"`）承载全部 `LlmNative` 加载、GGUF 映射与批量打分；`LlmEnhancer` 改为 Messenger IPC 客户端，主进程不再引用 `LlmNative`；推理进程崩溃/被回收仅标记 unavailable 并回落基线候选，`SettingsActivity` 不再加载原生库。`syncLlmPack` 增加异常保护。
- 验证：`:app:testDebugUnitTest :app:assembleRelease` BUILD SUCCESSFUL；JUnit 68/68；selftest 93/93；隐私体检 9/9；zipalign 16 KB 页对齐通过；aapt2 确认 `LlmService` 位于 `:llm` 进程且 exported=false，versionCode 115 / versionName 0.9.73，包名/零权限/仅 arm64-v8a 不变；APK 62,456,687 B，sha256 `ca1a78c78357430df0b94735f685a354e88c8612a014782f0acf1e867b51743e`。
- 结论：保留。限制：真机验证仍 BLOCKED（无 adb）；`:llm` 进程内存/延迟待真机测量。

## R27 2026-12-18 — 修复 v0.9.71–v0.9.73 升级后输入法无法启动（v0.9.75）
- 来源：用户反馈 v0.9.72/v0.9.73 均无法启动输入法，且明确要求不回退。
- 修复：
  - `ImeService.onCreate` 不再构造 `LlmEnhancer`/不接触 `:llm` 与 `libmilanime_llm.so`；增强包改为键盘显示后延迟 900 ms 懒创建并绑定，异常只关闭增强。
  - `LlmPack.applySafetyMigration` 升级时一次性关闭旧版遗留的 `llm_pack_enabled`（保留已导入模型文件），避免每次弹出键盘自动拉起推理进程；用户可在设置页重新启用。
  - `SettingsActivity` 移除构造阶段 `registerForActivityResult`，改用传统 `startActivityForResult` 导入 GGUF；LLM 状态刷新增加异常保护。
  - `CandidateBarDirtyView` 布局缓存调用增加异常回退直算，离开窗口清理缓存。
- 验证：JUnit 68/68、JVM selftest 93/93、隐私 9/9、zipalign 通过；Release 62,456,687 B，sha256 `63ef86b1...`。真机验证仍 BLOCKED（无 adb）。
- 结论：保留；用户重新安装后先在未启用增强包状态下确认键盘可启动，再按需重新启用。

## R28 2026-12-18 — 针对“键盘仍弹不出来”的回退变量与诊断加固（v0.9.76）
- 回退 `CandidateBarDirtyView` 到 v0.9.70 的直算实现，移除 v0.9.72 跨帧布局缓存对首帧窗口的接触（缓存类与单测保留，不在视图启动路径使用）。
- 保留 v0.9.75 的启动隔离：`ImeService.onCreate` 不创建 `LlmEnhancer`、旧增强包开关升级迁移关闭、`:llm` 延迟到键盘显示后懒绑定；设置页使用传统 `startActivityForResult`。
- 新增 `MilanimeApp` + `CrashJournal`：Java 未捕获异常写入应用私有 `last_crash.txt`，并在设置页底部展示最近 6 行，零权限、不联网。
- 验证：JUnit 68/68、JVM selftest 93/93、隐私 9/9；APK 62,456,703 B，sha256 `5849a218...`。真机仍 BLOCKED（无 adb）。
- 结论：保留；若仍不弹键盘，先确认系统输入法中米兰键盘已启用且设为当前输入法，再查看设置页“上次异常记录”。

## R29 2026-12-18 — 真机根因修复：Compose 宿主 SavedState 恢复先于 Lifecycle CREATED（v0.9.78）
- 真机日志（v0.9.77 兜底面板）：`ImeService.onCreateInputView` → `IllegalStateException: Restarter must be created only during owner's initialization stage` → `SavedStateRegistryImpl.performAttach`。
- 根因：`ComposeInputView.HostLifecycleOwner` 在初始化时立即把 `LifecycleRegistry.currentState` 设为 `CREATED`，随后 `HostSavedStateOwner.restore()` 调用 `SavedStateRegistryController.performRestore()`；`SavedStateRegistry.performAttach()` 要求生命周期仍为 `INITIALIZED`，因此键盘每次创建输入视图必崩。该问题自 Compose 重写（v0.9.60）潜伏，真机安装后才暴露。
- 修复：`HostLifecycleOwner` 保持默认 `INITIALIZED`，新增 `markCreated()`；先 `savedOwner.restore()`，成功后再推进到 `CREATED`；其余 ComposeView 绑定顺序不变。
- 验证：JUnit 68/68、JVM selftest 93/93、隐私 9/9；APK 62,456,703 B，sha256 `73e9a02b...`；真机待用户安装确认。
- 结论：保留；v0.9.77 兜底错误面板与 CrashJournal 保留用于后续诊断。

## R30 2026-12-18 — 恢复候选栏缓存 + 整句模型只读 mmap（v0.9.79）
- 恢复 `CandidateBarDirtyView` 的 `CandidateLayoutCache` 跨帧槽位缓存（v0.9.72 实现）；真机崩溃根因已由 R29 定位为 Compose SavedState/Lifecycle 顺序，与缓存无关。
- vendor `msime-engine 0.2.0` 到 `rust/vendor/msime-engine` 并以 `[patch.crates-io]` 指向本地；`src/lattice/neural.rs::load_model` 对 `sentence-model.safetensors` 使用 `memmap2::MmapOptions` 只读映射（加 `#[allow(unsafe_code)]`），映射失败/0 字节时回退原有界 `read_to_end`，缺失/超大/损坏仍返回 None；`SentenceModel::load(&mapped)` 解析后持有权重的语义不变。
- 重新交叉编译 arm64-v8a `libmilanime.so`（7,506,872 B 打包后，旧 7,513,256 B）并替换 `jniLibs`，APK 内原生库已确认更新。
- 验证：cargo test 7/7、JUnit 68/68、JVM selftest 93/93、隐私 9/9；APK 62,456,703 B，sha256 `bf7f2ab5...`。真机仍 BLOCKED（无 adb）。
- 结论：保留；两项剩余优化（mmap + 候选栏缓存恢复）已补齐，独立 `:llm` 进程在 v0.9.73 起已实现并保留。

## R31 · v0.9.82 原生渲染回归输入视图（根因：IME 窗口没有 View 树生命周期宿主）
- 真机错误栈确认：`IllegalStateException: Restarter must be created only during owner's initialization stage`
  来自 `SavedStateRegistryImpl.performAttach()`，由 ComposeView 的 SavedState 注册触发。输入法窗口不是
  Activity，ViewTreeLifecycleOwner/SavedStateRegistryOwner 只能自建，与 androidx.savedstate 的 attach 约束天然冲突。
- 处理：恢复 v0.9.60 之前的 Canvas 自绘渲染（`KeyboardView` + `CandidateBar`），用 `NativeInputView`
  以 `ImeInputView` 接口重新接入 `ImeService`；默认走原生渲染，Compose 降级为设置页可手动开启的实验项，
  首帧高度为 0 或构造抛异常时自动回落原生渲染。
- 外观不变（同一套绘制代码：深色键帽、液态玻璃、展开网格、工具栏、按键预览、滑行、长按连删）。


## R32 · v0.9.122 性能深挖（绘制裁剪 / 预取取消 / 刷新率帧预算 / 真机基线脚本）
- `KeyboardView.onDraw`：读取 `Canvas.getClipBounds`，经 `DrawCullingPolicy` 跳过脏区外按键与按压叠层；静态键面 Bitmap 在局部脏区按源/目标矩形局部拷贝，不再每次以整图采样提交；键面 Bitmap 失效签名仍只依赖布局/主题/高度/状态，与候选栏刷新和光标闪烁解耦。
- `ImeService`：新增 `cancelPredictionRefill()`，在 `onStartInput` / `onFinishInput` / `onWindowHidden` 立即移除 32ms/96ms 联想回填任务，重新调度前也先清理旧任务，避免离开输入框或隐藏后仍为旧会话唤醒。
- `PerformanceMetrics`：帧摘要增加 P90；`frameBudgetMs(refreshRateHz)` 将 60Hz/120Hz 映射为 16.67ms/8.33ms，`attachFrameMetrics` 读取真实刷新率并用于 jank 判定。
- `ImeInsetsAnimationCompat`：两条安装路径返回的清理闭包均改为幂等，重复 `onDestroy`/视图重建清理不会二次操作观察者。
- `scripts/perf-baseline.sh` + `scripts/parse-gfxinfo.py`：补齐设备元数据、gfxinfo 指标 JSON 化（P50/P90/P95/P99、janky frames/percent、jank 类型）与同机型基线回归比较；无 adb 设备时仍退出 2 并输出 BLOCKED。
- 说明：未加入固定 20–30ms 的引擎提交合并窗口——当前每键引擎耗时约 0.2–1ms 且单线程 FIFO，额外延迟会直接加到首屏候选；滑行输入已有 `pushSequenceSnapshot` 批量入口，保留热路径确定性优先。


## R33 · v0.9.123 工程审查响应（release 签名 / CI / 许可证 / 原生库入库）
- release 签名：`app/build.gradle.kts` 新增 `release` signingConfig，优先读取 `MILANIME_RELEASE_*` 环境变量或本地 `keystore.properties`（两者均不入库）；当前发布密钥沿用既有证书（SHA-256 `e99ca024...`），所以已安装 v0.9.122 及之前版本可直接覆盖升级；缺少密钥时仅作本地/CI 构建回退 debug。备份位于项目目录 `signing/milanime-release.keystore`。
- CI：新增 `.github/workflows/ci.yml`，push/PR 执行 `testDebugUnitTest assembleRelease`（只组装 release APK）、9 项隐私体检、80 MB 体积门限并上传 release APK artifact；不运行 `assembleDebug`。
- 许可证：根目录新增 GPL-3.0 `LICENSE`，`THIRD_PARTY_NOTICES/README.md` 索引词典/模型/原生库许可；其中 rime-ice 等 GPL-3.0 与 CC-BY-SA 数据要求衍生分发保持同许可，若未来闭源上架必须先替换对应词库。
- 原生库可组装：`.gitignore` 取消忽略 `app/src/main/jniLibs/`，两个 `.so` 随仓跟踪；`libmilanime.so` 可从 `rust/` 用 `scripts/build-rust.sh` 重建，`libmilanime_llm.so` 因 v0.9.102 源码删除仍不可源码重建，已在 `THIRD_PARTY_NOTICES/llama.cpp-PREBUILT.md` 明示。
- 隐私：新增 `SensitiveInputPolicy` 纯 Kotlin 判定 + `SensitiveInputPolicyTest`（密码 variation 与 `IME_FLAG_NO_PERSONALIZED_LEARNING` 均关闭学习/联想/上下文）。
- 审核项核对：发送键时序已有 `ActionSendTimingTest`（记录 sink 与延迟队列）；KeyboardView 旧死代码此前已清理；“37 MB 词典冷启动解压”不准确——仅数据版本升级时由 `DictInstaller` 后台拷贝一次到 `filesDir/dict`，引擎对落盘索引 mmap，assets 压缩只影响 APK 体积与首次安装耗时，故本轮不贸然改为 `noCompress`（会把 APK 从约 36 MB 推到约 75 MB）。


## R34 · v0.9.134（取消小 LLM、撤掉静态磨砂底图复用、连打暂停实时模糊刷新）
- 按用户要求撤掉 v0.9.133 的 `StaticFrostedBackdropDrawable` / `StaticBackdropPolicy` 静态底图复用方案：`GlassBlurWindow` 恢复透明 `GradientDrawable` + 系统实时跨窗口模糊，不绘制、不缓存任何静态底图。
- 新增 `BlurRefreshPolicy`：快速连打期间临时暂停实时模糊刷新（有效模糊半径切 0，避免逐键触发系统跨窗口模糊），停手 260ms 后自动恢复实时模糊；按键/选词入口继续调用 `noteTypingActivity()`。
- 保留 v0.9.133 的候选栏局部刷新（首个变化槽位起脏区 + 拼音区单独失效 + 光标小矩形失效 + onDraw 裁剪）与 v0.9.131 的抬手重绘合并。
- 彻底移除小 LLM 语义增强：删除 `LlmService`/`LlmEnhancer`/`LlmNative`/`LlmPack`/`LlmPendingQueue`/`LlmRerankPolicy` 与 `libmilanime_llm.so`；移除 Manifest `:llm` 服务、设置页导入/开关/状态 UI、ImeService 的加载/重排/清理逻辑；`presentationSeq` 继续负责长句空闲回填的代际失效；`TrimMemoryPolicy` 只保留 `UI_HIDDEN` 判定。
- 验证：`testDebugUnitTest assembleRelease` 通过（339 项单测，0 失败）；隐私体检 9/9；APK 35,435,932 B（较 v0.9.133 减少约 2.1 MB），versionCode 175 / versionName 0.9.134，sha256 `8d5399650ca55ec49d62e29d7d6a741bbc1151103a366d2bdc80f687d8164963`；无真机，本轮仅完成构建与静态/单测验证。

## R35 · v0.9.135（混合缩写双词组合候选：`ni'h'b'j` → 你好北京）
- 新增 `rust/src/abbrev_phrase.rs`：当 preedit 同时含完整音节与至少两个缩写段时，在宿主快照层把输入切成左右两块，临时重放引擎查询整词并按「词频对数 + 稀疏词对 bigram（命中才加分）+ 省/地级市命名实体先验」交叉组合；`looks_like_abbrev_phrase` 先做零分配形状预判，普通全拼/纯简拼不进入。
- 自解析混合分段：不依赖引擎撇号摆放，在撇号块内再按完整音节 / `zh/ch/sh` 二级声母 / 单字母声母切分（`nih'shj` → `ni+h+sh+j`、`ni'shh` → `ni+sh+h`），canonical 全拼与每段严格对齐（完整音节段完全相等、缩写段按音节前缀匹配），过滤模糊音与错切；每侧仅接受双字词，切分两侧字母数不足 2 直接跳过，避免 `bu'f'f` 等既有 Top1 被单字碎片抢占。
- 快照接入：合成整句插入候补最前并标记来源 `JIANPIN`；`sentence_keyboard_rerank_buf` 在合成候选存在时跳过逐字小模型改序；`select` / `select_snapshot_with` 直接上屏合成整句并 Cancel 清空组字，不按词面反查引擎原始下标。
- 新增 `rust/tests/abbrev_phrase_regression.rs`：`ni'h'b'j` Top1 为「你好北京」、Top12 保留「你好比较/你好毕竟」、选词直接上屏并清空组字；全拼与纯简拼不回归。全量 `cargo test --release --offline` 通过；主机端 `ni'h'b'j` 末键处理平均约 1.44 ms（首次冷态探测最大 18.69 ms）。
- 未引入新模型/网络/权限；不改变全拼、模糊音与 40 候选上限；本轮无真机连接，仅完成主机端单测、Android 单测、交叉编译与 Release 打包验证。
- 验证：`testDebugUnitTest assembleRelease` 通过（339 项单测，0 失败）；APK 35,450,880 B，versionCode 176 / versionName 0.9.135，sha256 `11b2afb4206f512ef931f4b31150bf9a31db6a7c8b78ac2c615c724ffe363f6e`，APK 内 `lib/arm64-v8a/libmilanime.so` 7,818,752 B 已更新；隐私体检 7/7；Release 签名证书 SHA-256 `e99ca024...` 一致。

## R36 · v0.9.136（词组组合扩展：完整词+缩写词、4 段纯声母、已有首选与低频词保护）
- `ni'h'b'j` → 你好北京 之外，补齐最常见两类两词组合：
  - 完整词 + 缩写词：`ni'hao'b'j` / `nihaobj` → 你好北京，`bei'jing'n'h` / `beijingnh` → 北京你好；
  - 4 段纯声母（两词各两字，且组合含省/地级市名）：`nhbj` → 你好北京；`zgrm` / `zhgrm` 的原有正确首选「中国人民」保持不被误切覆盖。
- 合成层质量保护：单侧词频权重低于 `1_000` 的同音/负权词不参与组合（避免 `senhuo` 的「森或」-1572 交叉出低质整句）；混合输入若供应商当前 Top1 已与全部输入分段逐段对齐（如 `shenhuogf` → 神火股份），不再用高频通用词覆盖。
- 合成层若命中原本已在旧候选表中的整句（如 `nhbj` 原表底部的你好北京），从旧列表移除后前置，避免“已存在就跳过”导致无法提升到 Top1；仍由 `synthesize_phrase_at` 直接上屏并清空组字。
- 主机端末键处理：`nihbj` 平均 0.91 ms、`nihaobj` 1.00 ms、`beijingnh` 0.98 ms、`nhbj` 0.52 ms；全量 `cargo test --release --offline` 通过，新增回归锁定上述组合、`shenhuogf` 神火股份、`buff` 不丰富与 `mtyqq` 既有整句。
- 验证：`testDebugUnitTest assembleRelease` 通过（339 项单测，0 失败）；APK 35,450,624 B，versionCode 177 / versionName 0.9.136，sha256 `9a76f4ccd82376f27476ab27b2cb236c0450fcba2becd5229be738d01dd92f55`，APK 内 `lib/arm64-v8a/libmilanime.so` 7,818,560 B 已更新；隐私体检 7/7；Release 签名证书 SHA-256 `e99ca024...` 一致；无真机连接，仅完成主机端单测、Android 单测与静态打包验证。

## R37 · v0.9.137（拼音词库调取修复与混合简拼纠错）
- IDXM 长词前缀查询按音节桶：`query_longer_phrases` 的 IDXM 分支不再调用跨音节 `key_prefix(prefix, limit)`，改为对 `extra in 1..=pages` 逐桶调用 `key_prefix_in_syllables(prefix, segments.len()+extra, limit)`，合并后去重、规范排序并截断，与 SQLite 按 `segments.len()+extra` 查编号表的分桶语义一致；新增 5 音节高权重行回归确保 `extra=2` 不越桶。
- 混合简拼桶稳定排序截断：SQLite 与 IDXM 的精确、范围、简拼、批量、首字母、单字切分、混合桶及 `query_abbreviation_fuzzy_rows` 全部统一为 `weight DESC, key, value` 规范排序；`batch_sql` / `jianpin_batch_sql` 容量 96→112；同权重边界（`筏/發`、`执刑/志新` 在 `limit=1`）双后端结果一致。
- 字面混合整词首屏保护：`lead_literal_mixed_abbreviation_words` 将字面混合整词提到普通输入首屏，同时保留原首位纠错为第 2 位并保持幂等；只认非 fuzzy 字面行。
- 纠错硬分层与近读音兜底：root `classify_candidate` 将只消费输入字母严格前缀的模糊兜底行降为 `CAND_SOURCE_PREFIX`，修复 `nihkao` 被模糊「厉害」抢占、确保整词纠错「你好」优先；新增 `append_near_pinyin_full_words`，仅对 ≥3 个完整音节、无撇号、编辑距离 1 的合法音节查询双后端整词，过滤全部模糊音规则变体（`is_fuzzy_variant`）并标记 `corrected_from` 来源 3、插在主读音块之后前缀行之前，既补齐词典真实存在但标准音差一字母的整词（长时间/尼泊尔/哈佛大学/佛罗里达/洪都拉斯/斯大林格勒），又避免与模糊层竞争导致 `senhuogufen`「神火股份」退化。
- 回归测试：`index_bucket_prefix_tests` 6 项、`lexicon_lookup_regression` 2 项、`mixed_literal_helper_tests` 3 项、`prefix_index_lookup_tests` 4 项及既有产品/打字质量/纠错/模糊回归；全量 `cargo test --release --offline` 18 个测试目标全部通过（0 failed）。
- 指标实测：混合简拼 400 条 Top1 86.8%（347/400，门槛 ≥85%）、Top40 96.0%（384/400，门槛 ≥95%）；高频全拼 1626 条 Top1 97.2%（1581/1626，基线 97.1%）、Top40 99.9%（1625/1626，门槛 ≥99.8%），唯一未命中「塞巴斯蒂安」在两份词库中均不存在。双后端 mixed 对比 396 条、bench 1616 条，`missing=0`；排除 `shijian` 来源 8 的实时时钟候选后，Top40 集合与候选顺序 0 差异。
- 主机端同机交错延迟（基线→v0.9.137）：`nihao` 平均 180.5→177.1µs（−1.9%）、P99 286→282µs（−1.4%）；`renmb` 平均 375.5→179.4µs（−52.2%）、P99 1400→290µs（−79.3%）；`waijb` 平均 295.7→134.8µs（−54.4%）、P99 1010→198µs（−80.4%）；`waib` 平均 133.0→130.2µs（−2.1%）、P99 189→181µs（−4.2%）；四组均满足平均/P99 相对基线退化 ≤10% 且 P99 ≤5ms。
- 发布清理：构建前清除 host 测试在源码树生成的未跟踪 `app/src/main/assets/msime/user` 运行时目录，确保发布 APK 不打包重复词典或 `msime_user.db*` 学习/测试数据。
- 验证：`testDebugUnitTest assembleRelease` 通过（339 项单测，0 失败）；APK 35,453,772 B，versionCode 178 / versionName 0.9.137，sha256 `2b412336a3b288c9e8964e8f86d73a3b234d765adfb9fcc834bbffd29eba7520`，APK 内 `lib/arm64-v8a/libmilanime.so` 7,823,000 B 已更新；隐私体检 7/7；无真机连接，仅完成主机端单测、Android 单测与静态打包验证。
