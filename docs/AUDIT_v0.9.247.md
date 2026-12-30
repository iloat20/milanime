# v0.9.247 审计：运行速度与内存占用专项

## 目标

延续端侧性能与内存优化。全部基准先复制 `assets/dict` 到 `/tmp` 再运行 release 探针，避免项目目录 FUSE 慢盘导致的假性尖刺；不改变词库版本（2.4.37）、不新增权限/依赖，仍只做全拼。

## 根因与改动

1. **逐键 3ms 假缩写整句尖刺（速度/分配主因）**
   - `looks_like_abbrev_phrase("zhon")` 会把正在输入的单音节前缀按 `zh+o+n` 切成两个缩写段，进入 `build_abbrev_phrases`，每次按键重放多段查询、bigram/charlm 组合（release 约 3ms，debug 约 9ms）。
   - `rust/src/engine.rs` 新增 `is_pinyin_syllable_prefix`；`rust/src/abbrev_phrase.rs` 在无撇号、全小写且整体是完整音节前缀时直接返回 false，不再合成整句。新增 `zhon/chon` 回归断言。
2. **内存上限收缩**
   - 全拼单键查询不需要九键批量解码留下的超大缓存：`LATTICE_SPAN_CACHE_CAPACITY` 512→64、`ROW_CACHE_CAPACITY` 128→64、`SENTENCE_DECODE_CACHE_CAPACITY` 96→48、`BIGRAM_MEMO_CAPACITY` 32768→8192。
   - `CorrectionIndex` 改为优先加载运行代次中的 `msime-pinyin.qj`（与 Session 同一文件/页缓存），不再把 assets 里的第二份 19MB 索引读进页缓存。
   - SQLite 页缓存上限：词库连接 2MiB→512KiB，用户日志与只读辅助库连接 2MiB→256KiB（词库本身已 mmap，页缓存只保留少量元数据/写入热页）。

## Release 主机基线对比（/tmp 词典副本）

| 指标 | v0.9.246 | v0.9.247 | 变化 |
|---|---|---|---|
| `frame_timeline_bench` 每键 p50 | 193.2us | 196.7us | 持平 |
| `frame_timeline_bench` 每键 p95 | 389.9us | 380.3us | -2.5% |
| `frame_timeline_bench` 每键 p99 | 3122.7us | 404.8us | **-87.0%（7.7x）** |
| `frame_timeline_bench` 每键 max | 4509.4us | 857.9us | **-81.0%** |
| 120/60Hz jank_frames | 0 / 0 | 0 / 0 | 持平 |
| `host_bench zhonggou` avg | 633.4us | 268.0us | **2.36x** |
| `host_bench zhonggou` p95 | 3226us | 419us | **7.7x** |
| `host_bench zhonggou` p99 | 3452us | 476us | **7.3x** |
| `smooth_bench zhonggou` 每键分配 | 147,090B | 43,289B | **-70.6%** |
| `mem_probe` 400 轮 RSS | 24,820KB | 22,300KB | **-10.2%** |
| `mem_probe` 0→50 轮增量 | 9,216KB | 6,528KB | **-29.2%** |

## 验证

- `cargo test --offline --quiet` 全部通过。
- `scripts/perf-regression.sh` 主机门禁通过。
- `scripts/verify-all.sh`、`./gradlew testDebugUnitTest assembleRelease`、签名与隐私检查全部通过后发布 v0.9.247。
- 说明：上述为主机确定性探针数据，真机仍以 Perfetto 为准；未宣称字面 100 倍，仅报告实测倍数与分位数。
