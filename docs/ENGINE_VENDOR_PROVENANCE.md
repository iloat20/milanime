# Rust 引擎 vendor 来源与上游核对（2026-12-27）

本文件记录 `libmilanime.so` 内置 Rust 引擎的真实来源。引擎已不再是“只停在 crates.io
`msime-engine 0.2.0` 的旧 vendor fork”，而是以水杉输入法主仓
[`metasequoiaime/msime`](https://github.com/metasequoiaime/msime) 的 `crates/engine` 为上游基线，
同时保留本项目既有词典索引、权重编码和产品行为定制。

## 依赖链与锁定方式

- `rust/Cargo.toml` 声明 `msime-engine = "=0.2.0"`，并通过
  `[patch.crates-io] msime-engine = { path = "vendor/msime-engine" }`
  指向仓库内源码；`rust/Cargo.lock` 中 `msime-engine` 是 path 依赖，没有 registry
  `source` / `checksum`，构建不联网拉取引擎。
- `rust/vendor/msime-engine/.cargo_vcs_info.json` 记录当前上游基线：
  `git.sha1 = d10a01bc5710b853a979da911535c09ed5b21283`，`path_in_vcs = crates/engine`。
  上游 `crates/engine` 的 Cargo 版本仍为 `0.2.0`，因此依赖声明仍锁定 `=0.2.0`。
- 合并方式：在独立临时仓库中以三分支（共同祖先 = crates.io 0.2.0 源码，本地 = 原 vendor 源码，
  上游 = 主仓 `d10a01bc` 的 `crates/engine/src`）执行三方合并，解决冲突后落入
  `rust/vendor/msime-engine/src`。合并保留的本地能力包括：
  - QJ 只读 mmap 词典索引（`quanpin/qj_index.rs` 等）与本地 NWX1 搭配/前缀索引；
  - `weight_codec.rs` 定点对数权重编码与 `ime/personal_rerank.rs` 定点 softmax 缩放；
  - 异步联想预取（`session/prediction.rs`，缓存容量 64、批量上限 48）；
  - 学习私有输入静音门禁、固定位置缓存失效、词格本地排序/短语门控等适配。
- 上游合并带来的更新包括主仓 0.2.0 发布后的模糊音/自动纠错边界修复、九键词典词条优先、
  整句排序与回退路径修复等（通过三方合并进入 vendor，而非把这些提交继续留在旧分支上）。
- 本地依赖适配：vendor 清单从 crate 发布清单改为独立依赖，
  `lru 0.19`、`lunar-lite 2`、`rusqlite 0.43`（wasm 目标增加 `sqlite-wasm-rs 0.6.3`），
  与宿主 `rust/Cargo.toml` 一致；当前锁定 `rusqlite 0.43.0` / `libsqlite3-sys 0.40.0`
  （bundled SQLite 3.54.1），`jni 0.22.5`。
- `scripts/rust-source-fingerprint.sh` 覆盖 `rust/` 下全部 `.rs` / `Cargo.toml` / `Cargo.lock`
  （包含 vendor），`libmilanime.so.rust-stamp` 与 `scripts/verify-rust-lib.sh` 保证预编译库与源码一致。
- `tools/check_dependency_provenance.py`（接入 `scripts/verify-all.sh`）校验上述基线与资产锁定：
  vendor 版本/基线提交、JNI 0.22 迁移形态、NDK API 级别、qwen `.gram` 与 rime-frost 基线哈希。

## 上游仓库关系（不要把两个仓库混为一谈）

- **C++ 引擎 `metasequoiaime/msime-engine`（GPL-3.0）**：已于 2026-09-29 归档，最后 tag
  为 `v0.27.2`（2026-09-20）。`v0.27.x` 的修复属于这个 C++ 代码库；Rust crate 是其移植。
  **它已归档，不是 Rust crate 的升级版本，也不能把 v0.27.2 的 C++ 代码直接回移到 Rust crate。**
- **Rust 引擎 `metasequoiaime/msime` 的 `crates/engine`（MPL-2.0）**：当前活跃维护，
  2026-12-25 的 `main` HEAD 为 `d10a01bc5710b853a979da911535c09ed5b21283`，
  `crates/engine` 的 Cargo 版本仍为 `0.2.0`。本项目已迁移到这个主仓路径作为上游基线，
  后续上游更新按“合并/回移 + 全量回归门禁”继续跟进。

## 外部审查核对项（2026-12-27）

- **JNI 0.22.5**：`rust/src/lib.rs` 的 29 个 `Java_com_milanime_NativeBridge_*` 导出全部使用
  `EnvUnowned<'local>` + `.with_env(...)` + `.resolve::<ThrowRuntimeExAndDefault>()`，
  辅助函数接收 `&mut Env`；不是仅升级 crate 版本号。
- **NDK 30.0.16248370 + cargo-ndk 4.1.2**：`scripts/build-rust.sh` 从
  `app/build.gradle.kts` 读取 `minSdk=26` 并传给 `cargo-ndk -P`，clang 目标为
  `aarch64-linux-android26`（避免 r30 裸 triple 问题）；`tools/check_dependency_provenance.py`
  校验 `.so` 的 Android API note 与 `minSdk` 一致。
- **rusqlite/SQLite**：`rust/Cargo.lock` 锁定 `rusqlite 0.43.0` / `libsqlite3-sys 0.40.0`；
  新 `.so` 应复核 SQLite 版本与 `THREADSAFE=1`、FTS/RTREE 编译特征无意外变化。
- **qwen `.gram`**：`qwen14b-zh-hans.gram` 11,935,788 B /
  SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d`，
  与 rime-qwen-freq v0.4.1 Release 的 gz 解压结果逐字节一致；已确认 61 条单字句尾 `$`
  标记被移除。
- **rime-frost 基线**：2026-12-27 刷新到 commit `bd804bd6bc95c02b3b3dcc6e2018725841f13992`；
  `tools/lexicon/sources/base-rime-frost-bd804bd.db.gz` 23,052,650 B /
  SHA-256 `343558830e2f0c8b73206d8c049a1e47a0e78c60d8dae692b467cde9f412aeca`，
  与 `tools/lexicon/sources.lock.json` 一致；
- **rime-qwen-freq**：最新 Release 仍为 v0.4.1（2026-12-27 复核 Release 资产 SHA-256 全部通过）；
  `.gram` 11,935,788 B / SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d` 不变；
  `qwen_calibration_v12.tsv` 以最新白霜基线重跑为 67 条。

## 复核记录

- 2026-12-27：上游主仓 `main` HEAD `d10a01b`（2026-12-25）与 `crates/engine` 0.2.0 已合并；
  crates.io 最高版本仍为 0.2.0；`Cargo.lock` 中 `jni` 0.22.5、`rusqlite` 0.43.0；
  `.gram` 与 rime-frost 基线哈希如上；Rust 全量测试与 `scripts/verify-all.sh` 结果见本次提交记录。

## 宿主补偿收敛与纠错掩码统一（2026-12-27）

- **模糊整词完整命中补偿已收敛回上游**：删除 `rust/src/engine.rs` 中
  `is_full_dictionary_hit()` 对 `item.fuzzy` 词库整词的宿主侧额外前置判定。
  合并后的水杉引擎已通过 `yield_stand_in_sentence_to_fuzzy_rows` /
  `lead_whole_fuzzy_before_completion` 保证覆盖全部输入的模糊词库整词不被同音整句或更长补全压住；
  宿主只保留 `snapshot_of_into()` 里跨来源层的权重感知后置（处理 `pengyo` 补全词、
  `sen'huo'g'f` 混输整词、`buff` 简拼词、以及重复尾字母/长整句等宿主分类语义），
  相关回归集（`typing_quality_regression`、`single_letter_expansion_regression`、
  `correction_probe_regression` 等）全部通过。
- **纠错规则位与引擎独立掩码统一**：`rust/src/correction.rs` 的
  `RULE_TRANSPOSITION/NEIGHBOR/DELETION/INSERTION` 直接复用
  `msime_engine::autocorrect_type` 的位值；因命名方向相反，
  `RULE_DELETION` 对应引擎 `INSERTION`（修复多打）、`RULE_INSERTION` 对应引擎 `DELETION`
  （修复漏打），由 `rules_from_engine_mask()` 集中映射并单测锁定。
  `rust/src/engine.rs` 的 `configured_autocorrect_mask()` / `configured_fuzzy_rules()`
  同时供 `SessionOptions` 与宿主纠错变体生成器使用，避免开关/诊断位两处漂移；
  `probe_auto_correction` 的纠错探针也随引擎掩码关闭。

## v0.9.219 本地补丁：可选英文库（去掉 msime-english.db 强依赖）

- 背景：v0.9.97 起英文专项已移除，但 vendor 引擎的 `prepare_runtime_paths` 仍要求随包提供 `msime-english.db`（SCOWL 壳库）；本版把英文库改为可选资源并从 APK 移除资产。
- vendor 补丁（`rust/vendor/msime-engine`）：
  - `user_dictionary/generation.rs`：新增 `prepare_runtime_paths_without_english(...)`（`require_english=false`）；原 `prepare_runtime_paths` / `prepare_runtime_paths_for` 保持 `require_english=true` 兼容上游语义。`english_required = require_english && (main_dictionary || schemes.requires_english_dictionary())`；英文库不存在时跳过复制并在代次目录不生成该文件。
  - `user_dictionary/replay.rs`：`replay_with` 的 `english_db` 改为 `Option<&Path>`，新增 `replay_without_english(user_db, main_db)`；无英文库时跳过 `ensure_english_schema`/attach，回放日志中的 `english` 操作记为跳过但保留日志行；原 `replay`/`replay_english` 仍传 `Some(english_db)`。
  - `user_dictionary/reset.rs`：新增 `reset_learned_data_without_english(paths)`（只校验/回填主库，允许无英文库）。
  - `lib.rs`：导出上述两个新函数。
- 本项目适配层（`rust/src/engine.rs`）：`prepare()`、`init()`、`reset_learning()` 改用 `*_without_english`；`rust/tests/*` 使用 `prepare_runtime_paths_without_english`（测试词典目录已无英文库）。
- Kotlin `DictInstaller`：`DATA_VERSION` 2.4.26→2.4.27 触发升级重装，安装时删除 `filesDir/dict` 中的 `msime-english.db` 与 `msime-scowl_Copyright.txt` 残留；`dict_manifest.json` / `DictManifestData.kt` 重新生成后只含 9 个运行时资产 + manifest。
- 兼容行为：旧安装代次目录若仍带 `msime-english.db`，`dictionaries.english` 会按文件存在判定为 true 并沿用旧回放路径；全新安装与无残留升级走无英文库路径。
- 本版重新交叉编译 `libmilanime.so`（8,531,376 B / SHA-256 `2d5f35ca3e735d7fd0ee1a642c829162b52c7ccb6a2e1936891b0178881c573d`），Rust 全量单测通过。

## v0.9.254 说明

- 未修改 vendor 源码；运行时词库代次只读副本去重由宿主 `GenerationLinker` 在 `prepare` 之后以硬链接完成，硬链接不可用时保留 vendor 原副本。
- JNI 导出新增 `diagnosticStats`（29 个导出），全部仍使用 `EnvUnowned` + `with_env` + `.resolve::<ThrowRuntimeExAndDefault>()`。

## v0.9.255 说明

- 未修改 vendor 源码；本版仅新增 `armeabi-v7a` 与 `x86_64` 两个交叉编译目标，三份 `libmilanime.so` 与同一 Rust 源码指纹一致：
  - `arm64-v8a/libmilanime.so`：8,614,064 B / SHA-256 `e1c5f95cab32be0de9f84b9e605a8bf3b4bb1155b550a6eb05c96d30321898af`
  - `armeabi-v7a/libmilanime.so`：6,297,564 B / SHA-256 `82bf3fa22309002c526d62fdb15d5b3938ce6b4277ed7dbee2089afd1a022f52`
  - `x86_64/libmilanime.so`：9,711,856 B / SHA-256 `e52706c81153b644dc782079019085220013aebde5652cf081dbff3473305168`
- `scripts/verify-rust-lib.sh` / `.py` 校验全部 ABI 的 `.rust-stamp`；`tools/check_dependency_provenance.py` 对三份 ELF 校验 Android API note 均等于 minSdk 26。
