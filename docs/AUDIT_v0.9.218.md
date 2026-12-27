# v0.9.218 全仓库工程审计与清理

范围：Kotlin 壳层、Rust/JNI 边界、构建与评测脚本、文档/注释漂移；词库算法与 `DICT_VERSION`（2.4.26）不变。
原则：高置信、低风险问题直接修复并验证；涉及删除旧资产/改变外部脚本语义/协议取舍的事项列在文末交用户审核。

## 已修复（高置信）

### Rust / JNI
- 删除已退役的个人短语表残留：`Engine.phrases`、`build_phrase_entries`/`initials_of_key`、`push_sequence_snapshot*`/`remove_candidate_snapshot*`、`set_user_phrases`/`restore_phrases`，以及 JNI `pushSequenceSnapshot`、`probeCorrections`（Kotlin `NativeBridge` external 同步删除）。内置快捷短语只来自词典 `quick_parases` 表；`resetLearning` / `pruneLearning` 不再保存/恢复宿主短语表。`host_smoke` 改为验证 `resetLearning` 后 `yyds → 永远滴神` 内置快捷短语。
- `source_digits`：内部后置模糊层 `CAND_SOURCE_FUZZY_DEFERRED=10` 原被 `.min(9)` 钳成 `'9'`（前缀层）；改为对外归入 `'2'`（模糊层），并修正 `selectSnapshot` 打包格式注释。
- 更新 `lib.rs` 头部导出说明（旧“5 个最小接口/candidates/preedit”已过时）。

### Kotlin 壳层
- `ImeService`：
  - 主线程 JNI 例外只保留纯静态查表的 `NativeBridge.cuoyinHint`（首屏同步提示，不触碰会话），类注释明确写出。
  - `engineInputGeneration`、`learningOn` 加 `@Volatile`；`applyLearningMode` 在主线程先算 `typedAllowed`/`clearCorrection` 再投递引擎线程，避免跨线程读主线程字段。
  - `applyAutocorrectMode` 关闭纠错时的 `NativeBridge.setCorrectionWords("", emptyArray())` 从回调（主线程）移入 `enginePost` 引擎线程块，保持 native 串行契约。
  - `onStartInput` 中 `applyFuzzyMode`/`applyAutocorrectMode` 移到 `inputSessionToken++`、reset/learning 同步之后再调用，避免旧 token 回包被丢弃且重复重建。
  - `applySnapshot` 在清纠错状态/清最近触点之前计算 digest：原顺序导致清状态后下一次同快照 digest 必变、重复走 apply。
  - `captureClipboard`：剪贴板首条文本未变时直接返回，避免每次弹键盘重复写 SharedPreferences 并递增 generation。
  - 删除死代码：`promoteRemembered()`（Rust 已接管记忆提升）、legacy `input.onToolbarListener` 接线及 `Log.d`；修正空格分支缩进错位。
- `CandidateBar`：删除死字段/常量/方法（`chipW/chipH/chipRadius/gridRowH/gridGap/colorGlassShadow/collapsePaint/gridColumns/GRID_COLS/onToolbarListener`）与两处 toolbar 调试 `Log.d`；修正折叠槽位/展开网格/空闲态注释。
- `KeyboardView`：非玻璃静态底图签名加 `baseSigAuto`，修复 `autoCaps` 变化时 Shift 图标缓存不刷新；无障碍 `KEY_ACTION` 标签使用实际 `key.label`；修正底行权重、数字/符号页与玻璃绘制注释。
- `SettingsActivity`：候选个数/键盘高度提示改为现行自适应槽位与 0.92~1.28 四档；按钮改为「恢复默认外观设置」并同步 toast。
- `LocalPredictor.learn`：单上下文裁剪超过 12 条时同步扣减 `pairCount`，修复计数漂移。
- 删除已无生产调用的 `TypedHistory.isPromotable()/Promoted/promote()` 与整个 `CandidateSources.kt`；同步清理 `CandidateSpacing`/`ClipboardPanel`/`NativeInputView`/`ImeInputView`/`SafeInputView` 的 `onToolbarListener` 声明与过时注释；测试 `TypedHistoryTest` 改为 encode/decode 往返测试，两个源码契约测试切片边界改为 `/** 解析 native 打包快照`。

### 脚本
- `verify-all.sh`、`run-eval.sh`、`bench-host.sh`、`perf-regression.sh`、`run-correction-eval.sh` 去除硬编码 `/home/user`：cargo PATH 改用 `$HOME`，JDK 回退使用 `$HOME/.andtools/...`（已设 `JAVA_HOME` 时不覆盖）。
- `verify-all.sh`、`perf-regression.sh` 使用独立 `mktemp -d` + `trap` 临时目录，不再写死 `/tmp/milanime_net_gate.txt`、`/tmp/milanime_lex_reg_gate.txt`、`/tmp/milanime-host-frame-current.json`、`/tmp/milanime-rerank-eval-current.txt`，也不再 `rm -rf /tmp/milanime-bench`；`perf-regression.sh` 缓存临时文件清理后恢复目录 trap。

### 文档
- `README.md`：当前版本更新为 v0.9.218 / versionCode 259；修正“默认 8 候选、三四字固定 5 槽”为现行“最多 8（4~8 可选）、按文字宽度自适应槽位、字号固定 19sp 不压缩”；修正 `KeyHitArea` 残留（最近键命中在 `KeyboardView`）；移除 `CandidateSources.kt`/`merge-rime-ice.py` 现行条目并把旧脚本标注为不参与构建；许可范围从过时的 rime-ice 改为现行 rime-frost/Qwen/wanxiang/中文维基；新增 v0.9.218 变更条目。
- `tools/lexicon/SOURCES.md`：顶部说明从“补充 supplement_common.tsv / audit-dict-coverage.py 写入运行时库”改为现行 `rebuild-lexicon.sh` + `sources.lock.json` + 白霜基线/Qwen 管线，旧审计流程标注仅历史参考；基线条目 commit 修正为 `bd804bd`。
- `BENCHMARK.md`、`OPTIMIZATION_LOG.md`、`OFFLINE_ARCHITECTURE_AUDIT.md`、`MEMORY_BACKGROUND_AUDIT.md`、`PERF_BASELINE.md` 顶部加历史归档说明，避免其中 ONNX/英文校对/滑行/`pushSequenceSnapshot`/个人短语等旧内容被误读为现行能力。

## 验证结果（v0.9.218）

- Rust：`cargo test --offline` 29 目标共 **158 项**全过（删除 2 项随死函数移除）；`host_smoke` 实跑通过（含 `resetLearning=true`、`yyds → 永远滴神`）。
- Android：`:app:testDebugUnitTest` **280 项**全过（较 286 减少 6 项已退役记忆提升测试）。
- Python：`unittest discover -s tools` **69 项**全过。
- `bash scripts/verify-all.sh` 全项 OK（零网络门禁、JNI 声明/导出对齐、Backdrop/Insets/内联建议/hintLocales/Seq2Seq 接线、词典清单、依赖来源、Qwen 管线指纹、词库回归门禁、Rust 指纹、Rust 单测、JVM 自测 41 项、Python 单测）。
- `scripts/check-privacy.sh` **9 项**全 OK；`apksigner` v2/v3 通过，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`（最早 debug 证书）。
- 产物：`libmilanime.so` 8,532,656 B / SHA-256 `5c170a23bfac2d6212a98b1f50c8eb953cb261084983599d150a66f2ecb957de`；Release APK `milanime-v0.9.218.apk` 42,198,677 B / SHA-256 `e057259514fdd9dc86b08f82b010fb6a8494fe812b04de66bced9552cdac6d6c`。
- 词库：算法与产物不变（DATA_VERSION 2.4.26，414,745 条，`.qj` 19,214,684 B / SHA-256 `334c7cafe93638153e494cdca47087168f34cefcddab614885bf32ab5cc8ed6e`）。

## 待用户审核 / 未改项

1. **遗留脚本处置**：`scripts/build-english-tail-index.py`（英文能力已删）、`tools/lexicon/gen_english_common.py`（生成已删除的 `EnglishCommonWords.kt`）、`scripts/merge-rime-ice.py`（rime-ice 不再是词源且直接改运行时 `msime-pinyin.db`）、`scripts/merge-common-lexicon.py`（旧 `project_auto_weight` 公式、直接写旧库）、`scripts/audit-dict-coverage.py`（旧 revision 2.0.47、审计旧壳库）。当前只在 README 标注为“旧遗留脚本，不参与当前构建”。是直接删除、移入 `archive/`，还是保留？其中后两个仍被 `SOURCES.md` 历史章节和许可说明提及。
2. **历史日志**：`BENCHMARK.md`、`OPTIMIZATION_LOG.md`、`OFFLINE_ARCHITECTURE_AUDIT.md`、`MEMORY_BACKGROUND_AUDIT.md`、`PERF_BASELINE.md` 以及 `docs/AUDIT_v0.9.2xx.md`、`README.md` 里的历史 changelog 条目仍含旧实现描述（如“保留个人短语”、`CandidateSources`、8 列固定等）。本次仅给五份旧文档加历史归档 banner，历史 changelog 保持只追加不改写。是否要统一继续保留，还是压缩旧日志？
3. **主线程唯一 JNI 例外 `cuoyinHint`**：为了首屏同步显示错音提示仍留在主线程（纯静态 HashMap 查表、不触碰会话）。若要求“主线程零 JNI”，需把提示并入快照或由引擎线程缓存，会涉及首屏时序/协议改动。
4. **JNI 快照的 `sources` 字段已无消费者**：Kotlin 删除 `CandidateSources.kt` 后不再读取 sources 字符串，但 Rust 每键仍构造并传一次与候选等长的数字串。可以后续做协议清理（同步改 Kotlin/Rust/相关单测）；本次仅修正了 10 的映射语义，未删字段以免扩大协议改动面。
5. **Qwen 管线 stage lock**：`tools/lexicon/build_qwen_pipeline.py` 的临时 `stage_lock` 写在 `tools/lexicon/.tmp-qwen-pipeline-*.lock.json`（`finally` 会删除，仅进程被强杀可能残留）；因 `load_source_lock` 按 lock 文件位置向上两级解析 ROOT，直接挪到临时目录会破坏相对路径。可在 `load_source_lock` 增加显式 root 参数后再迁移。
6. **`update_upstream_lexicon.py --check-only` 汇出语义**：当前无论是否有更新都 `return 0`（日志区分“有上游更新可用/已是最新”）。若要用于定时监控/CI 预警，可改成“有更新返回非零（如 2）”；需要确认是否会影响现有调用约定。
7. **`msime-english.db` 壳资产**：英文能力已移除，但引擎初始化仍强依赖该文件，当前仅作为运行时占位资产随包（28,672 B，由 manifest 管理）。是否推动上游引擎去掉该初始化依赖后再移除资产？
