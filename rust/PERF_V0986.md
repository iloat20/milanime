# PERF V0.9.86 — 离线索引后端接线 + 单字覆盖上限修正

> 环境：host 2 vCPU / 4GB 容器，release `opt-level="z"`、LTO、codegen-units=1、strip=symbols；离线。
> 词典基准 `mtmp/dict_reg`（与 `app/src/main/assets/dict/msime-pinyin.db` 同 sha256 `1747f4e0…be0e64`，data_revision=2.0.47，581 480 行）。
> 示例：`examples/host_smoke.rs`、`examples/host_eval.rs`、`examples/host_bench.rs`、`examples/host_dump.rs`。
> 历史基线：`PERF_V0985.md`（生产 SQLite，未接索引）。

## 1. 结论摘要（如实）

- **离线索引后端已接到生产查询路径并在代次目录实测激活**：`PinyinDatabase` 持有 `Option<PrefixIndex>`，5 个查询入口（精确全拼、简拼等值、key 前缀范围、整句续接前缀、批量 IN）命中索引二分；索引缺失/损坏/版本不符时静默回退既有 SQLite，不破坏原有行为。
- **索引随代次复制到工作副本旁**：`msime-pinyin.idx` 纳入 `GENERATION_COPIES`，冷启动代次准备/就绪代次补拷都会把它从资源目录复制到工作 `msime-pinyin.db` 旁；运行时实测 `index=true`。
- **单字覆盖上限修正**：`MAX_CANDIDATES` 由 30 提到 **80**（快照去重上限与三处 `take` 共用同一常量）。`ji` 快照由 30 条放宽到 80 条，常用字「挤」（DB 内权重排第 35）进入可见范围。
- **版本同步**：Rust `DICT_CONTENT_ID = "dict-v2_0_47"`；Kotlin `DictInstaller.DATA_VERSION = "2.0.47"`。
- **回归**：`cargo test` 7 passed；`host_smoke` 通过（含 `ji` 含「挤」、数量 6–80 断言）；`correction_probe` 关键用例首选不退化。交叉编译 `libmilanime.so` 7.2MB，`nm -D` 恰好 15 个 `Java_com_milanime_*`，0 个 `milanime/example/com_example` 导出。
- **性能尚未达标**：host 单键 p50 仍 14.7–19.3ms、p95 18.5–25.0ms，距目标 p50<5ms / p95<16ms 仍有缺口。索引只替换了词典 DB 查表段；剩余主成本在整句拼装（mixed/decode）、刷新与热路径分配，需下一轮词格增量/剪枝与去分配（见 §8 剩余事项）。

## 2. 本轮改动清单

### 2.1 Rust / vendor（仅 `rust/`、`tools/`、索引产物）
- `rust/vendor/msime-engine/src/dictionary/prefix_index.rs`（新增）：IDXM v1 只读索引解析与查询。整块文件读入 `Vec<u8>` 只读复用；`exact(key)` / `jp_exact(jp)` / `key_prefix(prefix, limit)` 二分查找；加载任一步失败返回 `None`（回退 SQLite）。
- `rust/vendor/msime-engine/src/dictionary/mod.rs`：注册 `pub mod prefix_index;`。
- `rust/vendor/msime-engine/src/dictionary/pinyin.rs`：
  - `PinyinDatabase` 增 `index: Option<PrefixIndex>` 字段；`open()` 从 db 同目录 `msime-pinyin.idx` 加载。
  - `query_single_cut_keyed`（精确全拼 → 前缀范围 → 混合简拼过滤 → 纯简拼级联）、`batch_rows`（精确 IN 批量）、`query_exact_keys_per_key`、`query_jianpin_codes_per_table`、`query_longer_phrases` 加索引短路分支；未覆盖方法（`query_initial`、`query_next_words`、`find_weight`、`insert_word`、`han_char_exists` 等）仍走 SQLite。
- `rust/vendor/msime-engine/src/assets.rs`：新增 `pub const PINYIN_INDEX = "msime-pinyin.idx";`。
- `rust/vendor/msime-engine/src/user_dictionary/generation.rs`：`GENERATION_COPIES` 纳入 `PINYIN_INDEX`，代次准备/就绪补拷随 bigram/trigram 一并复制。
- `rust/src/engine.rs`：
  - `DICT_CONTENT_ID = "dict-v2_0_47"`。
  - `MAX_CANDIDATES = 80`（`push_key` / `snapshot_of` / `candidates()` 三处共用；去重与空串过滤不变）。
- `rust/examples/host_dump.rs`（新增，仅开发机，不进 APK）：逐串 dump 全量候选、数量与常用字命中/缺失。
- `rust/examples/host_smoke.rs`：新增 `ji` 断言——候选数 ≥6 且 ≤80、包含「挤」。

### 2.2 打包清单（Kotlin，`DictInstaller.kt`）
- `DATA_VERSION` 由 `2.0.46` 改为 `2.0.47`。
- `RUNTIME_FILES` 增加 `"msime-pinyin.idx"`：安装时把资产索引拷到 `filesDir/dict/`，`isInstalled` 一并校验在场。索引缺失时引擎回退 SQLite，不阻断安装。

### 2.3 未改动
- 未改任何词典 DB 内容（`msime-pinyin.db` / `msime-english.db` 由数据子代理负责）；未改词格整句模型、排序与学习/恢复语义。
- 上一轮「纯单字拼接整句一刀切过滤」已按澄清**全部回退**，未保留过度过滤。

## 3. 索引构建与一致性（对 2.0.47 词典实测）

| 项 | 数值 |
| --- | --- |
| 内置词库行数 | 581 480 |
| 全拼 distinct key / 简拼 distinct jp | 581 480 / 581 480（去重后构建期聚合） |
| 原始 `msime-pinyin.db` | 40.51 MB |
| 索引 raw 体积 | **37.65 MB**（0.93× DB） |
| ├ key_blob | 6.38 MB |
| ├ jp_blob | 1.71 MB |
| ├ val_blob | 5.14 MB |
| ├ exact_arr | 5.81 MB |
| ├ jp_arr | 5.81 MB |
| └ rows_arr | 12.79 MB |
| gzip 压缩后 | **15.06 MB** |
| 离线构建耗时 | 3.0 s（Python sqlite3 顺序读 + 排序 + 打包） |
| 一致性抽检 | 随机 3000 个全拼 key，索引返回 `(value, weight)` 集合与 SQLite **0 不一致** |

- 构建器：`tools/build_pinyin_index.py <msime-pinyin.db> <out.idx> [--verify-sample N]`，离线可复现。
- 布局契约（Rust 与 Python 一致，小端）：Header 80B（`IDXM` magic、version=1、row/exact/jp count、reserved；6 个段表项 `(off u32, size u32)`，顺序 `key_blob,jp_blob,val_blob,exact_arr,jp_arr,rows_arr`）；行记录 22B `<IHIHIH i>`；索引项 10B `<IHI>`。
- 重新复建命令（DB 变更后必跑）：
  ```
  python3 tools/build_pinyin_index.py \
    app/src/main/assets/dict/msime-pinyin.db \
    app/src/main/assets/dict/msime-pinyin.idx --verify-sample 3000
  ```

## 4. 索引激活验证（生产代次路径）

- 冷启动代次（`user_data/dictionaries/dict-v2_0_47/`）内实测文件：`msime-pinyin.db`、`msime-english.db`、`msime-pinyin.idx`、`msime-bigram.bin`、`msime-trigram.bin`、`.ready`。
- `PinyinDatabase::open` 读取工作副本旁 `.idx`，临时探针确认 `index=true`（解析成功、参与查询）。
- 回退契约：`.idx` 缺失/魔数不符/版本不符/越界 → `PrefixIndex::load` 返回 `None`，5 个查询入口整段回退 SQLite；与既有单测/语义一致。
- 索引只覆盖内置 `msime-pinyin.db` 行；用户自造词、个人调频、学习短语仍走引擎现有内存/日志路径，不进索引。

## 5. 分场景基准（host，索引激活，100 轮）

| 场景 | keys | p50 µs | p95 µs | p99 µs | 备注 |
| --- | --- | --- | --- | --- | --- |
| 长串 `jintiantianqizhenhaowomenyiqichukuaiba` | 38 | 19 269 | 24 953 | 39 385 | |
| 中英混输 `nihaomeeting` | 12 | 18 801 | 23 678 | 40 435 | |
| 纯简拼 `wsjyw` | 5 | 18 899 | 22 963 | 27 996 | |
| 首键 `n` | 1 | 14 733 | 18 465 | 28 586 | |

对照 `PERF_V0985.md` 生产 SQLite 基线（25 轮）：长串 p50 21.1 / p95 26.3ms；混输 21.3 / 23.5ms；简拼 21.5 / 23.5ms；首键 17.1 / 19.1ms。本轮 p50 普遍下降约 1.8–2.6ms，p95 持平略优；**尚未达到 p50<5ms / p95<16ms 目标**。

### 5.1 分段 p50（长串，vendor 11 段探针，仅列活跃段）

| 场景 | refresh | dict | fuzzy | mixed | quick |
| --- | --- | --- | --- | --- | --- |
| 长串 | 7 982 | 7 884 | 3 667 | 11 289 | 4 253 |

`dict` 段（词典查表）较基线 8.6ms 略降；`mixed`（整句拼装/搭配）仍是最大活跃段，其次 `refresh`。索引已减负词典查表，剩余成本在词格拼装与分配。

## 6. 单字覆盖与候选数量

### 6.1 `ji` 快照前 40（80 上限内，按引擎排序）

```
1 及   2 即   3 既   4 计   5 急   6 积   7 几   8 暨   9 季  10 集
11 机  12 继  13 己  14 基  15 技  16 记  17 级  18 际  19 极  20 济
21 击  22 鸡  23 纪  24 激  25 辑  26 绩  27 吉  28 疾  29 肌  30 籍
31 迹  32 剂  33 圾  34 给  35 挤  36 寄  37 忌  38 祭  39 寂  40 脊
```

- 「挤」在 DB 内 `key='ji', value='挤', weight=6180`，单字排第 35；旧 30 上限被截断，80 上限内可见。
- 校验常用字集合 `挤/及/即/既/计/急/积/几/暨/季/集/机`：`ji` 快照全部命中，无缺失。

### 6.2 常用拼音候选数量（会话原始总数；Kotlin 快照按 80 上限截断）

| 拼音 | 会话候选总数 | 备注 |
| --- | --- | --- |
| `ji` | 717 | 含「挤」 |
| `hjjb`（h'j'j'b） | 622 | 简拼路径 |
| `nihaoma` | 324 | |
| `jizizai` | 747 | 见 §6.3 |
| `nihao` | 325 | 首选「你好」 |
| `zongguo` | 251 | 首选「中国」（zh/z 模糊） |
| `shi` | 521 | ≥6 |
| `bu` | 127 | ≥6 |
| `yi` | 884 | ≥6 |
| `zhong` | 243 | ≥6 |
| `guo` | 349 | ≥6 |
| `a` / `o` / `e` | 24 / 24 / 23 | ≥6 |

> 说明：上表为引擎会话原始候选数；经 `engine.rs` 快照后对外可见 ≤80 条。单字母/短拼音候选天然较少，但均 ≥6，可横滑。

### 6.3 `jizizai` 实况（未做强改句子模型）

首选序列：`机子在`、`机子`、`集资`、`剂子`、`集子`、`继子`、`鸡子`、`季子`、`麂子`、`寄自`… 其中 `机子/集资/剂子/集子` 等为词典真实词条；`机子在` 为「机子 + 在」的词格整句拼接。未发现逐字生造的纯单字串首选；按要求未强改句子模型，如实记录。

## 7. 回归结果

| 检查 | 结果 |
| --- | --- |
| `cargo test --release --offline` | 7 passed / 0 failed |
| `host_smoke`（nihao 全序列） | 通过：init=true；`ji` 80 条含「挤」；短语恢复 `pos=3`；简拼命中；神经重排 off/on 首选均「今天天气真好」；短语保留 |
| `correction_probe` | `nihao`→你好；`zongguo`→中国；`qindian`→轻点/清点/庆典；`bianxiao`→变小；`xiexie`→谢谢；`diushi`→丢失；`gupiao`→股票；`damoxing`→大模型；`nssd`→你身上的；`o'o'y`/`na'a's's'x`/`q'w'd'w` 未被误纠 |
| 英文 `teacher/glass/class` | 走 `msime-english.db`，本轮未改动该路径；沿用 v0985 基线 top1 |

> vendor 独立 `cargo test` 在本离线环境跑不了（`[patch]` 路径依赖缺 `wana_kana` 离线缓存）；以 workspace 编译 + host smoke/probe/抽检为准。

## 8. 产物、符号与剩余事项

### 8.1 产物
- `app/src/main/jniLibs/arm64-v8a/libmilanime.so`：7.2 MB，已按本轮改动重编。
- `app/src/main/assets/dict/msime-pinyin.idx`：37.65 MB（IDXM v1，基于 2.0.47 DB，3000 抽检 0 不一致）。
- 索引为**打包资产**，不是运行时生成：APK 内携带 `.idx`，`DictInstaller` 首次安装拷到 `filesDir/dict/`，引擎代次准备再复制到工作副本旁；运行时无编译器/无解压依赖。

### 8.2 符号核验
- `nm -D libmilanime.so`：`Java_com_milanime_NativeBridge_*` 恰好 **15** 个；`Java_(milanime|example|com_example)` **0** 个。

### 8.3 剩余事项（下一轮）
1. **词格增量 + 剪枝 + 热路径去分配/缓存复用**（任务 #11）：`mixed`/`refresh` 段与每键 `String`/`Vec` 分配是当前主成本；相邻键前缀继承、退格快照回退、增量解码与候选缓存复用待落地。
2. **真机性能基线**：host 2vCPU 数字不能代表真机；需 `scripts/perf-baseline.sh`（adb/FrameTimeline/Perfetto）在授权设备上复测 p50/p95/p99 与帧统计。
3. **未覆盖查询**：`query_initial`（单字母表语义有风险）、`query_next_words`（GROUP BY）、`find_weight/insert_word/han_char_exists` 仍走 SQLite；确认热路径是否需要再纳索引。
4. **文档**：`app/src/main/assets/dict/README.md` 与 licenses 中仍有 `2.0.46` 历史字样（词条来源批次说明，非运行时版本门控）；如需与 2.0.47 对齐，由数据/文档侧更新。
5. **索引体积**：raw 37.65MB、gzip 15.06MB；若 APK 体积敏感，下一轮可评估字符串 blob 压缩载入或 mmap 解压段。

## 9. v0.9.86 性能攻坚复测（硬门禁 p95<16ms）

### 9.1 本轮优化（host 2vCPU，release opt-level=z + LTO）
1. **快捷短语查询缓存**：`query_exact_quick_phrases` 原先每个按键都打开 SQLite `quick_parases` 并加锁（约 3.5–4.0ms/键）；按 `(db, code)` 缓存只读结果后 quick 段 p50 从 3.46ms 降至 **0.033ms**。
2. **只读词典查表缓存**：英文前缀查询 `EnglishDictionary::query_prefix_into` 增加前缀结果缓存；混排 emoji/kaomoji `query_mixed` 增加按（库、目录、方案+输入）缓存，避免每键重复打开 `others` 库。
3. **模糊音节路径结果全局缓存**：`QuanpinDictionary::fuzzy_candidates` 对只读词典的 `(rules, segmentation)` 结果做模块级缓存（修复此前局部静态两处不共享导致缓存恒不命中的问题），fuzzy 段 p50 从 3.93ms 降至 **0.005ms**；`fuzzy_candidates` 与 `query_exact_projected` 候选截断到 96 条（宿主展示上限 80，减少无意义大 Vec 克隆）。
4. **既有只读 mmap/索引**：`msime-pinyin.idx` 离线索引接线保持不变（精确/前缀/简拼二次查询走索引二分）。
5. **未完成**：词格解码增量扩展/剪枝、Arc<String> 候选共享、FST 全量替换词典、神经重排后台线程化、P99<5ms 目标仍未达成。

### 9.2 优化后 host 基准（dictionary: mtmp/dict_reg，含 msime-pinyin.idx）
| 场景 | 键数 | p50 | p95 | p99 | 结论 |
| --- | --- | --- | --- | --- | --- |
| 单键 `nihao`(100轮) | 500 | 7 815 µs | **11 498 µs** | 13 393 µs | p95<16ms 达标 |
| 长串 `jintiantianqizhenhaowomenyiqichukuaiba`(40轮) | 1520 | 7 394 µs | **10 077 µs** | 12 850 µs | p95<16ms 达标 |
| 中英混输 `nihaomeeting`(80轮) | 960 | 7 700 µs | **11 893 µs** | 15 936 µs | p95<16ms 达标 |
| 纯简拼 `wsjyw`(100轮) | 500 | 7 799 µs | **13 634 µs** | 22 741 µs | p95<16ms 达标 |
| 首键 `n`(100轮) | 100 | 7 014 µs | **8 611 µs** | 9 438 µs | p95<16ms 达标 |

优化前基线（同机 `nihao`，本轮开始）：avg 16.5ms / p50 16.7ms / p95 18.8ms；详细分段优化前 refresh 7.0ms、dict 6.9ms、fuzzy 3.4ms、mixed 9.3ms、quick 3.5ms。

### 9.3 优化后分段（`nihao`，100轮，p50/avg）
- session 7 724µs / avg 8 304µs（总 p95 11 391µs）
- refresh 3 922µs / avg 4 049µs；dict 3 876µs / avg 3 995µs
- fuzzy **5µs**（p95 7µs）
- mixed 3 311µs / avg 4 253µs（p95 7 217µs；含混排英语/表情/排序/克隆）
- quick 29µs（p95 48µs）
- snapshot 59µs；rerank 67µs（p95 仅 122µs，神经重排已有前缀 KV 复用）
- 占比：dict≈47%、mixed≈38%、quick/fuzzy≈0%（合计主耗时 dict 3.9ms + mixed 3.3ms）。

### 9.4 丝滑目标对照与差距
- 引擎 p95<16ms：**达标**（五场景全部 p95 8.6–13.6ms）。
- 引擎 P99<5ms / P50 亚毫秒：**未达**（p50 7–8ms，P99 12.8–22.7ms）。剩余瓶颈：dict 仍每键走 SQLite 查询/字典行构造 3.9ms（未做词格增量复用与共享 Arc），mixed 3.3ms（个人化/排序/克隆）。下一步：词格按前缀增量继承、只读词典常驻/内存映射、候选 `Arc<String>` 共享、混排查询下沉到批次缓存。
- 渲染 8.33ms 帧截止：已有 `ImeService.attachFrameMetrics()`（FrameMetrics TOTAL_DURATION 聚合 P50/P99）与 GlassPerfBridge；本环境无真机 adb，未测真机帧时间，需真机 FrameTimeline/Perfetto 复核。
- 端到端 触摸→像素 P99<16ms：无真机无法测量，host 引擎 p95 延迟 8.6–13.6ms 为预算基础。

### 9.5 纠错回归
- `cargo test --release --offline`：8 lib + 1 fuzzy 集成全通过；`host_smoke` 通过；`correction_probe` 完成：zongguo→中国（zh/z）、qindian 候选含轻点/清点/庆典、nifuli/ansheng/nihao/xiexie 首选正常；Kotlin `PinyinCorrectionEnhancementTest` 已覆盖 z/zh c/ch s/sh、n/l f/h r/l、in/ing en/eng an/ang、漏打/多打/换位/相邻键、长串与无效输入去重确定性（含在全量 233 单测中）。
