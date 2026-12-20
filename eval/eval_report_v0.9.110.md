# v0.9.110 构建与减包报告

## 功能改动

- 系统「管理输入法」列表里米兰键盘的子类型副标题：`subtype_zh` 由重复的「米兰键盘」改为「中文（中国）」。应用名仍为「米兰键盘」，英文标识仍为 `milanime`。
- 版本：`versionName 0.9.110` / `versionCode 151`。
- 词库代次：`DATA_VERSION=2.0.50`、`DICT_CONTENT_ID=dict-v2_0_50`，安装后清理旧代次运行目录。

## APK 体积

release APK：59,921,178 B → **37,510,026 B**（净减 22,411,152 B，约 37.4%）。
debug APK：61,888,556 B → **39,767,988 B**。

| 项目 | 处理前（APK 内） | 处理后（APK 内） | 说明 |
|---|---:|---:|---|
| 原生库（3 个 .so） | 16,229,608 B（stored） | 6,935,422 B（deflated） | `jniLibs.useLegacyPackaging=true`，安装时由系统解压，代码与功能不变 |
| `msime-bigram.bin` | 10,308,709 B（原表 1,000,000 条 / 12 MB） | 4,930,603 B（500,000 条 / 6 MB） | 按 `|score|` 保留前 50%，MSNG v1 格式、排序与分数位不变 |
| `msime-trigram.bin` | 10,868,554 B（原表 1,000,000 条 / 12 MB） | 5,326,485 B（500,000 条 / 6 MB） | 同上 |
| `msime-english.db` | 2,167,460 B（74,187 词） | 2,319 B（schema 壳，24 KB 原文件） | 英文输入 v0.9.97 已移除；保留 schema、`source_notices`、`user_version=3` |
| `msime-pinyin.idx` | 15,791,502 B | 15,791,502 B | 未改动 |
| `sentence-model.safetensors` | 4,007,929 B | 4,007,929 B | 未改动，保持离线整句模型 |
| `msime-pinyin.db` | 18,594 B | 18,594 B | 未改动，仍为 v0.9.109 最小壳库 |

## 正确性验证

- Gradle：`testDebugUnitTest assembleRelease assembleDebug --no-daemon --offline` → `BUILD SUCCESSFUL`（Kotlin 单测全部通过）。
- 裁剪前后（完整 n-gram 对照 50% 裁剪 n-gram）在 `eval/zh_eval_reviewed.tsv` 62 条人工复核集上逐条比对：除动态时钟候选的秒数外，前 8 候选完全一致；裁剪后复测 `OVERALL 62 / top1 41 / top5 49 / top8 50`，`host_smoke nihao` 正常输出「你好」与 40 个 `ji` 候选，联想/学习/神经重排/短语保留冒烟通过。
- `check-privacy.sh app-release.apk`：9 项全部 OK；`zipalign -c 4` 通过；`apksigner verify` 证书 SHA-256 仍为 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`（debug 签名，可覆盖安装旧版）。
- `aapt2 dump badging`：`versionCode=151`、`versionName=0.9.110`、label「米兰键盘」。

## 回退/恢复

- 完整 n-gram 表可从 v0.9.109 提交恢复，或重新生成后用 `tools/prune_ngram_tables.py` 调整比例：
  - `git show 6024c2b:app/src/main/assets/dict/msime-bigram.bin > app/src/main/assets/dict/msime-bigram.bin`
  - `git show 6024c2b:app/src/main/assets/dict/msime-trigram.bin > app/src/main/assets/dict/msime-trigram.bin`
- 完整英文库：`git show 6024c2b:app/src/main/assets/dict/msime-english.db > /tmp/msime-english.full.db`，再运行 `tools/build_english_shell_db.py` 可重建壳库。
- 如需进一步压到约 30 MB，下一步可评估 IDXM v2 结构压缩（当前 15.79 MB 仍占最大单项）或 `|score|` 保留前 30% n-gram（约再减 4 MB），但会进一步牺牲稀有搭配或需要改 Rust 索引格式，本版未实施。
