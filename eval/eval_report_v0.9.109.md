# v0.9.109 词典运行时收敛：IDXM 单文件 + 最小 schema 壳

日期：2026-12-20。目标：消除 GitHub 对 `app/src/main/assets/dict/msime-pinyin.db`（初始提交历史 blob 73,920,512 B / 70.5 MiB）的大文件告警，并把 APK 内重复的完整 SQLite 词库去掉，同时不牺牲现有 `msime-engine` 的候选能力。

## 1. 运行时语义边界（IDXM 承载什么、壳库保留什么）

| 数据/能力 | 运行时位置 | 说明 |
| --- | --- | --- |
| 581,480 条内置词条 `key / jp / value / weight` | `msime-pinyin.idx`（IDXM v1，37,645,674 B） | exact、key 前缀、`jp` 简拼、词网格跨度/batch、单字母展开、续词预测、单字存在、`find_weight` 全部走索引 |
| 11 组模糊音等价类 | Rust 引擎算法表（`pinyin` 模块） | 不是词库数据，无需进 IDXM |
| 简拼展开 | IDXM `jp_arr` + 前缀段 | `query_jianpin_codes*` 已有索引分支 |
| 联想/续词 | IDXM `key_blob` 前缀扫描 + 个人 ngram store | `query_next_words` 与后台预取线程已接 IDXM；个人上下文仍在用户数据 |
| 学习/用户词/个人调频/删除墓碑 | `msime_user.db` 日志 + 代次工作副本 | 既有学习路径不变，运行期写入不要求基础表有 58 万行 |
| 句模型 / bigram / trigram / rerank / sentence-model | 各自独立二进制资产 | 大小与格式未改动，不依赖主 SQLite 词条 |
| 快捷短语 `quick_parases`（8 行示例） | 壳库 `msime-pinyin.db`（2,359,296 B） | 仅 8 行，普通组字热路径有缓存；非全表扫描 |
| 表结构 / metadata / 部分 SQLite 兜底 | 壳库 `msime-pinyin.db` | 供 `msime-engine` 代次复制、journal 回放、`quick_parases`、以及索引缺失时回退旧 SQLite 路径 |

壳库生成脚本：`tools/build_runtime_shell_db.py`（复制原库全部表/索引定义、`metadata`、`quick_parases`，断言 `tbl_*` 行数为 0，VACUUM）。完整 SQLite 构建源保留在 `tools/lexicon/msime-pinyin.full.db.gz`（17,839,230 B，**不进 APK**），可解压后重建 IDXM 或壳库。

## 2. 权重精度与候选一致性

- 全库 581,480 行权重范围 `0 .. 454,876,841`，全部落在 i32 内；IDXM 原样存 i32，无量化/截断。
- 现有 `msime-pinyin.idx` 与完整 SQLite 随机 2000 键样本校验：`checked=2000, mismatches=0`；索引行数 `rows=581,480, exact=581,480, jp=581,480`。
- 固定 19 组输入（`n/ni/shi/zhong/zhongguo/nihao/jintian/jintiantianqi/长句/nh/zhg/nssd/nasasx/sjakanzn/bianxiao/woshiceshi/zhongguorenmin/shijian/mingtian`）共 152 个按键步，对比完整 SQLite 目录与“壳库 + IDXM”目录的每步候选数与前 12 候选：除一条随运行时间变化的时钟候选（`17:41:54` vs `17:41:55`）外完全一致。
- `host_smoke` 全流程（候选、选词、单字、短语、学习开关、重置学习、神经重排）完整库与壳库输出一致，仅耗时数字不同。

## 3. 冷启动与 mmap（host x86_64，3 次新目录冷启动）

| 指标 | 完整 SQLite | 壳库 + IDXM |
| --- | --- | --- |
| `init` 中位数（含首次代次复制） | 293.7 ms | 182.9 ms |
| 首键 `n` 中位数 | 88.9 µs | 82.3 µs |
| 次键 `i` 中位数 | 312.1 µs | 316.2 µs |

说明：两侧运行同一个 IDXM mmap 路径，主要差异是代次目录少复制约 38 MB 的完整 SQLite；host 数据不是真机 Perfetto，Android 真机冷启动仍标为 BLOCKED，需真机采集。

## 4. 回滚与双读

- 旧 SQLite 读路径全部保留在 `PinyinDatabase` / 各查询方法中：`PrefixIndex::load` 返回 `None` 时自动回退既有 SQLite 实现（`query_initial`、`query_next_words*`、`han_char_exists`、`find_weight` 等新增分支同样带 else 路径）。
- 由于壳库不再含词条，回滚完整 SQLite 时：`gunzip -c tools/lexicon/msime-pinyin.full.db.gz > app/src/main/assets/dict/msime-pinyin.db` 即可恢复旧资产；无需改 Rust 代码。`msime-pinyin.idx` 可继续保留或删除。
- `DATA_VERSION=2.0.49` / `DICT_CONTENT_ID=dict-v2_0_49` 同步；`DictInstaller` 安装新版本后会清理 `filesDir/msime/user/dictionaries/` 下旧代次目录，学习日志仍在 user 目录由引擎回放。

## 5. 许可证

- 未更改任何词典数据/许可文件；`assets/dict/licenses/` 全部继续随 APK 打包（GPL-3.0、CC BY 4.0 等 NOTICE 保留）。
- 完整 SQLite 源压缩包与 IDXM 同样是 rime-ice / rime-wanxiang 等来源，`tools/lexicon/SOURCES.md` 已注明；Git 历史清理只减小仓库体积，不消除已分发二进制/源码的署名与许可证义务。

## 6. 体积拆解（净收益）

| 项目 | v0.9.108 | v0.9.109 | 变化 |
| --- | --- | --- | --- |
| `msime-pinyin.db` 原始资产 | 40,513,536 B | 2,359,296 B | −38,154,240 B |
| APK 内 `msime-pinyin.db`（Deflate） | 17,861,455 B | 18,594 B | −17,842,861 B |
| APK 内 `msime-pinyin.idx`（Deflate） | 15,791,502 B | 15,791,502 B | 不变 |
| release APK | 77,764,038 B | 59,921,178 B | **−17,842,860 B（−22.9%）** |
| debug APK | 81,269,476 B | 61,888,556 B | −19,380,920 B |
| 设备首次安装解压（主词库） | 40.5 MB | 2.3 MB | −38.15 MB |
| 完整 SQLite 源（不进 APK） | — | `tools/lexicon/msime-pinyin.full.db.gz` 17.8 MB | 仅在仓库供离线重建 |

`msime-pinyin.idx`、bigram、trigram、english、sentence-model 均未挪动/重编码；APK 净减少约 17.84 MB，设备解压空间净减少约 38.15 MB。

## 7. 验证与产物

- Rust：`cargo test --release --offline --lib --tests -j 1` 通过（11 个 test target，无失败）。
- Kotlin：`testDebugUnitTest` 311 tests / 0 failures / 0 errors；`assembleRelease` / `assembleDebug` 成功。
- `scripts/check-privacy.sh` 9 项全部 OK；`aapt2`：`com.milanime` `versionCode=150` `versionName=0.9.109`；`zipalign -c 4` 通过；签名证书 SHA-256 沿用 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。
- 交付：`milanime-v0.9.109.apk`（59,921,178 B，SHA-256 `4addfb4fa28ec855acd687bd37c6aaa98e56bf93e8f7815d23211c8791b6134a`）、`milanime-v0.9.109-debug.apk`（61,888,556 B，SHA-256 `10966549577ff385c92a3993195f120d215c2b36591b54bc5be22777987070b1`）。