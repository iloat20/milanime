# v0.9.209 全仓库工程审计记录

审计范围：`app/`（Kotlin/资源/Manifest/Gradle）、`rust/`（JNI 边界与引擎入口）、`scripts/`、`tools/`、`README.md`、`THIRD_PARTY_NOTICES/`、许可资产清单。只读检查 + Lint + 静态构建基线后，对高置信缺陷直接修复；需要产品决策或涉及历史归档的项只列出，不擅自改动。

## 一、已修复（有把握、可回归验证）

1. **玻璃偏好广播在 Android 13+ 实际注册失败**
   - `ImeService.onCreate()` 原来用两参 `registerReceiver()`；targetSdk 37 下 Android 13+ 要求显式 `RECEIVER_NOT_EXPORTED/RECEIVER_EXPORTED`，抛出的异常被 `catch` 吞掉，导致 `ACTION_GLASS_PREFS_CHANGED` 接收器从未注册，设置页调透明度/模糊不会即时生效。
   - 现按 `Build.VERSION.SDK_INT >= TIRAMISU` 走三参 `RECEIVER_NOT_EXPORTED`，旧系统保留两参；Lint 的 `UnspecifiedRegisterReceiverFlag` 用局部 `@SuppressLint` 标注（静态检查无法理解 SDK 分支）。
2. **设置页「恢复默认设置」不通知已弹出的键盘**
   - `SettingsActivity` 重置外观后只 `recreate()` 设置页；现在调用统一的 `ACTION_GLASS_PREFS_CHANGED` 广播常量通知服务刷新。
3. **`CrashJournal.diagText` 无 API 版本保护的 `Application.getProcessName()`**
   - 改为 `SDK_INT >= P` 分支，消除 Lint `NewApi` 并避免低版本链接错误。
4. **`GlassPerfBridge.reset()` 复位档位不通知监听者**
   - 隐藏窗口时从降级档复位到 NORMAL 但未触发 `notifyChanged()`，已登记视图可能保留旧档 RenderEffect 到下次弹出；现在档位变化时通知重放。
5. **安全兜底键盘 `SafeInputView` 的 Shift 实际输出小写**
   - 原来标签大写、传入 `onKey` 的 value 仍小写；现在 value 与标签一致，按 Shift 立即重绘，字母上屏后一次性复位为小写；同时移除向服务发送无处理的 `KEY_SHIFT` 回调（服务此前只记「未知按键」）。
6. **组字中选首选后按标点/符号，候选栏残留过期剩余拼音**
   - `commitAuxiliaryText()` 在 `selectSnapshot` 仍有剩余字母（`s[1]=="1"`）时已于引擎任务内 `reset()` 丢弃剩余组字，却仍把带剩余组字的旧快照 `applySnapshot(s, 1)` 回写候选栏；现在该分支与失败分支都立即清空预编辑/候选展示。
7. **评测/基准脚本与产品路径不一致**
   - `scripts/run-eval.sh` 的 `eval_engine` 改为 `"$mode" 0 1`（`idle=1`，85ms 防抖 + 20ms `poll_rescoring()`，与真机一致）；显式注释 `eval_snapshots` 是固定导出即时快照的逐字节对比基线；移除未使用的 `probe` 词典副本与 `eval_probe_batch` 构建；多 example 构建加 `CARGO_BUILD_JOBS=1`，避免 LTO 并行链接在小内存机器上抖动。
   - `scripts/bench-host.sh` 原来只复制 5 个旧资产（缺 `.qj`/nextword/contextlm/rerank 等），已改为整目录复制 `assets/dict/`。
   - `scripts/perf-regression.sh` 原来复用固定 `/tmp/rerank_data.tsv`（陈旧数据可能污染回归），改为每次 `mktemp` 新文件。
8. **死代码与不可达功能清理**
   - 删除仅被旧单测引用、生产无任何调用的 `ActionCommitPolicy.kt` 及其测试（已被 `ActionKeyCommitPolicy` 取代）。
   - 删除不可达的表情页（`emojiRows`/`PAGE_EMOJI`/`emoji:` 处理分支）、无发送源的 `KEY_NUM_DOT` 常量与处理分支；同步更新 `KeyPreviewPolicy`、`RedrawCoalescingSourceTest` 约束与单测。
   - 移除未引用的 `R.string.app_name_en`。
9. **文案/文档/许可漂移**
   - `about_license` 由过时的「水杉输入法数据包 2.0.41 / MPL-2.0」改为实际来源：白霜拼音 rime-frost（GPL-3.0）、chinese-xinhua/ECDICT（MIT）、行政区划（WTFPL）、CC BY-SA 4.0 整句模型、CC BY 4.0 搭配模型。
   - `THIRD_PARTY_NOTICES/README.md` 删除不存在的 `msime-engine-dictionary-NOTICE.md` 引用，修正 TensorFlow Lite `2.16.1 → 2.17.0` 并列出实际许可文件。
   - `README.md` 修正目录树中已删除的 `BlurRefreshPolicy.kt`、不存在的 `export_proofreader_weights.py`/`train_proofreader_onnx.py`、错误的 `sources/base-rime-frost-e69c8d9.db.gz` 路径及 DATA_VERSION。
   - 修正 `ClipboardPanel`/`ClipPanelPolicy`（透明底→自绘不透明底）、`CandidateBar`（工具栏无表情）、`ImeService`（英文候选已移除）等过时注释。

## 二、验证结果

- `./gradlew :app:testDebugUnitTest :app:assembleRelease`：通过；Android 单测 **284 项**全部通过（减少的 11 项来自删除的死策略测试和 1 项表情页断言）。
- `./gradlew :app:lintRelease`：**0 error / 25 warning**（修复前 2 error / 26 warning）。
- `bash scripts/verify-all.sh`：14 项全部 OK（零网络、零权限、JNI 对齐、SDK 37.2 Backdrop/Insets、内联建议、hintLocales、Seq2Seq 模型、词典清单 11 文件、`.so` 源码指纹、Rust 29 个测试目标共 **157 项**、JVM 自测 **41 项**）。
- `bash scripts/check-privacy.sh app-release.apk`：9 项全部 OK（APK 零权限、仅 arm64-v8a）。
- `python3 tools/check_dict_manifest.py`：11 个文件大小 + SHA-256 一致。
- Python 工具单测：**49 项 OK**。
- Release APK：**41,985,574 B**，versionCode 250 / versionName 0.9.209，SHA-256 `c1b95416d7d294667fe67dd4905df1b88efc136af145710cf02fca5e0db48afe`；签名证书沿用既有发布密钥（与 v0.9.208 一致，SHA-256 `e99ca024...ba7`）。

## 三、留给你过目的项目（未擅自改）

1. **数字键盘没有小数点键**：旧代码有 `KEY_NUM_DOT` 处理但没有任何键会发送它，普通数字页底行 3 列几何被 `NumericKeypadPolicy` 严格约束且已有单测；本次只删了不可达分支。纯数字输入框目前无法直接输入 `.`（需去符号页也没有），是否新增小数点键需要重排底行几何，属于产品决策。
2. **`DictInstaller.isInstalled()` 每次服务启动全量 SHA-256 校验约 53 MB 运行时资产**（`initWorker` 后台线程）：这是防篡改/防损坏的有意设计，但会带来冷启动 I/O 成本；是否改为按文件 mtime/size + `.verified` 戳缓存校验结果（需权衡安全）由你决定。
3. **`EngineExecutor` 有界队列满时在主线程阻塞等待空位**：这是明确的背压设计，可避免丢弃按键，但在极端卡顿（大量积压任务）时存在 ANR 风险；是否改为超时放弃/异步降级需产品权衡，未动。
4. **`NativeBackdrop.applyLiquidGlass()` 缓存 `view.width/height` 构建 shader**：候选栏展开/收起或旋转导致视图尺寸变化时，若没有重新 `applyLiquidGlass`，液态透镜坐标可能仍用旧尺寸（无法在本 VM 真机验证，仅列出）。
5. **候选中「长按隐藏/不再推荐」链路已退役一半**：`CandidateBar`/`ImeInputView` 还保留 `onCandidateLongPressListener` 与长按检测，`ImeService` 从未赋值；`hiddenWords` 兼容代码仍在读取旧持久化表。属于可继续清理的残留，但涉及行为删除与否，先列出。
6. **`eval/` 97 个被跟踪历史报告/快照、`archive/english_v0.9.96/`、`docs/superpowers/plans/` 约 2.1 MB 历史资料**：是否删除归档或迁移到独立 tag/分支需要你拍板，本次未删。
7. **`perf-regression.sh` 每次重建 600 条 rerank 数据集**：确保不读到陈旧 `/tmp/rerank_data.tsv`，但重复运行会慢；若要提速可增加按引擎源码指纹命名的缓存文件。
8. **`scripts/bench-host.sh` 依赖已预构建的 release example**：脚本本身不负责构建（缺少二进制时提示手工 `cargo build --release --example host_bench`）；可以考虑让它自动构建，避免新环境首次直接失败。
9. **Lint 剩余 25 条 warning**：主要是 LiteRT 传递依赖中 x86_64 原生库 16 KB 对齐提示（APK 只打包 arm64，实际无影响）、`SetTextI18n` 字符串拼接、`Gravity.LEFT`、废弃内部 inset 资源名、`Prefs` 中两处同步 `commit()`（设置页滑杆提交在滑动结束时调用，影响很小）等；不涉功能阻塞。
10. **发布证书 DN 仍为 `CN=Android Debug`**（别名 `androiddebugkey`）：这是沿用 v0.9.123 以来用于保证覆盖安装的既有密钥，未更换；若后续要换成正式 DN 证书需让用户卸载重装或保留当前密钥。
11. **`.android.enableResourceOptimizations=false` / `android.r8.optimizedResourceShrinking=false`** 在 Gradle 中已标记 deprecated（Gradle warning），暂不影响构建；待确认是否与现有资源缩减行为绑定后再清理。
12. **CI 工作流未在本机实跑**（本地无 GitHub Actions runner）；本地门禁命令已全部等价通过。