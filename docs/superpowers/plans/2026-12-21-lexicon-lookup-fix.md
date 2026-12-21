# 词库调取与混合简拼纠错修复 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
> **本计划执行方式：** Native / `superpowers:executing-plans`。用户已明确禁止使用子代理，不得选择 subagent-driven-development。

**Goal:** 修复米兰键盘词库调取中的 IDXM 跨音节前缀、混合简拼桶排序截断与字面混合整词被自动纠错吞掉的问题，补齐双后端与产品回归测试，并在不改词库数据和索引格式的前提下交付 Release APK。

**Architecture:** 所有改动集中在 Rust 引擎查询层：`PrefixIndex` 增加与 SQLite 音节表分桶一致的前缀查询；`query_single_cut_keyed` 的 IDXM 前缀分支改用限桶查询、混合简拼分支改为先过滤再按权重稳定排序后截断；`quanpin/series.rs` 增加字面混合整词首屏保护并在 `dictionary.rs` 的合并后、截断前调用。数据库、IDXM 文件、Android UI 与候选上限保持不变。

**Tech Stack:** Rust 2024（`milanime` crate + vendored `msime-engine 0.2.0`）、rusqlite/SQLite、IDXM v1 mmap 索引、Kotlin/Android Gradle 构建与单元测试。

**Spec:** `docs/superpowers/specs/2026-12-21-lexicon-lookup-fix-design.md`

## Global Constraints

- 禁止使用子代理；全部由当前代理按任务顺序实现与验证。
- 不修改 IDXM v1 文件格式，不重生成 `app/src/main/assets/dict/msime-pinyin.idx` 或 `msime-pinyin.db`，不修改 `DictInstaller.PINYIN_INDEX_BYTES`、`DICT_CONTENT_ID`、词条或权重。
- 不关闭自动纠错，不改 `MAX_CANDIDATES=40`、模糊音默认设置、UI 与 Android Kotlin 候选排序逻辑（除测试/构建外不改 Android 代码）。
- 只构建和交付 Release APK，不构建或交付 debug APK；APK 产物作为 GitHub Release 资产上传。
- Rust 构建与测试统一使用离线模式（`CARGO_NET_OFFLINE=true` / `--offline`）。
- 工作区已有 3 个未提交的脏文件（`eval/eval_report_zh_product.txt`、`eval/eval_smoothness_jvm_after.txt`、`eval/eval_smoothness_jvm_decode_v099.txt`），全程不得暂存、提交或改写；每次提交只 `git add` 本任务列出的文件。
- 运行示例/测试生成的 `app/src/main/assets/msime/`、`/tmp/msime/` 等运行时目录不提交。
- 在 vendored crate 中运行测试时，Cargo 会在 `rust/vendor/msime-engine/Cargo.lock` 生成未跟踪文件；每次测试命令结束后删除该文件，保持工作区干净。

---

### Task 0: 基线与环境确认

**Files:** 无代码改动；仅生成 `/tmp/lexicon_lookup_baseline/` 临时证据。

**Interfaces:** 使用现有 `rust/target/release/examples/eval_snapshots <dict_dir> <input.tsv> <out.tsv>` 与 `host_bench <dict_dir> <拼音> <轮数>`。

- [ ] **Step 0.1: 确认基线提交与脏文件**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
git rev-parse HEAD
git status --short
```
Expected: HEAD 为 `419ef5a`；`git status --short` 仅有三个既有 `eval/` 脏文件（`M eval/eval_report_zh_product.txt`、`M eval/eval_smoothness_jvm_after.txt`、`M eval/eval_smoothness_jvm_decode_v099.txt`）。

- [ ] **Step 0.2: 准备固定评测输入**

Run（若 `/tmp/mixed_eval.tsv`、`/tmp/bench_eval.tsv` 仍存在可直接复用；否则按固定规则从常用词基准生成）:
```bash
if [ ! -s /tmp/mixed_eval.tsv ] || [ ! -s /tmp/bench_eval.tsv ]; then
python3 - <<'PY'
from pathlib import Path
from pypinyin import lazy_pinyin
rows = [
    line.split('\t')
    for line in Path('tools/lexicon/common_words_benchmark.tsv').read_text(encoding='utf-8').splitlines()
    if line and not line.startswith('#')
]
mixed, bench = [], []
counts = {2: 0, 3: 0, 4: 0, 5: 0}
for parts in rows:
    word = parts[0]
    n = len(word)
    syllables = lazy_pinyin(word)
    if len(syllables) != n or not all(s.isascii() and s.isalpha() for s in syllables):
        continue
    if n in (3, 4) and len(mixed) < 400:
        mixed.append(('mix', syllables[0] + ''.join(s[0] for s in syllables[1:]), word))
    if n in counts and counts[n] < 500:
        counts[n] += 1
        bench.append((f'len{n}', ''.join(syllables), word))
Path('/tmp/mixed_eval.tsv').write_text(''.join(f'{c}\t{i}\t{w}\n' for c, i, w in mixed), encoding='utf-8')
Path('/tmp/bench_eval.tsv').write_text(''.join(f'{c}\t{i}\t{w}\n' for c, i, w in bench), encoding='utf-8')
PY
fi
wc -l /tmp/mixed_eval.tsv /tmp/bench_eval.tsv
```
Expected: 400 行 `/tmp/mixed_eval.tsv`、1626 行 `/tmp/bench_eval.tsv`；首行分别为 `mix weism 为什么`、`len2 yige 一个`。

- [ ] **Step 0.3: 采集修改前基线**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
export PATH=/home/user/.cargo/bin:$PATH
export CARGO_NET_OFFLINE=true
mkdir -p /tmp/lexicon_lookup_baseline
(cd rust && cargo build --release --offline --example eval_snapshots --example host_bench)
rust/target/release/examples/eval_snapshots "$PWD/app/src/main/assets/dict" /tmp/mixed_eval.tsv /tmp/lexicon_lookup_baseline/mixed_idx.tsv
rust/target/release/examples/eval_snapshots "$PWD/app/src/main/assets/dict" /tmp/bench_eval.tsv /tmp/lexicon_lookup_baseline/bench_idx.tsv
for input in nihao renmb waijb waib; do
  rust/target/release/examples/host_bench "$PWD/app/src/main/assets/dict" "$input" 300 > "/tmp/lexicon_lookup_baseline/host_${input}.txt"
done
```
Expected: 生成 6 个基线文件；`/tmp/lexicon_lookup_baseline/mixed_idx.tsv` 中 `renmb` Top1 不是「人民币」、`waijb` Top1 不是「外交部」，证明基线复现缺陷。

---

### Task 1: IDXM 前缀查询按音节桶限定

**Files:**
- Modify: `rust/vendor/msime-engine/src/dictionary/fixtures.rs`
- Modify: `rust/vendor/msime-engine/src/dictionary/prefix_index.rs`
- Modify: `rust/vendor/msime-engine/src/dictionary/pinyin.rs`
- Create: `rust/vendor/msime-engine/src/dictionary/prefix_index_tests.rs`
- Create: `rust/vendor/msime-engine/src/dictionary/pinyin/index_bucket_prefix_tests.rs`

**Interfaces:**
- Consumes: `DictRow { key: String, value: String, weight: i64 }`、`PinyinRow<'a> = (&'a str, &'a str, &'a str, i64)`、`crate::format::MAXIMUM_NUMBERED_SYLLABLES`、现有 `PrefixIndex::exact / jp_exact / key_prefix / initial_prefix`。
- Produces:
  - `fixtures::pinyin_index(directory: &Path, rows: &[PinyinRow<'_>]) -> PathBuf`：在 `directory/msime-pinyin.idx` 生成与生产格式一致的 IDXM v1 测试索引。
  - `PrefixIndex::key_prefix_in_syllables(&self, prefix: &str, syllable_count: usize, limit: usize) -> Vec<DictRow>`：在 `<prefix>` 前缀范围内按音节桶过滤并返回 weight 降序的前 `limit` 行；1..=`MAXIMUM_NUMBERED_SYLLABLES` 精确匹配音节数，超过该上限时匹配 `>= syllable_count`（与 SQLite 溢出桶一致）。
  - `query_single_cut_keyed` 的 IDXM 前缀分支改为调用 `index.key_prefix_in_syllables(prefix, segments.len(), limit)`；`query_longer_phrases` / `query_next_words` 继续用 `index.key_prefix`，不改语义。

- [ ] **Step 1.1: 写 IDXM 测试索引 fixture**

在 `rust/vendor/msime-engine/src/dictionary/fixtures.rs` 增加 `pinyin_index`：
- 复用与 `pinyin_db` 相同的 `PinyinRow`，`jp` 按 key 每个音节的首字符生成（`key.split('\'').filter_map(|s| s.chars().next()).collect()`）。
- 严格按 `prefix_index.rs` 顶部注释与 `tools/build_pinyin_index.py` 的 IDXM v1 布局写出：80B header（`<4sIIIII`：magic `IDXM`、version=1、row_count、exact_count、jp_count、reserved=0），随后 6 个 `(off u32,size u32)` 段表项（`key_blob, jp_blob, val_blob, exact_arr, jp_arr, rows_arr`），段数据从偏移 80 开始；row 记录 22B（`<IHIHIH i`：key_off/key_len/value_off/value_len/jp_off/jp_len/weight），entry 记录 10B（`<IHI`：off/len/row_index）；blob 内 offset 相对段起点，段表 offset 为文件绝对偏移。
- row 以 `(key, -weight, value)` 升序写入 `rows_arr`；`exact_arr` 按 row 顺序；`jp_arr` 以 `(jp, row_index)` 稳定排序；最后用 `crate::dictionary::prefix_index::PrefixIndex::load(&path).is_some()` 自检可加载。

- [ ] **Step 1.2: 写 PrefixIndex 与双后端失败测试**

Create `rust/vendor/msime-engine/src/dictionary/prefix_index_tests.rs`（在 `prefix_index.rs` 末尾加 `#[cfg(test)] #[path = "prefix_index_tests.rs"] mod tests;`），包含：
1. `key_prefix_in_syllables_filters_cross_syllable_rows`：写入 `wai'bu/外部/10`、`wai'bao/外包/9`、`wai'bu'gong'si/外包公司/100`、`wai'bu'huan'jing/外部环境/90`、`wai'jing/外经/20`、`wai/外/50`；断言 `key_prefix_in_syllables("wai'b", 2, 10)` 只返回 `外部、外包`（按 weight 降序），不含任何跨音节长词。
2. `key_prefix_in_syllables_overflow_bucket_matches_eight_or_more`：写入共享前缀的 7/8/9 音节 key；`key_prefix_in_syllables(prefix, 7, 10)` 只返回 7 音节 key；`key_prefix_in_syllables(prefix, 8, 10)` 返回 8 与 9 音节 key（不含 7 音节），并断言该上限使用 `MAXIMUM_NUMBERED_SYLLABLES`。
3. `key_prefix_in_syllables_returns_top_k_from_dense_prefix`：写入 200 条同前缀的两音节 key（权重乱序，含同权重值，order 可辨）；断言 `limit=5` 返回权重最大的 5 条且同权重按索引原顺序保留；`limit=0` 返回空。
4. `legacy_prefix_apis_stay_unchanged`：断言 `key_prefix("wai'", 100)` 仍包含跨音节长词，`initial_prefix("wai", 100)` 仍只返回无撇号的单字 key。

Create `rust/vendor/msime-engine/src/dictionary/pinyin/index_bucket_prefix_tests.rs`（在 `pinyin.rs` 底部 `mod` 块追加 `#[cfg(test)] #[path = "pinyin/index_bucket_prefix_tests.rs"] mod index_bucket_prefix_tests;`），包含：
1. `waib_prefix_matches_sqlite_and_excludes_longer_phrases`：用同一组行分别构造纯 SQLite 目录（`fixtures::pinyin_db`）和 DB+IDXM 目录（`pinyin_db` + `pinyin_index`）；两库调用 `query_single_cut_keyed(&["wai","b"], 10, QuerySource::Quanpin)`，断言结果完全相同、只含两字词（不含 `外包公司、外部环境`），且 weight 降序。
2. `waijb_literal_word_matches_sqlite_reference`：写入 `tbl_2_w` 的 `wai'bu/外部/50`、`tbl_3_w` 的 `wai'j'b/外交部/45`；两库调用 `query_single_cut_keyed(&["wai","j","b"], 2, QuerySource::Quanpin)`，断言结果一致且包含 `外交部`。
3. `dual_backend_longer_phrases_and_flat_exact_stay_consistent`：写入 `ping'guo/苹果/10`、`ping'guo'ji/苹果机/9`、`ping'guo'ji'qi/苹果机气/8`；两库调用 `query_longer_phrases(&["ping","guo"], 2, 10)` 结果相同；再用 `query_exact_segmentations_keyed_flat(&[vec!["ping".into(),"guo".into()]], 10)` 断言 DB 与 DB+IDXM 结果相同。

Run（先看到编译失败或断言失败，再实现）:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true CARGO_TARGET_DIR=../../target cargo test --offline --release --lib prefix_index
status=$?; rm -f Cargo.lock; exit $status
```
Expected: FAIL（`key_prefix_in_syllables` 不存在或跨音节断言失败）。

- [ ] **Step 1.3: 实现 `key_prefix_in_syllables` 并接入主查询**

在 `prefix_index.rs` 实现：
```rust
/// 与 SQLite `tbl_<音节数>_<首字母>` 分桶一致的前缀查询：
/// 1..=MAXIMUM_NUMBERED_SYLLABLES 精确匹配音节数；更大音节数走溢出桶（>= syllable_count）。
pub fn key_prefix_in_syllables(&self, prefix: &str, syllable_count: usize, limit: usize) -> Vec<DictRow> {
    if prefix.is_empty() || syllable_count == 0 || limit == 0 {
        return Vec::new();
    }
    let upper = prefix_upper_bound(prefix);
    let lo = self.lower_bound(self.exact_off, self.exact_count, self.key_base, prefix.as_bytes());
    let hi = self.lower_bound(self.exact_off, self.exact_count, self.key_base, upper.as_bytes());
    let overflow = syllable_count > crate::format::MAXIMUM_NUMBERED_SYLLABLES;
    let mut out = Vec::new();
    for index in lo..hi {
        let key = self.sort_key_bytes(self.exact_off, index, self.key_base);
        let syllables = key.iter().filter(|&&byte| byte == b'\'').count() + 1;
        let matches = if overflow { syllables >= syllable_count } else { syllables == syllable_count };
        if !matches {
            continue;
        }
        out.push(self.row_dict(self.entry_row(self.exact_off, index)));
    }
    out.sort_by_key(|row| std::cmp::Reverse(row.weight));
    out.truncate(limit);
    out
}
```
说明：实现保持在 prefix range 内逐项按字节统计撇号并只解析命中桶的 row；如实现后用基准发现大范围排序拖慢热路径，可替换为有界 top-k 选择但必须保持“weight DESC、同权重保持索引行序”的稳定语义。

在 `pinyin.rs` 的 `query_single_cut_keyed` 索引分支，将：
```rust
let rows = index.key_prefix(prefix, limit);
```
替换为：
```rust
let rows = index.key_prefix_in_syllables(prefix, segments.len(), limit);
```
确认 `query_longer_phrases` 与 `query_next_words` 中 `index.key_prefix` 调用不变。

- [ ] **Step 1.4: 运行测试并提交**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
export PATH=/home/user/.cargo/bin:$PATH
export CARGO_NET_OFFLINE=true
export CARGO_TARGET_DIR=../../target
cargo test --offline --release --lib prefix_index && cargo test --offline --release --lib index_bucket_prefix_tests
status=$?; rm -f Cargo.lock; exit $status
```
Expected: PASS（Task 1 的 `prefix_index::tests` 与 `index_bucket_prefix_tests` 全部通过）。

```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
git add rust/vendor/msime-engine/src/dictionary/fixtures.rs \
        rust/vendor/msime-engine/src/dictionary/prefix_index.rs \
        rust/vendor/msime-engine/src/dictionary/prefix_index_tests.rs \
        rust/vendor/msime-engine/src/dictionary/pinyin.rs \
        rust/vendor/msime-engine/src/dictionary/pinyin/index_bucket_prefix_tests.rs
git commit -m "fix(engine): 限定 IDXM 前缀查询音节桶"
```

---

### Task 2: IDXM 混合简拼桶先按权重排序再截断

**Files:**
- Modify: `rust/vendor/msime-engine/src/dictionary/pinyin.rs`
- Modify: `rust/vendor/msime-engine/src/dictionary/pinyin/mixed_jianpin_filter_tests.rs`

**Interfaces:**
- Consumes: `PrefixIndex::jp_exact(&self, jp: &str) -> Vec<DictRow>`、`matches_mixed_segments(key, segments, source)`。
- Produces: `query_single_cut_keyed` 的 IDXM `needs_mixed_jianpin_query` 分支返回所有满足 `matches_mixed_segments` 的行按 `weight DESC` 稳定排序后的前 `limit` 条，与 SQLite `jianpin_sql(... ORDER BY weight DESC)` 路径一致；纯简拼分支仍直接返回 `jp_exact`。

- [ ] **Step 2.1: 写失败测试**

在 `pinyin/mixed_jianpin_filter_tests.rs` 增加 `index_mixed_filter_sorts_all_matches_by_weight_before_limit`：
- 用 `pinyin_db` + `pinyin_index` 构造同目录 DB+IDXM，同时用纯 SQLite 目录作参考。
- 行（表 `tbl_2_n`）：
  - `("tbl_2_n", "na'hao", "拿好", 100)`
  - `("tbl_2_n", "ne'hao", "哪好", 200)`
  - `("tbl_2_n", "ni'hao", "你好", 900)`
  - `("tbl_2_n", "nu'hao", "怒好", 800)`
  - `("tbl_2_n", "na'hai", "拿还", 999)`（不匹配 `n+hao`，须在过滤阶段排除）
- 输入 `segments(&["n", "hao"])`，`limit=2`，`QuerySource::Quanpin`。
- 断言 DB+IDXM 与纯 SQLite 的结果值/权重一致，均为 `[你好(900), 怒好(800)]`；并断言 `limit=1` 返回 `[你好]`、`limit=10` 包含全部 4 条匹配词且不含 `拿还`。

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true CARGO_TARGET_DIR=../../target cargo test --offline --release --lib index_mixed_filter_sorts_all_matches_by_weight_before_limit
status=$?; rm -f Cargo.lock; exit $status
```
Expected: FAIL（IDXM 分支按 `jp_exact` 字母序提前截断，返回低权重行）。

- [ ] **Step 2.2: 实现排序与截断**

将 `query_single_cut_keyed` 索引分支中的：
```rust
if needs_mixed_jianpin_query(segments, source) {
    let mut rows = Vec::new();
    for row in index.jp_exact(&jp) {
        if rows.len() >= limit {
            break;
        }
        if !matches_mixed_segments(&row.key, segments, source) {
            continue;
        }
        if rows.capacity() == 0 {
            rows.reserve_exact(limit.min(128));
        }
        rows.push(row);
    }
    if !rows.is_empty() {
        return rows;
    }
}
```
改为：
```rust
if needs_mixed_jianpin_query(segments, source) {
    let mut rows: Vec<DictRow> = index
        .jp_exact(&jp)
        .into_iter()
        .filter(|row| matches_mixed_segments(&row.key, segments, source))
        .collect();
    if !rows.is_empty() {
        // 稳定排序：权重相同保持 jp 桶原始顺序；先过滤完再截断，避免字母序提前 break 漏掉高频行。
        rows.sort_by_key(|row| std::cmp::Reverse(row.weight));
        rows.truncate(limit);
        return rows;
    }
}
```
保持纯简拼分支 `return index.jp_exact(&jp);` 不变。

- [ ] **Step 2.3: 运行测试并提交**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true CARGO_TARGET_DIR=../../target cargo test --offline --release --lib mixed_jianpin_filter_tests
status=$?; rm -f Cargo.lock; exit $status
```
Expected: PASS（既有 mixed 测试与新增排序测试均通过）。

```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
git add rust/vendor/msime-engine/src/dictionary/pinyin.rs \
        rust/vendor/msime-engine/src/dictionary/pinyin/mixed_jianpin_filter_tests.rs
git commit -m "fix(engine): IDXM 混合简拼先按权重排序再截断"
```

---

### Task 3: 字面混合简拼整词首屏保护与产品回归

**Files:**
- Modify: `rust/vendor/msime-engine/src/quanpin/series.rs`
- Modify: `rust/vendor/msime-engine/src/quanpin/dictionary.rs`
- Create: `rust/tests/lexicon_lookup_regression.rs`

**Interfaces:**
- Consumes: `WordItem { pinyin, canonical_pinyin, word, weight, sentence_association, .. }`、私有 `folded_reading_equal(pinyin, raw)`、`crate::text::is_all_han`、`lead_literal_abbreviation_phrases`、`HOT_RESULT_LIMIT`、现有 `has_corrected_cut`。
- Produces: `quanpin::series::lead_literal_mixed_abbreviation_words(rows: &mut Vec<WordItem>, raw: &str, segment_count: usize)`：仅对含元音（`a/e/i/o/u/v`，大小写不敏感）且 `segment_count >= 2` 的输入生效；若首行已是字面混合词则直接返回（幂等）；否则将所有满足条件的字面混合整词稳定前移，原首位非字面行保持在字面词之后的第 2 位（`rows[1]`）。

- [ ] **Step 3.1: 写 helper 单元测试（先失败）**

在 `series.rs` 的 `#[cfg(test)] mod tests` 中增加测试：
1. `mixed_literal_phrase_leads_and_keeps_original_lead_second`：
   - 构造（均不设置 `corrected_from`，模拟真实调用时机）：
     - `WordItem::new("leng'men", "冷门", 900, CandidateSource::Database, "leng'men")`
     - `WordItem::new("leng'mian", "冷面", 800, CandidateSource::Database, "leng'mian")`
     - 字面 `WordItem::new("ren'm'b", "人民币", 700, CandidateSource::Database, "ren'min'bi")`
     - 字面 `WordItem::new("ren'm'b", "人民报", 600, CandidateSource::Database, "ren'min'bao")`
     - `WordItem::new("ren'bu'zhu", "忍不住", 500, CandidateSource::Database, "ren'bu'zhu")`
   - 调用 `lead_literal_mixed_abbreviation_words(&mut rows, "renmb", 3)`；断言词序为 `["人民币", "冷门", "人民报", "冷面", "忍不住"]`（字面词保持相对顺序，原首位纠错行 A 在第 2 位）。
2. `mixed_literal_guard_is_idempotent_and_skips_other_shapes`：
   - 再次调用 helper 断言词序不变（幂等）。
   - 全辅音 `raw="wjb"`、segment_count=3、字面候选 `WordItem::new("w'j'b", "外交部", 500, ..., "wai'jiao'bu")`：顺序不变。
   - 首位已是字面词 `[人民币, 冷门]`：顺序不变。
   - `sentence_association=true`、非纯汉字（`"RMB"`）、字数不等于 `segment_count`（2 字）、`pinyin` 折叠不等于 `raw`（如 `"ren'min'bi"`）、`segment_count=1`：均不移动，原顺序不变。
   - 无字面候选时顺序不变。

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true CARGO_TARGET_DIR=../../target cargo test --offline --release --lib mixed_literal
status=$?; rm -f Cargo.lock; exit $status
```
Expected: FAIL（helper 尚不存在，编译失败）。

- [ ] **Step 3.2: 写产品回归测试（先失败）**

Create `rust/tests/lexicon_lookup_regression.rs`，沿用 `abbrev_phrase_regression.rs` 的 `setup_dict(tag)`（复制 `app/src/main/assets/dict` 下 `.db/.idx/.bin/.safetensors` 到临时目录）与 `type_keys`（逐字符 `push_key_snapshot`，跳过 `'`）：
```rust
#[test]
fn lexicon_lookup_acceptance_probes() {
    let (work, dict) = setup_dict("lookup");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    let renmb = type_keys("renmb");
    assert_eq!(renmb.candidates.first().map(String::as_str), Some("人民币"), "Top12={:?}", &renmb.candidates.iter().take(12).collect::<Vec<_>>());

    let waijb = type_keys("waijb");
    assert_eq!(waijb.candidates.first().map(String::as_str), Some("外交部"), "Top12={:?}", &waijb.candidates.iter().take(12).collect::<Vec<_>>());

    let waib = type_keys("waib");
    assert!(waib.candidates.len() <= 40);
    assert!(waib.candidates.iter().all(|w| w.chars().count() == 2), "waib 只允许两字词，实际={:?}", &waib.candidates.iter().take(12).collect::<Vec<_>>());
    assert!(!waib.candidates.iter().any(|w| w == "外部环境" || w == "外包公司"));
    assert!(waib.candidates.iter().any(|w| w == "外部"));

    assert_eq!(type_keys("zongguo").candidates.first().map(String::as_str), Some("中国"));
    assert_eq!(type_keys("shgf").candidates.first().map(String::as_str), Some("神火股份"));
    assert_eq!(type_keys("nih").candidates.first().map(String::as_str), Some("你好"));
    assert_eq!(type_keys("ni'h'b'j").candidates.first().map(String::as_str), Some("你好北京"));
    assert_eq!(type_keys("nihaobj").candidates.first().map(String::as_str), Some("你好北京"));
    assert_eq!(type_keys("mtyqq").candidates.first().map(String::as_str), Some("每天一起去"));
    assert_eq!(type_keys("wmyqqgy").candidates.first().map(String::as_str), Some("我们一起去公园"));

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
```
说明：`waijb`/`waib` 全链路需要 Task 1、Task 2 已提交；本测试仍会因 `renmb` 无「人民币」在 Task 3 实现前失败。

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true cargo test --release --offline --test lexicon_lookup_regression
```
Expected: FAIL（`renmb` 首选不是「人民币」）。

- [ ] **Step 3.3: 实现 helper**

在 `series.rs` 的 `lead_literal_abbreviation_phrases` 附近新增：
```rust
/// 带元音的混合简拼输入（如 renmb=ren'm'b、waijb=wai'j'b）被自动纠错改读时，字面读法能组成完整词条的字面整词要留在首屏：
/// 原首位纠错行退到第 2 位；首行已是字面词时不再改动（调用点可能在精确查询与模糊合并后各调用一次，必须幂等）。
/// 全辅音输入由 `lead_literal_abbreviation_phrases` 处理，这里不接管。
pub fn lead_literal_mixed_abbreviation_words(rows: &mut Vec<WordItem>, raw: &str, segment_count: usize) {
    if rows.is_empty() || segment_count < 2 {
        return;
    }
    let has_vowel = raw
        .bytes()
        .any(|byte| matches!(byte.to_ascii_lowercase(), b'a' | b'e' | b'i' | b'o' | b'u' | b'v'));
    if !has_vowel {
        return;
    }
    let is_literal = |item: &WordItem| {
        !item.sentence_association
            && item.word.chars().count() == segment_count
            && crate::text::is_all_han(&item.word)
            && folded_reading_equal(&item.pinyin, raw)
    };
    if is_literal(&rows[0]) {
        return;
    }
    if !rows.iter().any(is_literal) {
        return;
    }
    let all = std::mem::take(rows);
    let (mut literal, rest): (Vec<WordItem>, Vec<WordItem>) = all.into_iter().partition(is_literal);
    let mut rest = rest.into_iter();
    let leading = rest.next().expect("首行非字面词已排除空行");
    let first = literal.remove(0);
    let mut reordered = Vec::with_capacity(1 + 1 + literal.len() + rest.len());
    reordered.push(first);
    reordered.push(leading);
    reordered.extend(literal);
    reordered.extend(rest);
    *rows = reordered;
}
```

- [ ] **Step 3.4: 在 dictionary 的 corrected_input 合并后、截断前接入**

在 `quanpin/dictionary.rs` 的 `use super::series::{...}` 导入 `lead_literal_mixed_abbreviation_words`，并在三个位置调用：
1. `query_exact_projected_impl` 的 `if resolution.corrected_input { ... }` 分支中，在现有 `lead_literal_abbreviation_phrases(&mut result, raw, self.abbreviation_kept_seat());` 之后、`if result.len() > HOT_RESULT_LIMIT { result.truncate(HOT_RESULT_LIMIT); }` 之前：
```rust
lead_literal_mixed_abbreviation_words(&mut result, raw, segments.len());
```
2. `query()` 的 `if fuzzy.rules != 0 && !raw.is_empty()` 分支中，在 `if out/result.len() > HOT_RESULT_LIMIT { truncate }` **之前**调用新 helper；计算字面切分段数：
```rust
let literal_segment_count = if normalized_segments.is_empty() {
    if segmentation.is_empty() { 0 } else { segmentation.split('\'').filter(|s| !s.is_empty()).count() }
} else {
    normalized_segments.len()
};
if has_corrected_cut(raw, &self.pinyin_segmentation, &self.alternative_segmentations) {
    lead_literal_mixed_abbreviation_words(&mut result, raw, literal_segment_count);
}
```
保留现有 truncate 与之后的 `lead_literal_abbreviation_phrases` 调用不动（必要时同一块只计算一次 `has_corrected_cut` 存入局部变量）。
3. `query_into()` 的模糊分支做与 `query()` 完全相同的调整（使用 `out` 而非 `result`），且新 helper 同样在 `out.truncate(HOT_RESULT_LIMIT)` 之前。

说明：`query_exact` 内部与 `query`/`query_into` 模糊合并后各调用一次是刻意设计；helper 首行已字面则提前返回，保证幂等且不把第 2 位纠错行再挤走。不修改 `query_exact_projected_impl` 中其他分支，也不改变 `mark_autocorrect_candidates` 的位置。

- [ ] **Step 3.5: 运行单测与产品回归并提交**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true CARGO_TARGET_DIR=../../target cargo test --offline --release --lib mixed_literal
status=$?; rm -f Cargo.lock; exit $status
```
Expected: PASS（helper 单测全部通过）。

```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true cargo test --release --offline --test lexicon_lookup_regression
```
Expected: PASS（`renmb` Top1=人民币、`waijb` Top1=外交部、`waib` 全为两字词且无「外部环境」，其余探针不回归）。

```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
git add rust/vendor/msime-engine/src/quanpin/series.rs \
        rust/vendor/msime-engine/src/quanpin/dictionary.rs \
        rust/tests/lexicon_lookup_regression.rs
git commit -m "fix(engine): 混合简拼字面整词首屏保护"
```

---

### Task 4: 全量回归、双后端一致性与指标验收

**Files:** 不改代码；仅在 `/tmp/lexicon_lookup_after/` 生成评测输出与指标记录。若指标未达门槛，回到对应 Task 修复并重跑，不得放宽阈值。

- [ ] **Step 4.1: 跑 Rust 全量测试与 vendor 定向测试**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust
PATH=/home/user/.cargo/bin:$PATH CARGO_NET_OFFLINE=true cargo test --release --offline
```
Expected: 全量 Rust 测试 PASS（含既有 `single_letter_expansion_regression`、`correction_probe_regression`、`abbrev_phrase_regression` 与新增 `lexicon_lookup_regression`）。

Run vendor 定向测试（含 Task 1/2/3 新增与相关旧测试）:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME/rust/vendor/msime-engine
export PATH=/home/user/.cargo/bin:$PATH
export CARGO_NET_OFFLINE=true
export CARGO_TARGET_DIR=../../target
for filter in prefix_index index_bucket_prefix_tests mixed_jianpin_filter_tests mixed_literal; do
  cargo test --offline --release --lib "$filter" || { status=$?; rm -f Cargo.lock; exit $status; }
done
rm -f Cargo.lock
```
Expected: 4 组定向测试全部 PASS，且 `git status --short` 不出现 `rust/vendor/msime-engine/Cargo.lock`。

- [ ] **Step 4.2: 重跑产品回归与两份评测集**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
export PATH=/home/user/.cargo/bin:$PATH
export CARGO_NET_OFFLINE=true
mkdir -p /tmp/lexicon_lookup_after
(cd rust && cargo build --release --offline --example eval_snapshots --example host_bench)
rust/target/release/examples/eval_snapshots "$PWD/app/src/main/assets/dict" /tmp/mixed_eval.tsv /tmp/lexicon_lookup_after/mixed_idx.tsv
rust/target/release/examples/eval_snapshots "$PWD/app/src/main/assets/dict" /tmp/bench_eval.tsv /tmp/lexicon_lookup_after/bench_idx.tsv
```
Expected: 命令成功；`mixed_idx.tsv` 中 `renmb` Top1=人民币、`waijb` Top1=外交部、`waib` 前 40 无「外部环境」。

计算指标（用 Python 输出 Top1/Top40 与基线对比）:
```bash
python3 - <<'PY'
from pathlib import Path

def load(path):
    rows = {}
    for line in Path(path).read_text(encoding='utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        parts = line.split('\t')
        if len(parts) < 4:
            continue
        rows[(parts[0], parts[1])] = [w for w in parts[3].split('|') if w]
    return rows

def score(path, eval_path):
    got = load(path)
    total = top1 = top40 = 0
    for line in Path(eval_path).read_text(encoding='utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        cat, inp, expected = line.split('\t')[:3]
        total += 1
        cands = got.get((cat, inp), [])
        top1 += bool(cands and cands[0] == expected)
        top40 += expected in cands[:40]
    return total, top1, top40

for name, path, eval_path in [
    ('mixed_after', '/tmp/lexicon_lookup_after/mixed_idx.tsv', '/tmp/mixed_eval.tsv'),
    ('bench_after', '/tmp/lexicon_lookup_after/bench_idx.tsv', '/tmp/bench_eval.tsv'),
    ('mixed_baseline', '/tmp/lexicon_lookup_baseline/mixed_idx.tsv', '/tmp/mixed_eval.tsv'),
    ('bench_baseline', '/tmp/lexicon_lookup_baseline/bench_idx.tsv', '/tmp/bench_eval.tsv'),
]:
    total, top1, top40 = score(path, eval_path)
    print(f'{name}: n={total} Top1={top1/total:.1%} ({top1}/{total}) Top40={top40/total:.1%} ({top40}/{total})')
PY
```
Expected:
- `mixed_after`: Top1 ≥ 85%，Top40 ≥ 95%（基线约 Top1 76.5% / Top40 84.8%）。
- `bench_after`: Top40 ≥ 99.8%，Top1 ≥ `bench_baseline` 的 Top1 数值。

- [ ] **Step 4.3: 全词典 IDXM 与 SQLite 双后端 Top40 集合一致性**

Run（构造无索引的完整 SQLite 词典目录，与 assets 的 IDXM 路径对比同一词典）:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
rm -rf /tmp/dict_full_no_idx
cp -a app/src/main/assets/dict /tmp/dict_full_no_idx
rm -f /tmp/dict_full_no_idx/msime-pinyin.idx /tmp/dict_full_no_idx/msime-pinyin.db
gzip -dc tools/lexicon/msime-pinyin.full.db.gz > /tmp/dict_full_no_idx/msime-pinyin.db
rust/target/release/examples/eval_snapshots /tmp/dict_full_no_idx /tmp/mixed_eval.tsv /tmp/lexicon_lookup_after/mixed_sqlite.tsv
rust/target/release/examples/eval_snapshots /tmp/dict_full_no_idx /tmp/bench_eval.tsv /tmp/lexicon_lookup_after/bench_sqlite.tsv
python3 - <<'PY'
from pathlib import Path

def load(path):
    rows = {}
    for line in Path(path).read_text(encoding='utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        parts = line.split('\t')
        if len(parts) < 4:
            continue
        rows[(parts[0], parts[1])] = [w for w in parts[3].split('|') if w][:40]
    return rows

for name in ('mixed', 'bench'):
    idx = load(f'/tmp/lexicon_lookup_after/{name}_idx.tsv')
    sql = load(f'/tmp/lexicon_lookup_after/{name}_sqlite.tsv')
    missing = sorted(set(idx) - set(sql))
    diffs = [key for key in sorted(set(idx) & set(sql)) if set(idx[key]) != set(sql[key])]
    print(f'{name}: compared={len(set(idx) & set(sql))} missing={len(missing)} top40_set_diffs={len(diffs)} sample={diffs[:5]}')
PY
```
Expected: `missing=0`，`top40_set_diffs=0`（集合完全相同；同权重仅允许稳定次序差异）。

- [ ] **Step 4.4: 延迟对比与阈值检查**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
for input in nihao renmb waijb waib; do
  rust/target/release/examples/host_bench "$PWD/app/src/main/assets/dict" "$input" 300 > "/tmp/lexicon_lookup_after/host_${input}.txt"
done
python3 - <<'PY'
import re
from pathlib import Path

def parse(path):
    for line in Path(path).read_text(errors='ignore').splitlines():
        if line.startswith('text='):
            avg = float(re.search(r'avg=([\d.]+)us', line).group(1))
            p99 = float(re.search(r'p99=([\d.]+)us', line).group(1))
            return avg, p99
    raise SystemExit(f'no text= line in {path}')

for input in ('nihao', 'renmb', 'waijb', 'waib'):
    base_avg, base_p99 = parse(f'/tmp/lexicon_lookup_baseline/host_{input}.txt')
    after_avg, after_p99 = parse(f'/tmp/lexicon_lookup_after/host_{input}.txt')
    avg_delta = (after_avg / base_avg - 1.0) * 100.0
    p99_delta = (after_p99 / base_p99 - 1.0) * 100.0
    print(f'{input}: avg baseline={base_avg:.1f}us after={after_avg:.1f}us delta={avg_delta:+.1f}%; '
          f'p99 baseline={base_p99:.1f}us after={after_p99:.1f}us delta={p99_delta:+.1f}% (limit 5000us)')
    assert after_avg <= base_avg * 1.10, f'{input} 均值退化 >10%'
    assert after_p99 <= base_p99 * 1.10, f'{input} P99 退化 >10%'
    assert after_p99 <= 5000.0, f'{input} P99 超过 5ms'
PY
```
Expected: 四条探针均满足均值与 P99 相对基线退化 ≤10%、P99 ≤ 5000us（5ms）；否则记录瓶颈并修复（不得只在计划中放宽阈值）。

---

### Task 5: 版本号、文档、Release APK 构建与交付

**Files:**
- Modify: `app/build.gradle.kts`（`versionCode = 178`，`versionName = "0.9.137"`）
- Modify: `README.md`、`OPTIMIZATION_LOG.md`（追加 v0.9.137 词库调取修复记录与 Task 4 实测指标）
- Generated: `app/build/outputs/apk/release/app-release.apk`、`/home/user/Doubao/chats/38460722808620290/milanime-v0.9.137.apk`

**Interfaces:**
- Consumes: Task 4 全绿结果与 `/tmp/lexicon_lookup_after/` 指标。
- Produces: 已签名 Release APK `milanime-v0.9.137.apk`（作为 GitHub Release `v0.9.137` 资产）及对应源码提交/补丁。

- [ ] **Step 5.1: 更新版本与发布说明**

修改 `app/build.gradle.kts` 的 `versionCode` 从 177 → 178、`versionName` 从 `"0.9.136"` → `"0.9.137"`。在 `README.md` 与 `OPTIMIZATION_LOG.md` 各追加一段 v0.9.137：IDXM 音节桶前缀查询、混合简拼权重稳定排序截断、字面混合整词首屏保护（原首位纠错保留第 2 位）、双后端/产品回归与 400/1626 评测及延迟实测数值。

- [ ] **Step 5.2: 运行 Android 单测与构建 Release APK，隐私体检**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
export JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2
export ANDROID_HOME=/home/user/.andtools/sdk
export GRADLE_USER_HOME=/home/user/.gradle
export PATH=/home/user/.cargo/bin:$JAVA_HOME/bin:$PATH
export CARGO_NET_OFFLINE=true
./scripts/build-rust.sh
./gradlew testDebugUnitTest assembleRelease --no-daemon --offline --console=plain
./scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk
```
Expected: `build-rust.sh` 生成 `app/src/main/jniLibs/arm64-v8a/libmilanime.so`；Gradle 单测与 release 构建成功；隐私体检输出「隐私体检通过」；不生成/不交付 debug APK。

- [ ] **Step 5.3: 复制 APK、记录校验并提交发布提交**

Run:
```bash
cd /home/user/Doubao/chats/38460722808620290/MiniIME
cp app/build/outputs/apk/release/app-release.apk /home/user/Doubao/chats/38460722808620290/milanime-v0.9.137.apk
shasum -a 256 /home/user/Doubao/chats/38460722808620290/milanime-v0.9.137.apk
ls -l /home/user/Doubao/chats/38460722808620290/milanime-v0.9.137.apk
git add app/build.gradle.kts README.md OPTIMIZATION_LOG.md
git commit -m "feat(ime): 修复词库调取与混合简拼纠错 v0.9.137"
git log --oneline b9bdca1..HEAD
git format-patch b9bdca1..HEAD --stdout > /home/user/Doubao/chats/38460722808620290/v0.9.137.patch
git status --short
```
Expected: 新 commit 只包含版本号与两份文档；`git log --oneline b9bdca1..HEAD` 依次包含设计/实现计划文档提交、Task 1–3 代码提交与本次发布提交（远端 v0.9.136 基线为 `b9bdca1`，因此补丁范围为 `b9bdca1..HEAD`，OI 浅克隆后 `git am` 可一次补齐全部提交）；`git status --short` 仍仅有三个既有脏 `eval/` 文件；APK 文件存在且 SHA-256 已记录。

- [ ] **Step 5.4: 发布 GitHub Release v0.9.137 并交付**

按既有发布流程执行：
1. 用 `FileBatchUpload` 上传 `milanime-v0.9.137.apk` 与 `v0.9.137.patch` 获取 URL（供 OI 环境下载）。
2. 切换到 OI 设备环境（`client:582478:3250629697608878`），在 `C:\Users\Administrator\AppData\Local\Temp\milanime-release-0.9.137\` 下载两个文件并校验 APK SHA-256 与 VM 记录一致。
3. 在 OI 目录 clone `https://github.com/iloat20/milanime.git`（浅克隆 main），配置 `user.name=MiniIME Dev`、`user.email=dev@miniime.local`、`gh auth setup-git`，执行 `git am v0.9.137.patch` 并 `git push origin main`。
4. 写 `notes.md`（总结本版修复与验收指标），执行 `gh release create v0.9.137 "$w\milanime-v0.9.137.apk#milanime-v0.9.137.apk" --repo iloat20/milanime --title "milanime v0.9.137" --notes-file notes.md`，再执行 `gh release view v0.9.137 --repo iloat20/milanime --json tagName,url,assets` 确认资产状态为 `uploaded`。
5. 切回 VM，执行 `git fetch https://github.com/iloat20/milanime.git main && git reset --keep FETCH_HEAD && git update-ref refs/remotes/origin/main FETCH_HEAD` 同步发布提交。
6. 最终交付：`present_files` 交付 `milanime-v0.9.137.apk`（仅一个交付入口），回复包含版本、关键修复结果、评测/延迟实测值、Git SHA-256 与 Release 链接。

Expected: GitHub Release `v0.9.137` 显示 APK 资产 `uploaded`；VM HEAD 与远端 main 一致；用户可下载安装 Release APK。

---

## 自查记录

- **Spec coverage:** 设计文档 §1 音节桶前缀（Task 1）、§2 混合简拼排序截断（Task 2）、§3 字面混合整词首屏保护（Task 3）、§4 单元/双后端/产品/指标/延迟/Release 验收（Task 0、4、5）全部覆盖。
- **Placeholder scan:** 未发现空泛步骤或未定项；所有阈值、命令、文件路径和接口签名均已写明。
- **Type consistency:** `key_prefix_in_syllables(&self, prefix: &str, syllable_count: usize, limit: usize) -> Vec<DictRow>`、`pinyin_index(&Path, &[PinyinRow<'_>]) -> PathBuf`、`lead_literal_mixed_abbreviation_words(&mut Vec<WordItem>, &str, usize)` 在各任务中一致。
- **Review Focus 覆盖:**
  1. 混合输入中内部单字母段保留字面 `%` 的语义由既有 `build_key_like_pattern` 保持，新增测试覆盖 `["n","hao"]` 与 `["wai","j","b"]`。
  2. 溢出桶按 `MAXIMUM_NUMBERED_SYLLABLES` 判断，8+ 音节统一 `>= syllable_count`，并有 7/8/9 音节专门测试。
  3. 同权重稳定排序与过滤后截断明确测试（`na'hao` 低权重、`ni'hao` 高权重、`na'hai` 不匹配）。
  4. 首屏保护只作用于含元音且无纠错的普通输入不触发（普通全拼不走 corrected_input，纯辅音走既有 helper），原首位纠错保留第 2 位且有幂等测试；`zongguo`/`shgf`/`nih`/`mtyqq`/`wmyqqgy` 与既有换位纠错单测纳入回归。
  5. 延迟对比脚本包含 `nihao`、`renmb`、`waijb`、`waib` 四组，门槛 10% 与 P99≤5ms 不入代码放宽。
- **Proportion:** 代码修改集中在 4 个 Rust 文件 + 3 个测试文件，版本/文档与发布步骤独立在最后任务；不改词库数据、索引格式、UI 或 Android 候选逻辑。