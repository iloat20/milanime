# v0.9.231 变更记录：学习水杉输入法 0.11.0 全部建议落地

范围：接续《水杉输入法 Android 0.11.0 深度研究报告》（`docs/RESEARCH_MSIME_0.11.0.md`），将报告列出的 P0/P1/P2 建议全部实现并完成全量验证。`versionCode 272` / `versionName 0.9.231`，`DICT_VERSION` 保持 **2.4.33**，词库与整句/上下文/重排模型资产未变；release 继续沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、上游建议与落地对照

| 报告建议 | 本版落地 | 默认行为 |
|---|---|---|
| P0 智能标点上下文 | 新增纯 Kotlin `PunctuationPolicy`，`ImeService.commitPunctuation` 读取光标前 1 个码点：中文空闲且前一个字符是 ASCII 数字/字母时，`,` `.` `:` 输出半角（`3.14`、`12:30`、`v1.2`、`name@gmail.com`）；`! ? ;` 及其他标点仍走中文映射；设置页「标点」可关闭 | 开启 |
| P0 模糊音整词排序修复 | `rust/src/engine.rs`：`snapshot_of_into.top_strong_weight` 与 `defer_fuzzy_when_exact.first_strong` 不再把完整合法拼音下的 `CAND_SOURCE_CORRECTION` 当作强候选；输入本身像错拼（不完整/重复字母，如 `sahng`）时保留纠错强候选，避免真正纠错被模糊词淹没 | 引擎内置 |
| P0 回归评测样本 | 新增 `eval/zh_msime_0_11_regressions.tsv`（12 例：8 个 `星期X`、`woyijin`、`sgis/xhif/vunz`），接入 `scripts/run-eval.sh`，输出 `eval_report_msime_regressions*.txt` | 固定评测集 |
| P1 学习使用频次缓存索引 | `rust/src/engine/usage_store.rs` 新增 `idx_candidate_usage_counts_use (use_count DESC, updated_at DESC) WHERE use_count > 0` 部分索引；旧库在首次启动载入时自动 `CREATE INDEX IF NOT EXISTS` 迁移 | 引擎内置 |
| P1 重复标点转中文 | 新增 `RepeatPunctuationPolicy`：智能标点输出半角 `, . :` 后 2 秒内再次按同一键，且无组字/无候选/会话一致/光标前仍是该半角字符时，删除并改回中文 `，。：` | 跟随智能标点开关 |
| P1 成对标点自动闭合与跨过 | 新增 `PairedPunctuationPolicy`：中文模式补全 `（）《》〈〉【】「」『』〖〗“”‘’`；最多 16 层栈按输入会话隔离；再按对应闭合符号且光标后仍是刚补的符号时批量编辑跨过；光标移走/退格/切换输入框/读不到后文清栈并照常输入 | 关闭（实验灰度） |
| P2 空格转换补齐 | `SpaceConvertPolicy` 增加 `、` 与 `「」『』〖〗〈〉` 映射；`、` 转 `,` 不补空格 | 沿用 `spaceConvertEnabled` 开关（关闭） |
| P2 中文双击空格补句号 | 新增 `DoubleSpacePolicy`：空闲 500ms 内两次空格且前文为「非空白/非控制字符 + 半角空格」时删除空格并写回 `。`；英文始终 `. `；组字/空格转换/行首/切框/真实光标移动/退格/其他上屏都会清除 | 中文关闭；英文始终启用 |

## 二、主要修改文件

1. 新增纯策略与单测：
   - `app/src/main/java/com/milanime/PunctuationPolicy.kt`（5 项单测）
   - `app/src/main/java/com/milanime/DoubleSpacePolicy.kt`（3 项单测）
   - `app/src/main/java/com/milanime/RepeatPunctuationPolicy.kt`（3 项单测）
   - `app/src/main/java/com/milanime/PairedPunctuationPolicy.kt`（5 项单测）
   - `SpaceConvertPolicy.kt` / `SpaceConvertPolicyTest.kt` 补齐顿号、直角/方头引号映射与不补空格断言。
2. `Prefs.kt`：新增 `smart_punctuation_enabled`（默认 `true`）、`double_space_period_enabled`（默认 `false`）、`paired_punctuation_enabled`（默认 `false`）及读写函数。
3. `SettingsActivity.kt`：「标点」区新增三个开关与说明（智能标点默认开、中文双击空格补句号默认关、成对标点自动补全默认关），空格转换开关与文案同步补齐映射范围。
4. `ImeService.kt`：
   - `onKey` 顶部统一清理与识别；重复标点入口先于普通标点映射；
   - 空格分支统一走 `DoubleSpacePolicy`，保留组字首选与空格转换优先；任何 `commitText`/退格/切框/切语言/真实光标移动都清除 `lastSpaceAt`，避免跨输入框误触发；中文双击空格删除后同步 `lastSelStart` 与 `contextHistory`；
   - `commitPunctuation` 优先级：成对闭合跨过 → 智能标点上下文 → 成对打开自动补后半 → 普通映射；智能标点提交后 arm 2 秒重复标点快照；
   - 新增 `commitSmartAsciiPunctuation`、`tryRepeatPunctuation`、`appendPairedClosing`、`stepOverPairedClosing`、`readTextBeforeCursor`、`readTextAfterCursor`；`mapEnglishPunctuation` 补齐 `「」『』〖〗〈〉`；
   - 成对后半个位于光标右侧，不写入 `contextHistory`；跨过后才补记并同步重排上下文。
5. `rust/src/engine.rs`：完整合法拼音下 `CORRECTION` 退出强候选，输入疑似错拼时保留；新增单测 `fuzzy_whole_word_is_not_deferred_by_correction_only`。
6. `rust/src/engine/usage_store.rs`：新增 `ensure_usage_index`，建表与启动载入均幂等补建部分索引；新增旧库迁移测试 `usage_cache_load_migrates_old_table_to_use_count_index`。
7. `scripts/run-eval.sh`、`.gitignore`：接入水杉回归样本并忽略生成的 `eval_report_msime_*.txt`；`README.md` 更新版本、能力表与 v0.9.231 日志。
8. 文档：`docs/RESEARCH_MSIME_0.11.0.md`（上一轮研究报告）随本版一并入库；新增本审计 `docs/AUDIT_v0.9.231.md`。

## 三、验证结果

- Android：`:app:testDebugUnitTest` **302 项**全部通过（原 286 + 新增 16）；`:app:assembleRelease` 成功。
- Rust：`cargo test --offline` **165 项**全部通过（原 163 + 新增 2）；既有集成测试 `incomplete_prefix_plus_trailing_syllable_expands_to_two_char_words` 的 `sahng → 上` 纠错保留通过。
- 离线评测（`bash scripts/run-eval.sh`）：
  - `eval_baseline`：Top1/Top5/Top8 = `42/47/47`（与基线持平）；
  - `eval_engine`：rerank on/off 均 `51/53/53`（与基线持平）；on p50≈9.9 ms、p95≈57.8 ms（主机测量）；
  - 水杉 0.11.0 回归集（12 例）：Top1 `8/12`、Top5 `12/12`、Top8 `12/12`；其中 `fuzzy_ring` 5/8 首选（`xinqiyi/xinqisan/xinqisi/xinqiliu/xinqiwu` 首选，`xinqitian/xinqiri/xinqier` 居第 2、Top5 内），`woyijin` 首选，`sgis/vunz` 首选、`xhif` 第 4（Top5）。
  - 说明：`xinqitian`（星期提案在前）、`xinqiri`（星期六在前）、`xinqier`（心气儿在前）是报告 4.3 已记录的残留项，需要继续拆解候选来源，本版未凭猜测加规则；评测集如实保留，升级 vendor 时可防漂移。
- 门禁：`scripts/verify-all.sh` 全部 **OK**（零网络/遥测/广告、零业务权限、JNI 对齐、词典清单指纹、依赖与 Qwen 管线、词库回归门禁、Rust 指纹、Rust/JVM/Python 单测）；JVM 逻辑自测 **41** 项；Python 工具链 **70** 项。
- 签名与隐私：`scripts/check-release-signing.sh` 通过；`scripts/check-privacy.sh` **9 项 OK**（APK 未声明任何权限、原生库仅 arm64-v8a）；`apksigner` 校验通过，证书 SHA-256 `e99ca024…cc3ba7`；`aapt2` 显示 `versionCode 272 / versionName 0.9.231`。
- 资产指纹：`libmilanime.so` 8,531,120 B / SHA-256 `4a9345c9519ad0484f3ce3d64b2c59276c732e2246fe6d3019611ce8f7833a6b`；`msime-pinyin.qj` 19,229,752 B / SHA-256 `6913bb494ffdda4730564a8af724fec1cac81b30808b59365089d44ab85b7e3a`（META 2.4.33）；`msime-contextlm.bin` 921,440 B / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`。

## 四、资产与产物

- Release APK：**41,340,756 B** / SHA-256 `9675fc63fbea5442307cc410631233b1c4f7a090ad0c9a78516e70b97969f8aa`（`versionCode 272` / `versionName 0.9.231`）。
- 交付文件：`milanime-v0.9.231.apk`、`milanime-v0.9.231.apk.sha256`；随 GitHub Release `v0.9.231` 上传 APK、校验文件与本审计。