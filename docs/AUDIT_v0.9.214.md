# v0.9.214 最新白霜词库与 Qwen 词库刷新记录

## 一、上游版本核对（2026-12-27）

- 白霜拼音 `gaboolic/rime-frost`：旧基线 `e69c8d9994ddc378d63a3f6e60e9122e9f29da9b`（2026-12-22）→ 最新 `master` **`bd804bd6bc95c02b3b3dcc6e2018725841f13992`**（2026-12-27，dict: 2026-12-27 知乎热榜缺词）。
- Qwen 词频 `mizorewww/rime-qwen-freq`：最新 Release 仍为 **v0.4.1**；重新下载 `SHA256SUMS.txt` 与 `zhwiki.dict.yaml.gz`、`zhwiktionary.dict.yaml.gz`、`moegirl.dict.yaml.gz`、`web_slang.dict.yaml.gz`、`qwen14b-zh-hans.gram.gz`，5 项 SHA-256 全部通过；解压 `.gram` 11,935,788 B / SHA-256 `386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d` 与随包文件逐字节一致，语法模型不变。

## 二、白霜基线与新增热词

- 新不可变基线 `tools/lexicon/sources/base-rime-frost-bd804bd.db.gz`：705,303 条（旧 705,273，+30），23,052,650 B，SHA-256 `343558830e2f0c8b73206d8c049a1e47a0e78c60d8dae692b467cde9f412aeca`；旧基线文件已移除（Git 历史保留）。
- 上游 `cn_dicts/others.dict.yaml` 2026-12-22 至 12-27 共新增 39 条 `weight=0` 热词，原清洗层 `weight<10` 过滤会全部丢弃。新增 `tools/extract_rime_frost_hotwords.py`，按 wordfreq（zh）经 `unified_weights.ReferenceScale` 映射为 1~20,000 校准权重，生成 `tools/lexicon/rime_frost_hot_20261227.tsv`（`calibrated_sources` 的 `rime-frost-hot-v1`）。
- 清洗结果：**+37 条**（`追觅`、`热表` 已由既有来源收录）→ 完整词库 **414,544 条**（单字 3,726 / 多字 410,818；旧 414,507）。

## 三、Qwen v12 校准重跑

- 基于最新白霜基线与既有校准源，用 v0.4.1 Release 资产重跑 `tools/lexicon/build_qwen_calibration_v12.py`。
- `qwen_calibration_v12.tsv` 由 72 条收敛为 **67 条**：consensus-strong 51 / consensus-common 12 / single-strong 4；只抬不降、不改同键首词；pool：total_entries=414,544，non_top_low_confidence=64,452，basic_shape_pass=58,640，qwen_any=1,055，qwen_multi_ge_1000=139。
- 因为旧 v12 表是基于 v0.9.204 旧权重尺度生成，本次按当前统一权重尺度重算，部分目标权重下调但仍为低置信词抬权；`zh_eval` 整体保持 51/53/53。

## 四、重建资产（DATA_VERSION 2.4.23 / `dict-v2_4_23`）

- `msime-pinyin.qj`：**19,209,256 B** / 346,211 keys / 414,544 slots / SHA-256 `f4368df0f6d6e2fd059a8a01a45005f8ac9b31f69f9355c3c96666bb5c47224f`
- `msime-pinyin.db` 壳库：2,338,816 B / `260e63f81a0b57a3baddd10c02356ec8e0c492c635bf1c25d26f47b8c82881f7`
- `tools/lexicon/msime-pinyin.full.db.gz`：13,470,911 B / `5e6df6a1172ac05f1bbbcd12520104d9456499ab42283a25b55c94f0adc818b6`
- `msime-nextword.bin`（11,413,826 B / `1f94b30a...f029`）、`msime-contextlm.bin`、`msime-bigram.bin`、`msime-trigram.bin`、`msime-english.db`、`qwen14b-zh-hans.gram` 均不变。
- 同步：`DictInstaller.DATA_VERSION`、`RUNTIME_FINGERPRINTS`（qj、壳库）、`rust/src/engine.rs` `DICT_CONTENT_ID`、`EngineOrderingTest`、`rust/tests/qj_dictionary_lookup.rs`、`scripts/rebuild-lexicon.sh` revision 2.4.23、`tools/build_qj_index.py` 归属 `commit bd804bd`、`tools/check_dependency_provenance.py`、`README.md`、许可通知与来源文档。

## 五、验证与产物

- Android 单测 286/286；Rust 29 个目标共 156 项；Python 49 项；JVM 自测 41 项；`verify-all.sh` 全部 OK；词典清单 11 项、隐私体检 9 项；Release APK v2+v3 签名通过（debug 证书 `e99ca024...c3ba7`）。
- 真实引擎：`zh_eval` 62 例 OVERALL 51/53/53（与 v0.9.207 基线一致）；新增词 Top1：`duan'hui→短会`、`jian'ka→剪卡`、`zeng'fen→增粉`、`zui'hang→最夯`、`huang'geng→黄梗`、`zhui'mi→追觅`；Qwen 校准词 `yi'si→伊斯`、`jiang'hu→江户`、`zheng'he→郑和`、`han'yu→韩愈`、`xian'xie→献血`、`lu'you→陆游` 均 Top5。
- `libmilanime.so`：8,539,184 B / SHA-256 `70e323490f0eb1383e30cf54b3d7d5dd18616efdc7fcb0f6bd738d0faa655710`（Rust 源码指纹一致，ELF API 26 == minSdk 26）。
- Release APK（`com.milanime` 0.9.214 / versionCode 255）：**42,196,945 B** / SHA-256 `2c4db07a9e812f9c70c50eafb0a5c35adf1474a19475092f567c557556a28fb0`。
