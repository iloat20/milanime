# PERF V0.9.85 — 引擎性能：离线索引可行性验证 + 现状基线

> 环境：host 2 vCPU / 4GB 容器，release `opt-level="z"`，LTO、codegen-units=1、strip=symbols；离线。
> 词典基准目录 `/home/user/Doubao/chats/38460722808620290/mtmp/dict`（2.0.46）；示例 `examples/host_bench.rs`。
> 历史基线见 `PERF_V0984.md`。

## 1. 结论摘要（如实）

**本轮 Rust 热路径尚未切换到离线索引后端，也尚未落地词格增量/剪枝；生产查询仍是既有 SQLite 路径。**
已完成：① 离线紧凑索引（IDXM v1）构建脚本与可行性验证（构建时间 / 体积 / 抽样一致性）；② 5 个诊断用特性隔离开关（默认全关 = 生产一致）；③ 基线分场景基准与热点归因复测；④ 回归、产物、符号核验全部通过。

**当前未达标**：单键同步路径 p50 仍约 17–21ms、p95 约 19–26ms，距目标 p50<5ms / p95<16ms 有明显缺口。离线索引后端接线、词格增量剪枝为下一轮工作（见 §7）。

| 目标 | 本轮实测（基线，生产 SQLite） | 是否达标 |
| --- | --- | --- |
| 单键同步 p95 < 16ms | 长串 26.3ms；混输 23.5ms；简拼 23.5ms；首键 19.1ms | 未达标 |
| p50 < 5ms | 长串 21.1ms；混输 21.3ms；简拼 21.5ms；首键 17.1ms | 未达标 |

## 2. 本轮改动清单

### 2.1 新增离线索引构建脚本（可复现，不联网）
- **`tools/build_pinyin_index.py`**：从 `msime-pinyin.db` 编译只读、可 mmap、零拷贝的紧凑前缀索引（IDXM v1，小端固定布局）。
  - 三段字符串 blob（key 全拼 / jp 简拼 / value 汉字词）+ 精确索引（按 key 字典序，二分）+ 简拼索引（按 jp 字典序）+ 行记录（value/jp/weight）。
  - 同 key 行按 weight 降序、value 升序稳定排序，结果可复现；精确全拼 / 简拼完全相等语义与原 SQLite 口径一致；前缀范围扫描由 Rust 侧在有序数组上完成。
  - 用法：`python3 tools/build_pinyin_index.py <msime-pinyin.db> <out.idx> [--verify-sample N]`。
- **未打包进 APK**：样本索引在 `mtmp/msime-pinyin.idx`（scratch）。Rust 加载后端尚未接线，故 `app/src/main/assets/dict/` 未新增 `.idx`，DictInstaller 清单/校验本轮不受影响；接线时再由主代理核对清单。

### 2.2 `rust/src/engine.rs`
- 新增 5 个诊断隔离开关，读环境变量，**默认全关 = 生产行为不变**，不参与候选排序/学习：
  `MILANIME_NO_FUZZY` / `MILANIME_NO_QUICK` / `MILANIME_NO_MIXED` / `MILANIME_NO_AUTOCORRECT` / `MILANIME_NO_PERSONAL`。
- `DICT_CONTENT_ID = "dict-v2_0_46"`（对应词库 `DATA_VERSION=2.0.46`），未回退到 `v2_0_45`。
- 热路径算法、排序、纠错分桶、学习/恢复语义本轮未改动。

### 2.3 上一轮已落地（保持，勿回退）
- crate / cdylib 名 `milanime`；产物 `libmilanime.so`；旧 `libmilanime.so` 已删。
- JNI 导出 15 个 `Java_com_milanime_NativeBridge_*`，与 Kotlin `NativeBridge.kt` 一一对应。

## 3. 离线索引可行性验证（对 assets 2.0.46 词典实测）

| 项 | 数值 |
| --- | --- |
| 内置词库行数 | 581 431 |
| 全拼 distinct key | 437 306；简拼 distinct jp | 106 136 |
| 原始 `msime-pinyin.db` | 40.51 MB |
| 索引 raw 体积 | **34.15 MB**（0.84× DB） |
| ├ key_blob | 6.38 MB |
| ├ jp_blob | 1.71 MB |
| ├ val_blob | 5.14 MB |
| ├ exact_arr | 5.81 MB |
| ├ jp_arr | 5.81 MB |
| └ rows_arr | 9.30 MB |
| gzip 压缩后 | **14.01 MB**（zstd 预计更低，离线环境无 zstandard 模块未测） |
| 离线构建耗时 | 4.1 s（Python sqlite3 顺序读 + 排序 + 打包） |
| 一致性抽检 | 随机 3000 个全拼 key，索引返回 (value, weight) 集合与 SQLite **0 不一致** |

**结论**：方案可行。raw 体积 ≤ 原 DB（0.84×）；压缩后约 14MB，落在「十几 MB」量级。接线时建议：字符串 blob 用 zstd/gzip 解压后一次性载入或 mmap 解压段；行记录/索引数组保持固定偏移供零拷贝二分。

### 3.1 接线契约（供下一轮 Rust 后端实现）
- 注入点：`vendor/msime-engine/src/dictionary/pinyin.rs` 的 `PinyinDatabase`（所有 SQLite 行读取经 `rows()/visit_rows_until()`）。
- 新增 `Option<PrefixIndex>`；索引文件缺失/加载失败自动回退既有 SQLite 路径（默认回退）；不破坏 `init/prepare_runtime_paths/代次目录`机制。
- 覆盖查询：精确全拼等值、简拼 jp 等值、首字母/key 前缀范围、续接音节前缀；fuzzy 模糊音走索引扩展而非全表 LIKE。
- 用户自造词 / 个人调频 / 学习短语仍走引擎现有内存/日志路径，索引只服务内置 pinyin.db 行。
- 许可证 / README 保留：索引为原 GPL-3.0 + 混合许可数据的派生打包，须随 `licenses/` 一并分发。

## 4. 基线分场景基准（生产 SQLite，本轮复测，host_bench 25 轮）

| 场景 | keys | avg µs | p50 µs | p95 µs | p99 µs | max µs |
| --- | --- | --- | --- | --- | --- | --- |
| 长串 `jintiantianqizhenhaowomenyiqichukuaiba` | 38 | 21 916 | 21 124 | 26 255 | 43 186 | 53 140 |
| 中英混输 `nihaomeeting` | 12 | 21 429 | 21 347 | 23 499 | 24 300 | 77 677 |
| 纯简拼 `wsjyw` | 5 | 20 949 | 21 473 | 23 460 | 24 406 | 24 594 |
| 首键 `n` | 1 | 17 231 | 17 129 | 19 103 | 19 148 | 19 148 |

### 4.1 分段 p50（µs，vendor 11 段探针；仅列活跃段）

| 场景 | refresh | dict | fuzzy | mixed | quick |
| --- | --- | --- | --- | --- | --- |
| 长串 | 8 787 | 8 617 | 4 235 | 11 990 | 4 333 |
| 混输 | 8 868 | 8 700 | 4 244 | 12 124 | 4 375 |
| 简拼 | 9 021 | 8 854 | 4 330 | 12 147 | 4 388 |
| 首键 | 9 100 | 8 954 | 4 416 | 8 007 | 4 443 |

归因：最大单段仍是 mixed 混排管线（约 12ms），其次 dict 词典查询（约 8.6–9.0ms）；fuzzy 与 quick 各为约 4.2–4.4ms 的高频固定成本；scheme 按键追加 ≈ 1µs。首键单字母也已付 dict≈9ms + mixed≈8ms，说明成本来自「每键全量重算查询/混排」，而非组合长度累积。

口径局限：温缓存回放下 series/segment/lattice 缓存命中，冷启动 SQL 行读与晶格解码成本未采样；decode/sql/english/personal 探针未激活或未落地，需下一轮补冷启动基准与细分探针。

## 5. 回归验证（本轮）

### 5.1 编译 / 测试
- `cargo build --release --all-targets --offline`：无 warning / error。
- `cargo test --release --offline`：**7 passed, 0 failed**（build_phrase_entries、initials_of_key、syllables 排序、rerank 稳定、rerank kv 复用、bad header、prune learning）。

### 5.2 `host_smoke`（mtmp 2.0.46 词典）
- init → true；`nihao` 首键→二键，select(0) → **「你好」**；上屏后联想激活。
- 神经重排 off/on 首选一致：**「今天天气真好」**；短语保留=true；学习 off/on 短语恢复=true；shutdown 完成。

### 5.3 `correction_probe`
- `zongguo`（zh/z 模糊）首选 **「中国」**；`qindian` 命中「轻点 / 清点 / 庆典 / 请点」。
- `bianxiao` 高排名含 **「变小」**；`o'o'y` / `na'a's's'x` / `nax` / `oy` / `wudu` 等非法串探针返回 `[]`，不误纠；`q'w'd'w` 不误纠。

### 5.4 新词库抽检（host_eval，默认 / `--english` 混输两口径）

| 输入 | 既定 | 本轮观察 |
| --- | --- | --- |
| `gupiao` | 股票 | ✓ 首选「股票」 |
| `damoxing` | 大模型 | ✓ 首选「大模型」 |
| `ipo` | IPO | ✓ `--english` 首选「IPO」 |
| `deepseek` | deepseek | ✓ `--english` 首选 |
| `chatgpt` | ChatGPT | ✓ `--english` 首选「ChatGPT」 |
| `aigc` | AIGC | ✓ `--english` 首选「AIGC」 |
| `ai` | AI | `--english` 第 2 位「AI」（首 2 位受拼音短音节 minimum_prefix 约束，与既有口径一致） |
| `kline` | K线/Kline | `--english` 含「Kline」 |
| `etf` | ETF | 英文行在 english.db 存在（weight 20000），但本探针路径未上浮到首页（既有英文混输召回行为，非本轮改动引入） |
| `kxian` | K线 | english.db 有 `kxian→K线`，本探针路径未上浮（同上） |
| `aijinlong` | AI金龙 | english.db 有 `aijinlong→AI金龙`，本探针路径未上浮（同上） |

> etf / kxian / aijinlong 英文候选未上浮属既有引擎英文混输召回与前缀约束问题，与本轮性能改动无关；建议下一轮在英文混输链路单独核查。

## 6. 产物与符号核验

- 产物：`app/src/main/jniLibs/arm64-v8a/libmilanime.so`（7.2MB，2026-12-19 01:03，由 `./scripts/build-rust.sh` 交叉编译）。
- 旧 `libmilanime.so` **不存在**；目录内仅 `libmilanime.so`。
- `nm -D`：`Java_com_milanime_NativeBridge_*` **恰好 15 个**；`milanime / com_example / example_` 导出 **0 个**。
- 15 符号：init / prepare / probeCorrections / pruneLearning / pushKeySnapshot / pushSequenceSnapshot / reset / resetLearning / selectSnapshot / setLearningEnabled / setNeuralRerankEnabled / setPredictionAllowed / setRescoringContext / shutdown / snapshot。

## 7. 剩余瓶颈与下一轮（2+1）

1. **离线索引后端接线**：按 §3.1 契约在 `PinyinDatabase` 注入 IDXM 只读后端，env/配置开关 `enableNewBackend`，索引缺失或失败回退 SQLite；先在精确全拼 / 简拼 / 首字母前缀三类查询上替换，fuzzy 走索引扩展。
2. **词格解码增量 + 剪枝**：沿相邻键前缀继承 series/词格，退格回退上一快照；限制每键扩展宽度 / 状态数 / 查询行数；消除重复 prepare 与每键 String/Vec 分配；补 english/prefix/position 细分探针。
3. **mixed / quick 瘦身**：短语表为空且无学习短语时短路跳过 quick DB；缓存 code→结果；拆分「其他 mixed ≈ 8ms」内部占比。
4. **基准补全**：冷启动（清缓存首句）SQL/晶格解码成本；英文分场景；多次取中位消除容器调度抖动。
5. 索引打包：接线验收通过后，将 `.idx`（建议压缩段 + 固定偏移数组）放入 `app/src/main/assets/dict/`，核对 DictInstaller 文件清单与校验；APK 体积前后对比在打包后补测。

## 8. 约束对照

| 约束 | 本轮状态 |
| --- | --- |
| 基线永在 / 增强可选 | ✓ 生产仍走既有 SQLite，未删功能、未绕过候选 |
| 精确 vs 纠错分桶 | ✓ 未改动 |
| 索引缺失可回退 SQLite | ✓ 后端尚未接线；接线契约要求默认回退（§3.1） |
| 不破坏候选质量与学习/恢复语义 | ✓ smoke/probe/抽检通过；内部学习函数保留 |
| 热路径零分配 | ✗ 未处理（列入下一轮缓冲复用） |
| 只改 rust/，不动 Kotlin/Android | ✓ 未改任何 Kotlin；assets 词典未改（只读参考） |

## 9. 未解决风险

- 离线索引尚未在 Rust 侧接线，本轮收益为 0；§4 数字即生产现状基线。
- vendor 全量单测因离线缺 `wana_kana` 依赖无法运行（`-p msime-engine` 非 workspace 成员）；本轮仅经 workspace 编译 + 主机 smoke/probe/抽检验证。
- 温缓存口径低估冷 SQL / 晶格解码成本；etf/kxian/aijinlong 英文召回上浮待下一轮英文链路核查。
