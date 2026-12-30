# v0.9.252 输入热路径派生索引离线化

## 触发

v0.9.251 把简拼索引从「首次全库排序」降为「按首字母分桶惰性构建」后，用户继续追问：
是否还有某个底层机制值得检查，从根源上更稳妥地解决输入卡顿。复查结论是：
**QJ 词典是只读 mmap 资产，但多个由它决定的不可变派生索引仍在首次查询热路径里临时构建**。
v0.9.251 的按桶惰性构建只是把同类问题缩小，并没有消灭这类模式本身。

## 根因审计

| 派生索引 | 触发路径 | 首次成本 | 问题 |
|---|---|---:|---|
| `QjIndex::jp_buckets`（v0.9.251） | 输入混合简拼 `ni'y` / `ka'y` | 2–3ms | 首字母桶仍要在按键线程首次排序 |
| `QjIndex::single_char_values: OnceLock<HashSet<String>>` | 首次句子学习 `online_word_matches_reading` → `knows_han_char` → `contains_single_char` | 37.4ms | 扫描全部键和 slot 组装单字集合 |
| `CorrectionIndexInner::sorted: OnceLock<Vec<u32>>` | 首次统一纠错 `decode`（专用 engine 线程 FIFO） | 465.5ms | 对 346,637 个键做全量比较排序，阻塞后续按键 |

三者共同点：数据由 `.qj` 的 KEYS/SLOT/TEXT 静态决定，运行时却把「构建索引」放在首次用户输入触发的路径上；
每次新增类似缓存都会重新引入同类 jank。根治方式应当是：**能在构建期算完的派生视图，离线固化进 `.qj`，运行时只做只读 mmap 零拷贝检索**。

## 修复

- `.qj` 新增可选段（紧随 `META/TEXT/KEYS/INDX/SLOT`）：
  - `JPIX`：`u32` 键下标数组，按简拼首字母打包码 `pack_jp_key`（与 Rust `pack_jp_code` 同口径）排序，长度 `key_count * 4`。
  - `NSIX`：`u32` 键下标数组，按去空格规范拼音字节排序，长度 `key_count * 4`。
  - `HANS`：单音节键下所有单字词面的 Unicode 码点升序去重，`u32` 数组。
- 工具链：
  - `tools/build_qj_index.py` 新增 `pack_jp_key`、`derived_sections`，`build_qj` 默认输出三段；`stats` 增加对应字节数。
  - `tools/add_qj_derived_sections.py` 可从已有 `.qj` 迁移（保留原段，可用 `--set-version` 更新 META 版本）。
  - 重新生成 `app/src/main/assets/dict/msime-pinyin.qj`：19,233,752 → 22,020,948 字节（+2,787,196）；`tools/lexicon/DICT_VERSION` 2.4.37 → 2.4.38，清单与 Kotlin 同步。
- Rust：
  - `QjIndex` 加载时校验三段长度（`JPIX/NSIX == key_count*4`，`HANS % 4 == 0`），损坏或旧资产则置 `None` 回退原有惰性路径（旧测试夹具/第三方 `.qj` 兼容）。
  - `jp_exact` 优先在 `JPIX` 上做 `(packed u64, 键下标)` 二分；`contains_single_char` 优先在 `HANS` 上做码点二分；`CorrectionIndex` 新增 `sorted_len/sorted_entry`，优先读取 `QjIndex::precomputed_norm_*`，否则回退 `OnceLock` 全量排序。
  - 对外增加 `precomputed_jp_len()` / `precomputed_norm_len()` 供断言随包资产确实走离线段。

## 验证

- host release 探针（同一台 Linux VM，/tmp 词库拷贝；旧资产无离线段 vs 新资产带段）：

| 路径 | 旧（惰性构建） | 新（离线段） |
|---|---:|---:|
| `QjIndex::load` | 5.8ms | 0.13ms |
| `jp_exact("kay")` 首次 | 2.27ms（建桶排序） | 0.51–0.71ms（页缓存热）；完全冷页 4.9ms |
| `contains_single_char("你")` 首次 | 37,420µs | 29–87µs |
| `CorrectionIndex::load` | 65µs | 38–62µs |
| `CorrectionIndex::decode("kayixia")` 首次 | 465,500µs | 26,553–29,278µs |
| `CorrectionIndex::decode` 热 | 5,046µs | 5,218–5,533µs |

说明：纠错首次 26–29ms 里仍含约 5ms 算法本体和随机 mmap 页缺页成本，但已无一次性 34.6 万键全量排序（原先近 0.5s 阻塞 engine FIFO）。
- 语义等价校验（临时 host 探针，验证后已删除）：按 211 步长抽取 1,643 个真实键的首字母简拼码，新旧 `.qj` 的 `jp_exact` 结果逐项相等；`contains_single_char` 常用字/负例一致；8 个纠错输入的新旧 `decode` 排序键与词列表一致。
- `cargo test --offline` 全量通过；`qj_dictionary_lookup` 新增断言随包资产 `precomputed_jp_len == precomputed_norm_len == key_count` 及 HANS 正负例；`tools/test_qj_weight_encoding.py` 新增 `test_build_qj_emits_offline_derived_sections`（3/3）。
- `scripts/verify-all.sh`、`testDebugUnitTest assembleRelease`、签名/隐私/aapt2 门禁见本次交付记录。
