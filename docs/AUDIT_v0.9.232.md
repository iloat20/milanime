# v0.9.232 变更记录：水杉全模块对比后的「只做全拼」首批落地

范围：接续 `docs/RESEARCH_MSIME_FULL_MODULES_2026-12-28.md`，按用户拍板「**只做全拼，不做双拼/九键/14·18 键/五笔/注音/粤拼/笔画/日韩越藏等其他输入方案**」推进其余可做项。`versionCode 273` / `versionName 0.9.232`，`DICT_VERSION` 保持 **2.4.33**，词库/整句/上下文/重排/神经权重资产未变；仍为 arm64-v8a 单 ABI、零业务权限、完全离线。release 签名证书沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 本版落地（全部离线、零新增权限）

1. **本地工具面板 + 工具栏第 4 按钮**（`ToolsPanel.kt`、`CandidateBar.kt`、`CandidateSpacing.kt`、`ImeService.kt`）
   - 候选栏右侧新增「工具」按钮（剪贴板按钮左侧，中心距 42.6dp）；覆盖层与剪贴板互斥，共用 `overlayHost`。
   - 页签一「本地工具」：日期/时间/星期快捷上屏（`DateCandidatesPolicy`，按设备本地时区生成 6 个格式），以及拆字反查（内置 26 字母小键盘点按部件拼音，不依赖系统软键盘；`NativeBridge.queryChaizi` → vendor `msime_engine::chaizi_rows`，表已编入引擎，返回 `字` / `字\t读音`）。
   - 页签二「文本编辑」：4×4 按键（方向、Shift 选区、行首/行尾、删前/删后、全选、复制、剪切、粘贴），只通过 `InputConnection` 发动作；密码/敏感框禁用全选/复制/剪切并提示。
   - 面板在 overlay 重新挂载后按需重建查询线程池，避免复用已 shutdown 线程导致 `RejectedExecutionException`。

2. **空闲态本地助手候选**（`EmailSuffixPolicy.kt`、`ArithmeticResultPolicy.kt`、`ImeService.kt`）
   - 邮箱后缀：`xxx@` / `xxx@1` 等上下文显示常用后缀（`@qq.com`、`@163.com`、`@126.com`、`@foxmail.com`、`@139.com`、`@189.cn`、`@aliyun.com`、Gmail/iCloud/Outlook 等 17 个），按已打域名不区分大小写过滤；已完整时不提示；点按删除已打域名并补全后缀；只读光标前 ≤64 ASCII 字符，密码框不触发，设置可关。
   - 算式结果：识别 `+ - × ÷`、括号、小数、一元正负、全角数字/运算符；`BigDecimal` 计算，除不尽保留 10 位小数，点按上屏 `=结果`（末尾已有 `=` 时只上屏结果）；日期 `2026-10-08`、电话号码 `138-1234-5678` 等不触发，除零/过大不显示，密码框不触发，设置可关。
   - 两条路径只走纯 JVM 策略，不联网、不落盘；未命中不干扰原有联想候选。

3. **退格三段加速 + 上滑快删**（`BackspacePolicy.kt`、`KeyboardView.kt`、`ImeService.kt`）
   - 连删：按住 420ms 后 8×70ms → 12×45ms → 每 30ms（替换旧 55ms 线性递减）。
   - 按住退格向上滑 8dp 进入快删待命，松手按批删除光标前文本（最多 256 轮 × 4096 字符，滑动中每轮先探测长度并提前结束）；滑回 3dp 内取消，本次抬手不触发普通退格；设置可关。

4. **剪贴板增强**（`ClipboardStore.kt`、`ClipboardPanel.kt`、`ImeService.kt`）
   - 容量 30 → **100 条**；单条上限 **10,000 UTF-16 字 / 100,000 UTF-8 字节**（`isStorable`），旧历史/旧 JSON 兼容；新增 `updateAt`（供后续编辑 UI 复用）、`filter`、无分配 UTF-8 长度计算。
   - 面板右上角新增搜索图标：内置 26 字母 + 空格/清空/完成小键盘实时过滤（大小写不敏感），搜索态隐藏计数行、结果按 2 行卡片放大显示；无结果/空态各有独立文案，空态说明本地 100 条上限与敏感输入框不采集原因。

5. **设置页体验**（`SettingsActivity.kt`、`SettingsSearchPolicy.kt`、`DiagnosticsZipBuilder.kt`）
   - 每项长说明由常驻灰字折叠为可点开的「ⓘ 说明」弹窗（TalkBack 读完整内容），详情保留在 tag 中供搜索。
   - 新增搜索框：输入关键词定位到第一条匹配项的顶部（匹配可见文字 + 折叠说明全文，多关键词全命中，`SettingsSearchPolicy`）；未找到给 Toast。
   - 新增「关于与开源许可」弹窗，说明 MPL-2.0 引擎边界与自有壳层，不再在页尾堆长文。
   - 现场诊断新增「导出诊断 ZIP」：用系统 `ACTION_CREATE_DOCUMENT` 写 ZIP（`README.txt` / `diagnostics.txt` / `summary.txt`），只含设备信息、启动阶段、异常摘要与状态摘要，不含输入内容、剪贴板正文、词频或凭据；`DiagnosticsZipBuilder` 限制单文件 200k 字并清洗路径穿越字符。
   - 新增「本地工具」设置组：邮箱后缀、算式结果、上滑快删三个开关 + 直角引号样式开关（双引号→『』，单引号→「」）。

6. **直角引号样式**（`PunctuationStylePolicy.kt`、`ImeService.kt`）
   - 默认关闭；开启后中文符号页引号键输出 `『』` / `「」`，与既有成对标点策略兼容（`『`→`』`、`「`→`」` 可自动补全/跨过）。

7. **Rust / JNI**
   - vendor `msime-engine/src/lib.rs` 新增 `chaizi_rows(code)` 公共包装；`rust/src/lib.rs` 新增 JNI `Java_com_milanime_NativeBridge_queryChaizi` 与 `chaizi_bridge_tests::queries_common_chaizi_codes`（`nvzi`→好、`huohuohuo`→焱、空串为空）。
   - JNI 边界仍只传 `String` / `String[]` 等基础类型，主线程不新增阻塞调用（拆字查询在面板私有单线程 + 主线程回包）。

## 测试与门禁

- `bash scripts/verify-all.sh`：退出码 0
  - JUnit：**331 tests，0 failures，0 errors**（较 v0.9.231 的 302 新增 29：策略单测、集成守卫、工具栏第 4 中心/命中）
  - Rust 单元测试全部通过（含新增拆字桥接测试）；`scripts/verify-rust-lib.sh` 通过（`libmilanime.so` 8,533,168 B，SHA-256 `ea73672c256d8e10fab074c550ffef7a6a7e69e5c3b5eed03fa352abd5c577cc`）
  - JVM 逻辑自测：41 checks passed
  - Python 工具链单测：70 tests OK
- `bash scripts/check-release-signing.sh` 通过（证书 SHA-256 `e99ca024…cc3ba7`）
- `bash scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk`：**9 项全部 OK**（APK 无任何 `uses-permission`、原生库仅 arm64-v8a、无震动/音效/语音/网络代码残留）
- `aapt2 dump badging`：`versionCode 273` / `versionName 0.9.232`

## Release APK

- 文件：`milanime-v0.9.232.apk`
- 大小：**41,359,644 B**
- SHA-256：`7b28c1c9fdb5dbf2d0c2ee1c5694fa3b6e87f9e88544dd7256192a699f1c3507`（同目录 `milanime-v0.9.232.apk.sha256`）
- 随 GitHub Release `v0.9.232` 上传 APK、`.sha256` 与本审计。

## 本轮未做 / 留待后续（仍属「全拼以外可做项」）

- 剪贴板条目的文本编辑 UI（存储层 `ClipboardStore.updateAt` 已就绪；因 IME 覆盖层不能依赖系统软键盘，需要先设计面板内多行编辑输入）。
- 单手模式 / 顶部数字行 / 候选栏拼音显示位置与字号可调（v0.9.174 曾按用户要求移除字号死控件，需先确认是否重新开放）。
- 底部手势栏、标点锁、本地备份与真机冒烟套件（当前环境无 Android 设备，仅完成 JVM/Rust/源码级门禁）。
- 上游 GPL-3.0 Android Java 源码与未核许可数据仍未复制；拆字表沿用已 vendor 的 MPL-2.0 引擎内表，未新增第三方数据资产。