# v0.9.230 变更记录：学习水杉输入法 0.11.0「空格转换」

范围：用户要求「水杉输入法更新了，去学习它的优秀的地方」。对照上游 `metasequoiaime/msime` Android 0.11.0（tag `android-v0.11.0`，发布 2026-12-24）的更新内容筛选后，落地与米兰键盘离线极简定位最匹配的「中文标点后按空格转换」；其余条目经核对不适用于本项目的功能边界或当前引擎已覆盖。无 Rust 引擎与词库/模型资产变更。`versionCode 271` / `versionName 0.9.230`，`DICT_VERSION` 保持 **2.4.33**，沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、上游 0.11.0 条目筛选

| 上游 0.11.0 更新 | 判断 | 依据 |
|---|---|---|
| 空格转换：中文标点后按空格改 ASCII（默认关闭） | **采用** | 纯宿主行为，零权限、零引擎开销、默认关闭不影响老用户 |
| 大用户词库不再拖慢弹键盘/首次上屏 | 不采用 | 米兰键盘已取消个人导入词库，仅保留自学习 SQLite 与端侧索引；无几十万条导入词库路径 |
| 模糊音 + 调频长串拼音性能 | 不采用 | 本地 vendor 引擎与上游基线 `d10a01bc` 一致，本版不改 Rust；无该性能问题反馈 |
| 模糊音 + 自动纠错顶掉整词（`xinqisan`→星期三、`woyijin`→我已经） | 已覆盖 | 本机产品路径探针 `xinqisan`、`woyijin` 均首选目标词，未复现 |
| 简拼邻键纠错（`sgis`→事实、`xhif`→吃饭） | 已有覆盖 | 本机产品路径探针 `sgis` 首选「事实」、`xhif` 候选含「吃饭」，`xhif` 排第 4；不新增规则 |
| 大写日期「拾/零」、V 模式小数尾数、本地语音数字规整 | 不采用 | 米兰键盘无大写日期转换、V 模式与离线语音链路 |
| 备份恢复补全共享设置 | 不采用 | 米兰键盘无备份/账号云同步，设置仅本地 SharedPreferences |

## 二、修改

1. `app/src/main/java/com/milanime/SpaceConvertPolicy.kt`（新增，纯 Kotlin 策略）：
   - `asciiFor`：`。，！？；：` → `. , ! ? ; :`；`“”‘’（）《》【】` → 对应 ASCII 引号/括号/方括号；
   - `trailsSpace`：仅 `,.!?;:` 后补一个空格，括号/引号/书名号不补；
   - `replacement`：开关开启、中文模式、未组字、会话 token 一致、已 arm 的标点非空且编辑器光标前真实字符恰为该标点时返回写回文本，否则返回 `null`。
2. `app/src/main/java/com/milanime/Prefs.kt`：新增 `KEY_SPACE_CONVERT = "space_convert_enabled"`，`spaceConvertEnabled()` 默认 `false`，`setSpaceConvertEnabled()`。
3. `app/src/main/java/com/milanime/ImeService.kt`：
   - 新增 `spaceConvertMark/Ascii/Session` 快照与 `clearSpaceConvert()` / `armSpaceConvertIfPunctuation()` / `convertArmedPunctuationOnSpace()`；
   - 标点经 `commitPunctuation` → `commitAuxiliaryText(armSpaceConvert = chineseMode)` 真正上屏后再 arm（组字中先选首选上屏再提交标点）；
   - 任何非空格按键、任何 `commitText`、`onStartInput`、`onFinishInput` 清除快照；`onUpdateSelection` 在非回声且光标位置真实变化时清除（防止移走光标再移回同标点触发）；
   - 空格路径：组字中仍选首选；空闲时先尝试转换，转换失败按普通空格/英文双击句号逻辑；删除中文标点后同步 `lastSelStart--` 与 `contextHistory` 末尾，再 `commitText` 写回 ASCII（含补空格）。
4. `app/src/main/java/com/milanime/SettingsActivity.kt`：设置页新增「标点」分组与「中文标点后按空格转换」开关，文案注明默认关闭、哪些标点补空格、括号/引号/书名号不补、组字/切换输入框/光标移走不触发。
5. 回归测试：新增 `app/src/test/java/com/milanime/SpaceConvertPolicyTest.kt`（6 项：句读映射与补空格、括号/引号映射不补空格、未映射字符、守卫条件全失败分支、光标前多字符不误触发）。
6. 文档与版本：`app/build.gradle.kts` 升至 `271 / 0.9.230`；`README.md` 当前版本、能力表与近期更新日志同步；新增本审计。

## 三、验证

- Android：`:app:testDebugUnitTest` **286 项**通过（原 280 + 新增 6）；`:app:assembleRelease` 成功。
- 行为矩阵（JVM 单测锁定）：`，`+空格→`, `、`。`→`. `、`！？；：` 同理；`（）“”‘’《》【】` 只转 ASCII；开关关闭/英文模式/组字中/会话切换/光标前非该标点/多字符上下文/未 arm/空上下文均不转换。
- 离线评测（Rust 未改，确认持平）：`eval_baseline` 42/47/47；`eval_engine` 62 例 rerank on/off 均 `51/53/53`。
- Rust：`cargo test --offline` **163 项**通过；JVM 逻辑自测 **41** 项、Python 工具链 **70** 项通过；`scripts/verify-all.sh` 全部门禁 OK。
- `scripts/check-release-signing.sh` 通过；`scripts/check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。
- 资产未变：`libmilanime.so` 8,530,864 B / SHA-256 `896e1072f821e245cd29715d945235a2b80b26bdb8183e96f8e5cceaca207ff0`；`msime-pinyin.qj` 19,229,752 B / SHA-256 `6913bb494ffdda4730564a8af724fec1cac81b30808b59365089d44ab85b7e3a`（META 2.4.33）；`msime-contextlm.bin` 921,440 B / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`。

## 四、资产与产物

- Release APK：**41,337,416 B** / SHA-256 `fad547cd5876a68c9801869e1b69ad6990da010cb1ab79b5018b696914a5b203`（`versionCode 271` / `versionName 0.9.230`）。
- 交付文件：`milanime-v0.9.230.apk`、`milanime-v0.9.230.apk.sha256`；随 GitHub Release `v0.9.230` 上传 APK、校验文件与本审计。
