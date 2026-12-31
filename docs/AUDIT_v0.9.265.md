# v0.9.265：评估报告收尾（P1-3 / P2-3 / P2-5）

## 1. P1-3 词典直接 mmap APK 资产

- **打包**：`app/build.gradle.kts` 的 `androidResources.noCompress` 加入 `qj / bin / gram / safetensors`，词典只读大资产以未压缩方式进 APK，`AssetManager.openFd` 可直接取得 `(startOffset, length)`。
- **安装**（`DictInstaller`）：
  - 仅落盘可写 SQLite 主词库 `msime-pinyin.db` 与小清单 `dict_manifest.json`；`APK_BACKED_FINGERPRINTS`（`.qj/.bin/.gram/.safetensors` 共 8 项，含 37 KB rerank）不再解压。
  - 生成 `filesDir/dict/apk_assets.tsv`（`name\tapk\toffset\tlength`），`.tmp + fsync + 原子替换` 后写 `.ready`。
  - `isInstalledFast`：标记 + 本地文件精确大小 + `.qj` 魔数 + 偏移表条目/路径/长度 + `openFd` 长度（毫秒级）。
  - `verifyInstalled`：本地文件 SHA-256 + APK 资产流式 SHA-256 + 偏移表/魔数全量校验。
  - 升级安装/启动清理旧版本已解压到 `filesDir/dict` 与当前代次目录的 APK 资产副本（约 60 MB 存储回收）；`ensureRerankModel` 新布局下直接复用 APK 资产，旧布局回退落盘补齐。
- **Rust 映射层**（`msime-engine/src/paths.rs`）：
  - `register_apk_asset_map` 解析偏移表并校验 APK 文件/切片边界；`map_asset_or_file` 统一入口——同名普通文件在场时仍走 `open_file_no_follow` 整文件 mmap（桌面/单测/旧安装语义不变），缺席时按文件名映射 APK 切片；符号链接/目录/越界/缺失均返回 `None` 走原降级路径。
  - 加载点全部切换：`QjIndex`、`NextWordIndex`、`PrefixIndex`、`NgramTable`、`GramDb`（octagram）、`SentenceModel`（safetensors）、`CharLm`（CLM1）、`rerank`。
  - `runtime_dict_content_id` 改为映射 `.qj` 只读头/META 页，不再整读 22 MB；`generation.rs` 的 `stage_generation_copies` 与 `open_prepared_runtime_paths_for` 跳过 APK 资产副本（SQLite 主库仍按原逻辑复制到代次供可写）。
- **回归**：`rust/tests/apk_asset_map.rs` 验证 APK 切片偏移/长度映射，以及同名本地文件优先。

## 2. P2-3 ImeService 剩余子系统与 vendor 裁剪

- 新增 `ImeAuxTextController`：字母入队 `pushLetter`、组字中辅助文本上屏 `commitAuxiliaryText`（FIFO 选首选收拢组字/剩余字母 reset/旧会话结果丢弃/成对闭合压栈）、`applyEditorAction`（多行/发送键可用态/按钮文案）；`ImeService` 保留薄委托，1779→1731 行。
- 新增 `ImeAuxTextDelegationSourceTest`，同步更新 `EngineOrderingTest` / `ImeSchemeDelegationSourceTest`。
- vendor 裁剪：清理 `rust/vendor/msime-engine` 内联 `#[cfg(test)]` 测试模块（130 个文件、约 1.81 MB）以及 `examples/`、`Cargo.toml.orig`；`Cargo.toml` / 版本 / 基线来源与许可证不变，`check_dependency_provenance.py` 继续通过。

## 3. P2-5 仓库历史瘦身

- 使用 `git filter-branch --index-filter` 重写全部历史：对历史上 >1 MB 的跟踪资产路径，仅保留当前 `HEAD` 对应的 blob，剔除已退役的 `msime-pinyin.idx` 与旧版 `.qj/.db/.db.gz/.gram` 历史快照；保留全部提交信息与当前工作树内容。
- 清理 `refs/original`、残留 worktree 引用、reflog，并 `git repack -Ad` + `git gc --prune=now` 重建单一 pack；`git fsck --full` 通过。
- 结果：仓库 `.git` 从 1.5 GB（1.4 GB 松散历史大对象）降到 97 MB，331 个提交完整保留，HEAD 工作树逐字节未变（`git diff` 为空）；历史中不再包含任何退役 `.idx` 或旧版 `.qj/.db.gz` 快照。
- 重写后所有分支与 tag 强制推送远端（旧提交哈希与旧 tag 指向随之更新，GitHub Release 资产仍按 tag 名关联）。

## 验证与交付

- Rust：`cargo test --manifest-path rust/Cargo.toml`、`scripts/verify-all.sh` 通过；三 ABI `libmilanime.so` 重新构建并更新源码指纹。
- Android：`./gradlew testDebugUnitTest assembleRelease` 通过；`check-release-signing.sh`、`check-privacy.sh <apk>` 9 项、`aapt2 dump badging`（`com.milanime` versionCode 306 / versionName 0.9.265）通过。
- APK 内 `assets/dict` 的 `.qj/.bin/.gram/.safetensors` 在 `zipinfo -v` 中为 stored（未压缩），`openFd` 偏移表生成路径可验证。
