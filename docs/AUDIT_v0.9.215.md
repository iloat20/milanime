# v0.9.215 审计：词库发布单一真源 + 上游自动升级

## 1. 解决的问题

1. 每次换词库需要同时手改 `DictInstaller` 的版本/大小/SHA-256、`rust/src/engine.rs` 的 `DICT_CONTENT_ID`、多个测试与脚本，且漂移只能靠人工发现；改 Rust 常量还会触发 `.so` 重编。
2. 白霜新增 weight=0 热词与 Qwen v12 校准依赖手工脚本与手写日期批次，容易过期。
3. 测试硬编码词库计数/版本/指纹，词库一变就红。

## 2. 实现

- **版本真源**：`tools/lexicon/DICT_VERSION`；`rebuild-lexicon.sh` 读取它传给 `build_clean_lexicon.py --revision` 与 `build_qj_index.py --version`。
- **清单生成**：`tools/generate_dict_manifest.py` 扫描 `assets/dict`，生成 `dict_manifest.json`（11 项资产大小 + SHA-256、data_version、content_id）与 `DictManifestData.kt`（Kotlin 类型安全常量 + manifest 自身指纹）；`--check` 校验过期。`DictInstaller` 安装/校验/快速启动检查统一使用生成常量，`dict_manifest.json` 作为随包资产一并复制并在启动校验大小，Rust 运行时可见。
- **Rust 去硬编码**：`engine.rs` 删除 `pub const DICT_CONTENT_ID`，新增 `runtime_dict_content_id()` 读取 `msime-pinyin.qj` header META 段的 `version` 并派生 `dict-v<version with .→_>`；`prepare()` 与 `init()` 共用。Rust 测试拷贝 `.qj` 即可，无需额外 fixture。
- **校验门禁**：`tools/check_dict_manifest.py` 校验 DICT_VERSION ↔ manifest ↔ 生成 Kotlin ↔ `.qj` META ↔ assets 大小/SHA-256；`scripts/verify-all.sh` 以它替代旧的 Kotlin/Rust 字符串 grep；`tools/check_dependency_provenance.py` 改为读取 `sources.lock.json` 的 `upstream` 元数据校验白霜完整 commit、基线文件名/SHA 与 Qwen gram 大小/SHA。
- **上游自动升级**：`tools/update_upstream_lexicon.py` 支持 `--check-only` 与完整同步：解析最新白霜 commit（`git ls-remote` 回退 GitHub API）与 Qwen 最新 Release（API 回退 302 跳转），校验 `SHA256SUMS.txt`，同 commit 复用基线，必要时重建 `base-rime-frost-<short>.db.gz` 并删除旧基线；热词脚本改为抽取全部「知乎热榜缺词」；构建不含旧 v12 override（注意 v12 在 `weight_overrides` 而非 `calibrated_sources`）的临时库重跑 Qwen 校准；自动 bump patch、写 lock、调用 `rebuild-lexicon.sh`。已在最新上游（bd804bd / v0.4.1）上实跑通过。
- **测试去脆**：Android `DictAssetIntegrityTest` 校验 `ALL_FINGERPRINTS`（含 manifest）；`EngineOrderingTest` 与 `ReleasePackagingContractTest` 改为断言生成常量、manifest 内容与 Rust 无硬编码；`qj_dictionary_lookup` 计数改为规模下界/不变量；新增 `tools/test_dict_manifest.py`。

## 3. 词库刷新结果（revision 2.4.24）

- 白霜热词由 12-22~12-27 的 39 条扩展为全部「知乎热榜缺词」275 条（`rime_frost_hotwords.tsv`，旧日期表删除）；完整词库 **414,778 条**（+234），346,306 keys / 414,778 slots。
- Qwen v0.4.1 资产 SHA256 全部通过，`.gram` 不变；重跑 v12 校准仍 67 条。
- 资产：`.qj` 19,216,000 B / `8d41e85d...920814`；壳库 2,338,816 B / `3fde4698...2914b`；full.db.gz 13,478,856 B / `05a47fde...f7892`；NWX1 11,414,040 B / `3005dd18...a7370`；manifest 1,812 B / `73673691...668d`。

## 4. 验证

- Android 单测 286 项、Rust 29 目标 156 项、Python 52 项、JVM 自测 41 项、`verify-all.sh` 全 OK、`zh_eval` OVERALL 51/53/53、隐私体检 9 项、APK v2+v3 签名校验通过。
- 产物：`libmilanime.so` 8,542,256 B / `29bcc4e1a4e0dee6b23c9ed877d600ef66e4785ca636e51a27bb1e11ec59c2ce`；Release APK `milanime-v0.9.215.apk` 42,203,441 B / `e0ff6a1fcf536b2f8212c9b99a459aacee338e58e3114c91775512e54df69fc1`（debug 证书 `e99ca024...`）。

## 5. 后续可选项（未做）

- 白霜/Qwen 上游监控可挂定时任务调用 `tools/update_upstream_lexicon.py --check-only`。
- Qwen v8~v11 历史补充表尚未统一重算；`v12` 已可复现。
- `DictInstaller` 仍保留 `SENTENCE_MODEL_BYTES` 等少量便捷属性（来源仍是生成清单）。
