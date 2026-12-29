# 引擎方案化、宿主薄壳化（v0.9.234）

对标水杉输入法 Android 0.11.0 的核心架构原则：**输入方案与组词状态机全部放在 Rust，Android 只送键、管生命周期和展示**。v0.9.234 把原先散落在 `ImeService` 与 6 个 Kotlin `*Policy` 对象里的按键方案状态统一迁入 `rust/src/scheme.rs`，宿主只保留输入连接执行与界面/生命周期职责。

## 1. 边界与职责

| 归属 | 负责内容 |
|---|---|
| Rust `scheme.rs` | 全拼 26 键按键路由（中/英、大小写、组字/空闲）、中文/英文标点映射表、直角引号样式、智能 ASCII 标点上下文、2 秒重复标点转中文、中文标点后空格转换、成对标点自动补全（16 层栈）/跨过、双击空格补句号、退格语义（退出联想/组字退格/普通删除）、输入会话与光标移动的状态失效规则 |
| Rust 引擎（既有） | 全拼拼音切分、词库/词格/ngram/octagram 候选生成、纠错合并、排序与神经重排、学习库 |
| Kotlin 宿主 | 生命周期（`onStartInput/onFinishInput/onUpdateSelection`）、收集偏好位图与光标前后有界上下文、调用 `schemeKey`、顺序执行返回的动作脚本（`InputConnection` 操作、引擎线程投递）、候选栏/键盘/剪贴板展示、空闲助手（邮箱/算式）与剪贴板面板 |

## 2. JNI 协议

```text
schemeReset()                                  输入框/语言/完成输入：清空全部方案状态
schemeExternalCommit()                         宿主外部上屏（候选/剪贴板/动作键）：清临时状态，保留成对栈
schemeCursorMoved()                            真实光标移动：清临时状态与成对栈
schemeKey(key, flags, before, after, nowMs, session): Array<String>
```

`flags` 位图：

| 位 | 含义 |
|---|---|
| 1 | 中文模式 |
| 2 | 智能标点开关 |
| 4 | 成对标点开关 |
| 8 | 直角引号样式 |
| 16 | 空格转换开关 |
| 32 | 双击空格补句号生效（英文恒为真，中文读设置） |
| 64 | 当前组字中 |
| 128 | 当前联想态（候选可见） |

`before` 为光标前最多 2 个字符，`after` 为光标后最多 1 个字符；仅非字母单键与空格需要宿主读取并传入，字母键不读文本、不增加 binder 开销。

`schemeKey` 返回有序命令数组（制表符分隔），宿主逐条执行：

| 命令 | 宿主动作 |
|---|---|
| `push_letter\t<k>` | 乐观置组字态并异步投递引擎字母 |
| `push_backspace` | 组字态退格（引擎删一个字母） |
| `select_first` | 选中首选候选（空格上屏） |
| `commit\t<text>` | 直接提交文本（英文/中文空闲大写/重复标点/智能 ASCII） |
| `commit_aux\t<text>[\t<closing>]` | 标点辅助上屏；组字中先异步选首选再提交，可选在光标右侧补右半边 |
| `replace_before\t<text>\t<fallback>\t<expected>` | 删除光标前 1 字符并写回 text（空格转换/重复标点/双击空格）；删除失败写回 fallback；仅当上下文历史末字符等于 expected 时同步裁剪 |
| `delete_backward` | 普通退格 |
| `dismiss_prediction` | 联想态首次退格仅退出联想 |
| `step_over\t<closing>` | 批量编辑删除光标后右半边并原样写回，让光标跨过 |

## 3. 状态机所有权

- 会话切换（`session != bound`）或 `schemeReset`：空格转换、重复标点、成对栈、双击空格计时全部清空。
- `schemeExternalCommit`：清空格转换/重复标点/双击空格，保留成对栈（括号内选词后仍可跨过右括号）。
- `schemeCursorMoved`：清空全部跨键状态。
- 任意非空格键：清除空格转换与双击空格计时；非智能标点键清除重复标点快照。
- 组字中长按/标点：`commit_aux` 交给宿主异步优先选首选，再提交标点，Rust 在决策时已经将空格转换或成对栈置为新状态（行为与旧版 `armSpaceConvertIfPunctuation`/`appendPairedClosing` 对齐）。

## 4. 本轮同时修复 / 清理

- **剪贴板打不开（NPE）**：`ClipboardPanel` 的 `searchKeyButtons` 字段原先声明在 `init` 块之后，Kotlin 按声明顺序初始化时 `init` 内 `rebuildSearchKeyboard()` 访问 null 抛 NPE，被 `ensureClipboardPanel` 捕获后面板从未创建。现字段前置到 `init` 之前，并加 JUnit 源码顺序回归。
- **移除本地工具面板**：删除 `ToolsPanel.kt`、日期候选 `DateCandidatesPolicy.kt`、工具栏第 4 按钮（`TOOL_TOOLS`/`toolbarToolsCenterX`/`onToolsClick`）、4×4 文本编辑面板动作、拆字 JNI `queryChaizi`；恢复设置/剪贴板/隐藏三按钮工具栏。邮箱后缀与算式结果候选、退格上滑快删、直角引号样式保留，设置分组改名「输入辅助」。
- 删除已迁入 Rust 的 Kotlin 策略文件（`SpaceConvertPolicy`/`RepeatPunctuationPolicy`/`PairedPunctuationPolicy`/`DoubleSpacePolicy`/`PunctuationPolicy`/`PunctuationStylePolicy`）及其 JVM 单测，等价覆盖移到 `rust/src/scheme.rs` 的 16 项单测。