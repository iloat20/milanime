# v0.9.280 审计：外部黑盒测试缺陷修复（P0 崩溃 / P1 密码隐私 / P2 设置搜索与邮箱输入）

## 动机
依据《米兰键盘 v0.9.279 外部黑盒测试报告》确认的缺陷进行定向修复，不改动依赖白名单、不新增库、
不新增业务权限，保持完全离线与仅全拼 26 键。

## 修复

### 1. P0 空闲态点击候选栏/工具栏空白导致进程崩溃
- 根因：`CandidateBar.onTouchEvent` 在空闲态（无预编辑/无候选）且未命中工具图标时继续执行
  `rowPos` → `activeWindowSlots()` → `effectiveSlotCount()` → `CandidateSpacing.slotCountForWidthsRange()`；
  候选宽度数组为空时 `coerceAtLeast(1)` 把上界抬成 1 后访问 `widthsPx[0]`，抛
  `ArrayIndexOutOfBoundsException: length=0; index=0`。真实键盘工具栏空白与设置页「键盘自检」内嵌预览走同一路径。
- 修复：
  - `CandidateSpacing.slotCountForWidthsRange` 入口对空数组 / count<=0 / limit<=0 直接返回 1，并去掉 `coerceAtLeast(1)`。
  - `CandidateBar.onTouchEvent` 空闲态工具图标命中逻辑之后增加 `if (isIdle()) return true`，空白点击直接消费事件。
- 回归：`CandidateSpacingEmptyGuardTest`（空数组、0/负 count、limit=0、正常宽度）。

### 2. P1 密码框中文模式显示拼音预编辑与中文候选
- 根因：`SensitiveInputPolicy.isSensitive` 只关闭学习/联想/剪贴板采集，没有把密码输入框切换为英文直输。
- 修复：新增 `EditorTypePolicy`（纯 Kotlin）；`SensitiveInputPolicy.isPasswordField` 抽出公开判定；
  `ImeInputSessionController.enforceEditorPolicy` 在 `onStartInput` 与 `onStartInputView` 对密码/邮箱/URI/
  `FORCE_ASCII` 强制英文直输，记住进入前语言并在离开后恢复；`ImeService` 暴露 `asciiLocked`，
  `ImeActionController.toggleLanguage` 在锁定时忽略中英切换；强制英文框不展示拼音预编辑/中文候选。
  保持既有 `HintLocalePolicy` 契约：应用显式中文 `hintLocales` 对邮箱/URI/FORCE_ASCII 优先，密码类安全优先始终强制英文。

### 3. P2 设置页搜索只输入不定位
- 根因：`SettingsActivity` 构建 `searchEntries` 时把 `searchBox` 自身也收录，搜索框 hint 含
  「剪贴板 / 模糊 / 高度 / 邮箱」示例词，搜索时 `SettingsSearchPolicy.firstMatch` 命中搜索框自身（下标 0），
  滚动目标是已在顶部的搜索框，看起来没有跳转。
- 修复：`searchEntries` 构建时排除 `searchBox` 自身；`afterTextChanged` 在 IME 组字中出现 composing span 时跳过，
  避免输入拼音中间态触发误定位/「未找到」提示，选词上屏后再定位；`SettingsSearchPolicy.bestMatch` 两级匹配，
  优先设置项可见标题，仅标题未命中才降级到折叠说明/无障碍描述，避免「剪贴板」先定位到诊断说明里提到剪贴板的条目。

### 4. P2 邮箱框未自动切英文且首字母自动大写
- 根因：`applyHintedLanguage` 只在 `onStartInput` 且 `restarting=false` 时调用；`updateAutoCaps` 未判断输入框类型。
- 修复：`onStartInputView(info)` 再次调用 `enforceEditorPolicy(info)`，解决从普通框切到邮箱框时仍保持中文的问题；
  `updateAutoCaps` 增加 `EditorTypePolicy.allowAutoCapitalize(currentInputType, currentImeOptions)`，
  邮箱/URI/密码/数字输入框关闭英文句首自动大写。
- 回归：`EditorTypePolicyTest`（密码/邮箱/URI/FORCE_ASCII、普通文本、显式中文 hint、自动大写矩阵）。

### 5. CI 修复：仓库大资产包随词典版本刷新
- 根因：v0.9.266 仓库瘦身后，CI 通过 `scripts/fetch-repo-assets.sh` 下载固定 `v0.9.266` 资产包；
  v0.9.279 重建 `DICT_VERSION 2.4.39` 后，旧包内 `msime-pinyin.qj` / `msime-nextword.bin` 等与仓库
  `dict_manifest.json` 指纹失配，CI `testDebugUnitTest` 中 3 项指纹测试失败（`DictAssetIntegrityTest`、
  `EngineOrderingTest`、`ReleasePackagingContractTest`）。
- 修复：以当前 v0.9.280 工作区同 66 个路径重建 `milanime-repo-assets-v0.9.280.tar.gz`（90 MB，
  SHA-256 `55db4af12f48669a77b84ed0564ac342e0b645b4c7a885eb0c68238ae156aa70`）并上传到 v0.9.280 Release；
  `scripts/fetch-repo-assets.sh` 改为下载 v0.9.280 资产包并校验新 SHA-256。

## 验证
- JVM 单测：`CandidateSpacingEmptyGuardTest`、`EditorTypePolicyTest`、既有 `SensitiveInputPolicyTest` 等。
- 全量门禁：`scripts/verify-all.sh`。
- 外部黑盒回归：Android 14（API34）x86_64 模拟器安装 release APK，复测空闲工具栏/设置自检预览空白点击、
  密码框输入 abc、邮箱框输入 test、设置搜索「剪贴板」自动定位、离开强制英文框恢复中文与基础输入回归。
