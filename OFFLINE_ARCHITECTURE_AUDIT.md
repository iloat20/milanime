# MiniIME 离线架构评估（对照「顶级本地离线输入法」蓝图）

版本基准：v0.9.30 / versionCode 72（commit 见 git log）。本报告只记录能由源码、构建产物或体检脚本复核的事实；未实现项明确标为待办，不把规划当能力。

## 结论速览

| 蓝图支柱 | 状态 | 依据 |
|---|---|---|
| 零网络权限、零权限声明 | ✅ 已落地 | Manifest 无任何 `uses-permission`；`allowBackup="false"`；新增 `usesCleartextTraffic="false"`；`check-privacy.sh` 8/8 通过 |
| 输入数据零留存/零上传 | ✅ 基本落地 | `VERBOSE=false` 关闭按键热路径日志（release 经 R8 内联裁剪）；无统计/广告/账号 SDK；密码/禁用个性化字段关闭学习与联想 |
| 端侧整句模型与精准纠错 | ✅ 本轮补齐核心 | 新增打包 `msime-bigram.bin` + `msime-trigram.bin`（各 12 MB，本地词格整句打分）；保留本地自动纠错（相邻键误触/字母颠倒/漏多打/整句纠错） |
| 本地词库覆盖 | ✅ 已落地 | 合并雾凇 rime-ice 后 `msime-pinyin.db` 581,359 条、184 表；SQLite 完整性 ok |
| 深度个性化不上传 | ✅ 已落地 | 个人短语表、个人词频置顶、本地连续词对预测（上限 600 对，SharedPreferences 本机存储），可一键重置学习数据 |
| 低延迟与内存 | ◐ 工程优化到位，待真机复测 | Rust release LTO/`codegen-units=1`，按键热路径无字符串分配；n-gram 按整句词格使用、常驻规模需真机 profiling |
| 离线语音识别 | ○ 未实现（架构取舍） | 现状零权限且无麦克风权限；不引入联网识别或需 `RECORD_AUDIO` 的系统语音桥接，避免破坏「零权限 + 行为确定」；后续应做成显式可选的端侧语音模型模块 |
| 端侧 ONNX 神经校对 | ○ 未实现 | 当前校对是引擎规则 + 本地词格/统计模型，无独立 ONNX 模型 |
| 无障碍与系统集成 | ◐ 部分 | 已适配深色模式、编辑器 action（换行/搜索/发送）、剪贴板面板、液态玻璃；Canvas 自绘键盘尚未补齐 TalkBack 虚拟节点语义 |

## 1. 隐私与安全架构

- **权限面**：`app/src/main/AndroidManifest.xml` 无 `uses-permission`，无网络权限；`android:allowBackup="false"`、`android:usesCleartextTraffic="false"`，即使未来误加代码也禁止明文流量。APK 用 `aapt2` 复核仍为 0 权限，`scripts/check-privacy.sh` 8/8 通过。
- **不可外传的构建约束**：依赖白名单仅 Compose 运行时与液态玻璃库；Rust 依赖仅 `jni` 与 `msime-engine`；`scripts/check-privacy.sh` 检查 Kotlin 无 URL 字面量、无震动/音效/音频 API。
- **密码与敏感字段**：`ImeService.isSensitiveInput()` 覆盖 `IME_FLAG_NO_PERSONALIZED_LEARNING`、文本/Web/可见密码、数字密码；进入敏感框时 `applyLearningMode()` 关闭引擎学习、清空上下文且关闭联想预测。
- **日志最小化**：`VERBOSE=false`；`logv` 为 inline lambda，关闭时连按键字符串都不构造。其余 `Log.w/e` 仅包含字典安装、异常路径等系统诊断，不含用户输入正文。
- **学习数据本地化**：个人短语、词频、`LocalPredictor` 连续词对均存本机应用私有目录；设置页「重置学习数据」可清空。

## 2. 离线输入体验与引擎

- **词库**：`app/src/main/assets/dict/msime-pinyin.db` 40,505,344 字节、581,359 条；`iDvel/rime-ice` 固定 commit `a324536f…` 的缺失词合并记录见 `scripts/merge-rime-ice.py` 与 `licenses/rime-ice-NOTICE.md`。
- **整句模型**：本轮将 `msime-bigram.bin`（SHA-256 `59479c09…`）与 `msime-trigram.bin`（SHA-256 `a62ade20…`）加入 `assets/dict/` 和 `DictInstaller.RUNTIME_FILES`，`DATA_VERSION` 升至 `2.0.44`；二者参与整句词格打分与长句消歧，全程本地读取，不产生任何网络请求。来源与 CC BY-SA 4.0 说明见 `licenses/wikipedia-ngram-CC-BY-SA-4.0.md`。
- **纠错**：`rust/src/engine.rs` 打开 `request_autocorrect_mask(true, true)`（相邻键误触、字母颠倒，自动附带漏打/多打；≥3 个完整音节给出整句纠错并记住用户原样选择）。整句联想重排开关 `sentence_association.neural_keyboard = true`，缺少独立 safetensors 模型时静默降级。
- **个性化排序**：个人词频、个人短语由 `NativeBridge.setUserPhrases()` 注入引擎；`LocalPredictor` 记录真实连续上屏词对并按频次预测下一词。
- **代价说明**：打包两个 12 MB n-gram 后 APK 由约 28 MB 增至约 48 MB（压缩后净增约 20 MB）。这是离线整句质量与安装体积之间的显式取舍；若需瘦身，可评估只保留 bigram 或对模型做量化格式改造。

## 3. 待办与风险

1. **离线语音**：应作为独立可选模块设计（明确提示会申请 `RECORD_AUDIO`，模型随包或按需导入，识别全程断网可用），不要在默认零权限内核里偷偷加麦克风或调用可能联网的系统语音服务。
2. **端侧 ONNX 校对**：可先用小模型做离线混淆集重排，并保留模型校验与失败降级；需实测内存峰值与首字延迟。
3. **无障碍**：为 Canvas 键盘补充 `AccessibilityNodeProvider`/虚拟节点与朗读反馈，保证 TalkBack 可逐键定位。
4. **真机回归**：本轮已完成 SQLite 完整性、APK 打包内容、权限与隐私 8 项核验；n-gram 实际内存峰值、长句首选准确率与延迟仍需在 arm64 真机抽样验证。