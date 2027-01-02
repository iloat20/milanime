# v0.9.287 审计收尾：未用技术、工作流异常与冲突修复

## 1. 背景

v0.9.286 之后对仓库做了只读静态审计，结论是显式 Gradle/Rust/Python 依赖均在用，但存在一处运行时空转与多处工作流异常/文档冲突。本版本按优先级完成修复，不改变任何用户可见的排序语义，词库仍为 `DICT_VERSION` 2.4.39。

## 2. Rust 引擎收窄启用方案

- **问题**：`rust/src/engine.rs` 建会话时未覆盖 `SessionOptions::enabled_schemes`，引擎默认 `SchemeSet::ALL`，会构造全拼、双拼、五笔、日文四个 provider。双拼会再次打开 `msime-pinyin.db` 并预热 n-gram，五笔也会打开主词库；Android 端只使用 26 键全拼与九宫格数字页，没有这些方案的入口。
- **修复**：新增 `product_enabled_schemes()`，将 `options.enabled_schemes` 设为 `SchemeSet::of(&[SchemeType::Quanpin])`；新增单元测试 `product_enabled_schemes_only_allows_quanpin`，断言仅允许全拼且仍读取主词库。
- **重建**：`scripts/build-rust.sh` 重新交叉编译三 ABI `libmilanime.so` 并写入 `rust-stamp`（`verify-rust-lib.sh` 通过）。
- **说明**：收窄省掉的是运行期未用 provider 的构造、重复词典打开与 n-gram 预热；由于 `ProviderRegistry` 仍在静态代码中引用这些 provider，LTO 后 `.so` 体积基本不变（arm64 8,682,160 → 8,682,288 B）。

## 3. 工作流门禁修复

### 3.1 `verify-all.sh`

- 缺少 `app/build/intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes` 时，原逻辑只打印 `[SKIP]` 且不设置失败标志；v0.9.287 起改为 `[FAIL]`，必须先在本地完成 `:app:assembleRelease`。
- 增加源码级 `scripts/check-privacy.sh` 门禁（Manifest 权限、禁用 API、Gradle/Cargo 白名单、Kotlin 无 URL）；APK 级隐私体检仍由 CI 在构建后执行。

### 3.2 资产单一清单与自举

- 新增 `scripts/required-repo-assets.txt`，覆盖全部 10 个词典运行时文件（含 `msime-word-attrs.tsv`）、`assets/phono/manifest.json`、arm64 Phono 三个 `.so`、三 ABI `libmilanime.so` 与 `.rust-stamp`、词库门禁数据 `tools/lexicon/msime-pinyin.full.db.gz` 与基线 `tools/lexicon/sources/base-rime-frost-bd804bd.db.gz`。
- Gradle `ensureRepoAssets` 与 `scripts/bootstrap-assets.sh` 共用该清单；bootstrap 对 Rust 引擎库走源码重建判断，其余缺失即触发资产恢复。
- 仓库资产包刷新为 `milanime-repo-assets-v0.9.287.tar.gz`（托管在 v0.9.287 Release，136 MB，SHA-256 `2c6985c654f471866249d569caf540cbbe5411d8f3a97fa4e516e442251bccd1`，含当前新 `.so`/`rust-stamp` 与 `msime-word-attrs.tsv`）。
- `scripts/fetch-repo-assets.sh` 默认解压到临时目录后**只补齐缺失文件**，不覆盖仓库已有文件；实测预置 `SENTINEL` 文件后运行，补齐 87 个缺失文件并保留 1 个已有文件不被覆盖。需要强制覆盖时设置 `MILANIME_REPO_ASSETS_FORCE=1`。

### 3.3 退役 `check_clean_guard.py`

该脚本仅依赖 v0.9.102 基线，未被 CI/`verify-all.sh`/README 引用，且实跑已失败（`145` 条输入中 `16` 条误改、`mis_rate=11.0345%`，另有 `1` 条来源桶逆序）。本版本删除 `scripts/check_clean_guard.py` 与 `eval/clean_guard_baseline_v0.9.102.tsv`；对应跟踪快照 `eval/zh_product_snapshots*.tsv` 仍由 `scripts/run-eval.sh` 生成，已同步刷新为当前引擎输出（刷新前 `nihao` 快照为 40 条候选，而 v0.9.286 旧代码与 v0.9.287 新代码直接 A/B 均输出相同的 24 条候选，证明旧快照本身已漂移）。

### 3.4 CI workflow（未随本版本推送）

- 已完成 workflow 改进并保留在本地分支 `pending/ci-workflow-v0.9.287`：增加 `concurrency`（同 ref 取消旧 run）与 `paths-ignore`（纯文档/评测数据改动不跑重构建；tag push 不受路径过滤影响）、显式安装 NDK 30.0.16248370 与 Cargo/NDK 缓存、去掉与 `verify-all.sh` 重复的独立 Rust/Python 测试步骤、Gradle 网络重试只包裹依赖预热不重试单测。
- 当前 GitHub OAuth 凭据缺少 `workflow` scope，无法更新 `.github/workflows/ci.yml`；本版本推送保留 v0.9.286 的原 workflow，其余门禁修复（`verify-all.sh`、资产自举、隐私源码门禁）已可由旧 workflow 调用。

## 4. 文档与遗留清理

- `README.md`：依赖白名单补上测试期 Robolectric 4.18.1；「无九键」改为「字母页仅 26 键全拼、无九键拼音，另有纯数字九宫格页」；脚本树加入 `required-repo-assets.txt`；docs 索引改为 `AUDIT_v*.md`。
- `MEMORY_BACKGROUND_AUDIT.md`：明确无九键拼音路径（仅数字九宫格）与 v0.9.287 仅启用全拼。
- `BENCHMARK.md`：去掉与当前不符的「签名校验」口径，词典版本更新为 2.4.39。
- `OPTIMIZATION_LOG.md`：最新审计指针更新为 v0.9.287。
- 删除 `THIRD_PARTY_NOTICES/llama.cpp-*` 历史许可/预编译说明并从 `THIRD_PARTY_NOTICES/README.md` 移除对应条目（llama.cpp 自 v0.9.134 起已不随包分发）。
- `tools/check_docs_consistency.py`：纳入 `MEMORY_BACKGROUND_AUDIT.md`/`OPTIMIZATION_LOG.md`；新增过期短语「无九键、无滑行」「无九键路径」「测试期仅 JUnit 4.13.2（」；校验 `BENCHMARK.md` 词典版本等于 `DICT_VERSION`。

## 5. 验证

- Rust：`cargo test --offline --quiet` 全部通过（含新增单测）。
- 离线评测：`scripts/run-eval.sh` 通过，中文产品路径 `zh_eval` 62 条 Top1 51 / Top5 53 / Top8 53（与收窄前一致）；水杉 0.11.0 回归样本 12 条 Top1 9 / Top5 12 / Top8 12。
- JVM：`./gradlew testDebugUnitTest --offline --no-daemon` 通过。
- 门禁：`scripts/verify-all.sh` 全部通过（隐私源码门禁、文档一致性、依赖来源、词典清单、词库回归、Rust 指纹、Rust 单测、JVM 自测 41 项、Python 单测 83 项），无 `[SKIP]`。
- 构建：`versionCode 328` / `versionName 0.9.287`；release APK 116,945,784 B（上限 132 MiB），SHA-256 `a63f568a6aa546f8c1c2983167cb6390eae4fad7cb5fab95876baf8967da8ae5`。
- APK 体检：`scripts/check-privacy.sh` 9 项全部 OK，三 ABI，仅 `BIND_INPUT_METHOD` 保护、无任何业务权限。
