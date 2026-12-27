# v0.9.219 审计处理记录：7 项待审项全部落地

范围：按用户对 `docs/AUDIT_v0.9.218.md` 待审清单的逐项指令（1 删去、2 压缩、3 零 JNI、4 清理、5 迁移、6 确认、7 去掉）修复并全量验证；`versionCode 260` / `versionName 0.9.219`，`DICT_VERSION 2.4.27`（词条 414,745 不变），沿用最早 debug 证书。

## 一、逐项结果

1. **删去遗留脚本（#1）**：删除 `scripts/build-english-tail-index.py`、`scripts/merge-rime-ice.py`、`scripts/merge-common-lexicon.py`、`scripts/audit-dict-coverage.py`、`tools/lexicon/gen_english_common.py` 与 `tools/build_english_shell_db.py`；同步清理 `README.md`、`tools/lexicon/SOURCES.md`、`COVERAGE_REPORT.md`、`build_benchmark.py`、`supplement_common.tsv`、`rebuild-lexicon.sh` 与许可说明中的活跃引用（历史出处注明“已删除，查 git”）。
2. **压缩历史日志（#2）**：
   - 根目录五份长文档压缩为 10–16 行现行指针：`BENCHMARK.md`、`PERF_BASELINE.md`、`OFFLINE_ARCHITECTURE_AUDIT.md`、`MEMORY_BACKGROUND_AUDIT.md`、`OPTIMIZATION_LOG.md`（合计约 584 行 → 58 行）。
   - `README.md` 的历史 changelog 从约 110 行压缩为近期版本表（保留 v0.9.219/218/217/216/215/214/213 与 209–212 摘要），并同步当前版本/资产/移除项与设计约束；总行数 253 → 145。
   - `tools/lexicon/SOURCES.md` 388 → 71 行、`COVERAGE_REPORT.md` 140 → 11 行；旧 `docs/AUDIT_v0.9.209/211/212/213/214/215/216/217.md` 合并为 `docs/AUDIT_ARCHIVE_v0.9.209-217.md`；旧根目录三份 review（598 行）归档为 `docs/REVIEW_ARCHIVE_v0.9.84-85.md`；旧 `rust/PERF_V0984/0985/0986`、`INPUTX_EVAL_V0984`、`CORRECTION_REGRESSION_V0985`（773 行）归档为 `rust/PERF_HISTORY.md`。
   - 本轮文档净删除约 3,600 行（保留 git 历史可溯源）。
3. **零主线程 JNI（#3）**：
   - `rust/src/lib.rs` 删除 `Java_com_milanime_NativeBridge_cuoyinHint` 与 `source_digits()`；新增 `snapshot_hint(&UiSnapshot)`（仅组字态且有候选时查 `cuoyin::hint_for(preedit, first_candidate)`）；`snapshotToArray` / `selectResultToArray` 第 4 槽改为 `hint`（数组长度仍 4+候选 / 5+候选）。
   - `NativeBridge.kt` 删除 `external fun cuoyinHint`；`ImeService.presentComposingCandidates` 接收 `hint` 参数并删除主线程 JNI 调用，`applySnapshot` 读 `s[idx+3]` 传入。
   - JNI 导出由 27 → 24 个（与 `NativeBridge` external 声明一一对齐）。
4. **清理快照 sources 字段（#4）**：`sources` 字符串不再跨 JNI 传输，Kotlin 侧已无消费者；同步更新 `NativeBridge` / `ImeService` 协议注释与 `CandidateCap40ProtocolTest`（新增断言：无 `sourceDigits`/`cuoyinHint`/`source_digits`，Rust 含 `snapshot_hint` 且 hint 槽被解析）。
5. **迁移 Qwen 管线 stage lock（#5）**：`tools/lexicon_clean.py::load_source_lock(path, root=None)` 支持显式解析根目录；`tools/build_clean_lexicon.py` 新增 `--root`；`tools/lexicon/build_qwen_pipeline.py` 将 stage lock 从 `tools/lexicon/.tmp-qwen-pipeline-*.lock.json` 迁到工作目录 `work/sources.lock.json` 并显式传 `--root ROOT`，结束清理；新增 Python 单测 `test_source_lock_explicit_root_allows_stage_lock_outside_repo`。
6. **`--check-only` 退出码确认（#6）**：`tools/update_upstream_lexicon.py --check-only` 有上游更新返回 `2`、已最新返回 `0`；用法注释与 README/SOURCES 同步；当前无脚本以 `set -e` 直接调用该检查模式，无回归。
7. **去掉 `msime-english.db`（#7）**：
   - 删除随包资产 `app/src/main/assets/dict/msime-english.db`（28,672 B）与 `msime-scowl_Copyright.txt`（4,028 B），重新生成 `dict_manifest.json` / `DictManifestData.kt`（9 个运行时资产 + manifest）。
   - vendor 新增可选英文库路径：`prepare_runtime_paths_without_english`（`require_english=false`，`english_required` 按需计算）、`replay_without_english`（`replay_with` 英文库改 `Option<&Path>`，无英文库时跳过 schema/attach 与 `english` 日志操作）、`reset_learned_data_without_english`；原函数保持上游语义。
   - `rust/src/engine.rs` 的 `prepare()` / `init()` / `reset_learning()` 改用 `*_without_english`；`rust/tests` 4 个集成测试改用新入口；`LearningStorageTest` 测试文件名改为 `msime-nextword.bin`。
   - `DictInstaller` 新增 `OBSOLETE_ASSET_FILES`，安装时清理旧 `filesDir/dict` 残留；`DICT_VERSION` 2.4.26→2.4.27 触发一次重装以完成清理（词条/权重零变化，diff/regression gate 0 差异）。
   - 确认 APK 内已无 `msime-english.db` / `msime-scowl_Copyright.txt`。

## 二、资产与产物

- `libmilanime.so`：**8,531,376 B** / SHA-256 `2d5f35ca3e735d7fd0ee1a642c829162b52c7ccb6a2e1936891b0178881c573d`
- 词库 2.4.27（414,745 条，单字 3,726 / 多字 411,019）：
  - `msime-pinyin.qj` 19,214,684 B / SHA-256 `6f4959d3b31f7aee1a5e37c7c8e4637889f90adbe4d093b617072cd29f5f4250`
  - `msime-pinyin.db` 2,338,816 B / SHA-256 `c7b5ac1bf0801ee6d31fe67f7645aa6b41aee951e34b30580aaabaefafed00ba`
  - `tools/lexicon/msime-pinyin.full.db.gz` 13,474,974 B / SHA-256 `7b8b1ad68cb0d41dfc3342ae75c12ec62daaeb17d62370a8d5129e807d05f61a`
  - `dict_manifest.json` 1,500 B / SHA-256 `e3c1f6a49352d615e3aa99e11654575e45bbbc790eb1843525bf01ab85264c01`
  - NWX1 / contextlm / rerank / 句模型 / `.gram` 字节不变；diff gate 与 regression gate 全部 PASS（Top1 950/1000、Top5/Top8 1000、noise@8 0、生僻字率 0.0304、生存集 8/8、同音保护 8/8、Top1 位移 0）。
- Release APK：**42,192,264 B** / SHA-256 `f7c98ea1e40da3f075386efbcd78a596ff3e56e982423235b5bfa416c76c313c`（`versionCode 260` / `versionName 0.9.219`）。

## 三、验证

- Rust：`cargo test --offline` 全量 **158 项**通过（含 4 个集成测试改用可选英文库入口）。
- Python：`python3 -m unittest discover -s tools -p 'test_*.py'` **70 项**通过；`check_dict_manifest.py` 一致；`check_qwen_calibration.py` 指纹校验通过（已用缓存 Qwen 资产重跑 `build_qwen_pipeline.py --write` 刷新脚本指纹，v8~v12 产物与报告一致）。
- Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功。
- JVM 自测：`run-selftest.sh` **41 项**通过。
- `scripts/verify-all.sh`：全部 OK（零网络/权限门禁、JNI 24 导出一一对应、词典单一真源、依赖来源、Qwen 管线、词库回归、Rust 源码指纹、Rust/Python/JVM 测试）。
- 隐私体检 `check-privacy.sh`：9 项全部 OK；APK 内仅 arm64-v8a、零权限、无英文库资产。
- 签名：v2+v3 有效，证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`（`C=US, O=Android, CN=Android Debug`），沿用最早证书。

## 四、遗留

- 无已知未处理项。真机 TalkBack 完整走查与 Android 17 QPR2 展开候选视觉验收仍受限于无连接设备（沿用 v0.9.218 记录）。
