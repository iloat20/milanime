# msime-engine（Rust 引擎 vendor）

- 上游来源：水杉输入法主仓 [`metasequoiaime/msime`](https://github.com/metasequoiaime/msime) 的 `crates/engine`，基线提交 `d10a01bc5710b853a979da911535c09ed5b21283`（2026-12-25，Cargo 版本仍为 `0.2.0`）。
- 仓库内位置：`rust/vendor/msime-engine/`，通过 `rust/Cargo.toml` 的 `[patch.crates-io]` 本地路径接入；构建不联网拉取引擎。
- 合并方式：以 crates.io `msime-engine 0.2.0`（原始发布提交 `9677977c315bc8c775b790dd4509f7f92af96041`）为共同祖先，将本项目原有本地定制（QJ 零拷贝词典索引、NWX1 搭配索引、前缀索引、定点 log 权重编码、异步联想预取等）与主仓 `crates/engine` 上游更新三方合并；合并记录见 `docs/ENGINE_VENDOR_PROVENANCE.md`。
- 依赖适配：本地 vendor 清单改为独立依赖（`lru 0.19`、`lunar-lite 2`、`rusqlite 0.43`），与宿主 `rust/Cargo.toml` 一致；bundled SQLite 3.54.1。
- 许可证：vendor `Cargo.toml` 声明 `MPL-2.0 AND BSD-3-Clause AND BSD-2-Clause AND CC-BY-3.0 AND Unicode-3.0 AND Apache-2.0 AND Apache-2.0 WITH LLVM-exception AND MIT AND WTFPL`（MPL-2.0 的 Exhibit B 未附加，可与 GPL-3.0 代码组合分发）。完整许可文本见 `rust/vendor/msime-engine/LICENSE`；第三方数据/适配代码及其许可原文见其 `README.md` 与 `licenses/` 目录。本地修改源码随本仓库公开。
- 注意：`metasequoiaime/msime-engine` 的 C++ `v0.27.2` 是另一个已归档仓库，不是本 Rust crate 的版本号或升级目标。
