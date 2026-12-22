# 拼音词库与联想质量升级 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复“会议→痪”联想短路与残片问题，新增完整下一词搭配索引，补齐常用词覆盖并收紧低质候选。

**Architecture:** 离线由全量词典推导 `msime-nextword.bin`（NWX1 只读 mmap 索引），Rust 联想优先查该索引、缺失时回退旧词典续词并过滤；Android 在本地词对非空时仍异步回填合并，并过滤低置信单字词对；词库补全走可审计 TSV + 幂等重建；整句候选只做一级字表生僻字保守过滤。

**Tech Stack:** Rust（msime-engine vendor / JNI host）、Kotlin（Android IME）、Python 3（词库/索引构建）、Gradle（仅 Release APK）。

**Spec:** `docs/superpowers/specs/2026-12-22-lexicon-association-quality-design.md`

**执行方式：** 用户已明确要求主代理内联执行、不使用子代理；按 `superpowers:executing-plans` 逐任务实施。

## Global Constraints

- 完全离线，不新增外部语料、云端接口、遥测或第三方有版权争议词库。
- 不删除既有词条、不下调既有权重；新词权重不高于既有顶级常用词。
- 不改 IDXM 格式；新增独立 `msime-nextword.bin`，缺失时必须回退旧路径。
- 只构建并交付 Release APK；不构建/交付 debug APK；发布时 Release APK 上传 GitHub Release。
- 仓库根：`/home/user/Doubao/chats/38460722808620290/MiniIME`；工作树既有三个 `eval/` 脏文件不得提交或修改。
- VM 构建环境：Rust 使用 `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true` 与 `--offline`；Android 使用 `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2`、`ANDROID_HOME=/home/user/.andtools/sdk`、`GRADLE_USER_HOME=/home/user/.gradle`。
- 每个任务先写失败测试观察 RED，再实现到 GREEN，再提交；不得一次性补写整批测试。
- Rust 测试/构建前若改动 vendor，使用 `cargo test --manifest-path rust/Cargo.toml --offline`；Android 单测 `./gradlew :app:testDebugUnitTest --console=plain`。

## Review Focus

1. **单字上下文兼容**：`我`、`吃` 等 1 字已上屏词仍应得到“们/的/饭”等词内补全，不能被“仅多字走搭配索引”误伤。
2. **异步回填竞态**：本地词非空时切换输入框/隐藏键盘/开始新组字后，延迟 32/96/240ms 的回调不得把旧联想写进新状态。
3. **升级过渡旧数据包**：设备上旧代次目录没有 `msime-nextword.bin` 时，联想必须回退旧词典续词并仍过滤残片，不得崩溃或空白。
4. **词典重建幂等**：两次 `rebuild-lexicon.sh` 必须产出相同 IDXM/壳库/搭配索引；新词不得让“你好”等既有首选回退。
5. **个人词对误伤**：单字 count=1 隐藏，但 count≥2 以及多字 count=1 必须保留；不能把正常用户搭配一并过滤。

---

### Task 1: NWX1 搭配索引构建脚本与初版资产

**Files:**
- Create: `tools/build_nextword_index.py`
- Create: `tools/test_build_nextword_index.py`
- Create: `tools/lexicon/nextword_collocations.tsv`
- Modify: `scripts/rebuild-lexicon.sh`
- Output: `app/src/main/assets/dict/msime-nextword.bin`

**Interfaces:**
- Produces: CLI `python3 tools/build_nextword_index.py <full.db> <out.bin> [--collocations <tsv>]`；二进制格式 NWX1（见下）；Python 函数 `build_entries(db_path: str, collocations_path: str | None) -> list[Entry]` 与 `Entry(prev: str, next: str, pinyin: str, score: int)`。
- 格式（小端）：
  - Header 64B：`magic=b"NWX1"`（4）、`version u32=1`（4）、`entry_count u32`（4）、`prev_count u32`（4）、`reserved u32`（4）、`pad u32`（4），随后 5 个段表 `(off u32, size u32)`（40B），顺序固定：`prev_blob, next_blob, pinyin_blob, entries, prev_index`。
  - Entry 22B：`prev_off u32, prev_len u16, next_off u32, next_len u16, pinyin_off u32, pinyin_len u16, score i32`；按 `prev` UTF-8 升序、同 prev 内 `score` 降序、`next` 升序。
  - PrevIndex 10B：`prev_off u32, prev_len u16, start u32`；`prev` 升序，条目数由下一项 start（末项为 entry_count）推出。
  - 约束：`prev` 为 2+ 纯汉字，`next` 为 2–4 纯汉字；每个 prev 最多 16 条；`score ≥ 500`；`next` 首字不得在 `BAD_START=set("的了着过地得之型式性化")`，末字不得在 `BAD_END=set("的了着过地得之里们型式性化")`。

- [ ] **Step 1: 写失败测试** `tools/test_build_nextword_index.py`

```python
import importlib.util, os, sqlite3, struct, tempfile, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("build_nextword_index.py")

def load_module():
    spec = importlib.util.spec_from_file_location("bni", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod

class BuildNextWordTest(unittest.TestCase):
    def test_meeting_pairs_filter_fragments_and_sort(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute('CREATE TABLE tbl_2 (key TEXT, jp TEXT, value TEXT, weight INTEGER)')
            rows = [
                ("hui'yi'yao'qiu", "hyyq", "会议要求", 16000),
                ("hui'yi'ji'yao", "hyjy", "会议纪要", 9000),
                ("hui'yi'shi'li", "hysl", "会议室里", 5000),
                ("hui'yi'de'wo", "hydw", "会议的我", 4000),
                ("gu'piao'xing'ji'jin", "gpxjj", "股票型基金", 8000),
                ("gu'piao'shi'chang", "gpsc", "股票市场", 43000),
                ("gu'piao", "gp", "股票", 43332),
                ("ji'jin", "jj", "基金", 15000),
                ("hui'yi", "hy", "会议", 50000),
                ("yao'qiu", "yq", "要求", 20000),
                ("ji'yao", "jy", "纪要", 9000),
                ("shi'li", "sl", "室里", 1000),
                ("de'wo", "dw", "的我", 1000),
                ("xing'ji'jin", "xjj", "型基金", 1000),
            ]
            con.executemany("INSERT INTO tbl_2 VALUES (?,?,?,?)", rows)
            con.commit(); con.close()
            mod = load_module()
            entries = mod.build_entries(db, None)
            by_prev = {}
            for e in entries:
                by_prev.setdefault(e.prev, []).append((e.next, e.score, e.pinyin))
            self.assertEqual(by_prev["会议"], [("要求", 16000, "yao'qiu"), ("纪要", 9000, "ji'yao")])
            self.assertEqual(by_prev["股票"], [("市场", 43000, "shi'chang")])

    def test_roundtrip_binary_has_magic_and_lookup(self):
        # 构造最小 entries 写盘，再读回校验 header 与首条记录
        mod = load_module()
        with tempfile.TemporaryDirectory() as td:
            out = os.path.join(td, "next.bin")
            mod.write_index([mod.Entry("会议", "要求", "yao'qiu", 16000)], out)
            data = Path(out).read_bytes()
            self.assertEqual(data[:4], b"NWX1")
            count = struct.unpack_from("<I", data, 8)[0]
            self.assertEqual(count, 1)
            self.assertEqual(mod.lookup(out, "会议"), [("要求", "yao'qiu", 16000)])

if __name__ == "__main__":
    unittest.main()
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `python3 -m unittest tools/test_build_nextword_index.py -v`
Expected: FAIL（`No such file or directory: .../build_nextword_index.py`）。

- [ ] **Step 3: 实现 `tools/build_nextword_index.py`**

- 定义 `Entry = namedtuple("Entry", "prev next pinyin score")`。
- `_load_rows(db_path)` 遍历 `tbl_%`，读取 `key,value,weight`；按 `value` 建词集合。
- 遍历 `len(value) in 4..=8` 且 `key` 音节数等于 `len(value)` 的行：枚举 `k=2..len-2`，左右段均在 `words` 且右段长度 2–4、均为汉字、满足 `BAD_START/BAD_END`，右侧拼音取 `key.split("'")[k:]` 拼接；同一 `(left,right)` 取最大 `weight`。
- 读取 `--collocations` TSV（`prev\tnext\tpinyin\tscore\tcategory`，可带 `#` 注释），做同样过滤并覆盖同键 score。
- 按 prev 分组，排序 `(-score,next)`，每 prev 保留 Top 16 且 `score>=500`。
- 按上述 NWX1 布局写入文件；`lookup(path, prev)` 解析用于测试。
- `scripts/rebuild-lexicon.sh` 增加 `NEXT="app/src/main/assets/dict/msime-nextword.bin"`，在构建 IDXM 后执行 `python3 tools/build_nextword_index.py "$FULL" "$NEXT" --collocations tools/lexicon/nextword_collocations.tsv`，并输出体积统计。

- [ ] **Step 4: 创建搭配补充表** `tools/lexicon/nextword_collocations.tsv`

```tsv
# 米兰键盘手写下一词搭配（仅补充/加权常见搭配，全部自有内容）
# 列：前词	下一词	拼音	搭配分	类别
会议	纪要	ji yao	20000	会议
会议	记录	ji lu	18000	会议
会议	召开	zhao kai	16000	会议
会议	结束	jie shu	12000	会议
会议	讨论	tao lun	12000	会议
会议	议程	yi cheng	12000	会议
微信	支付	zhi fu	15000	科技
电话	联系	lian xi	15000	通讯
```

- [ ] **Step 5: 运行测试与生成资产**

Run: `python3 -m unittest tools/test_build_nextword_index.py -v`
Expected: PASS（2 tests）。

Run: `mkdir -p /tmp/lexicon_recon && gunzip -c tools/lexicon/msime-pinyin.full.db.gz > /tmp/lexicon_recon/full.db && python3 tools/build_nextword_index.py /tmp/lexicon_recon/full.db app/src/main/assets/dict/msime-nextword.bin --collocations tools/lexicon/nextword_collocations.tsv`
Expected: 输出 entry/prev 计数，文件存在且 ≤6,000,000 B；抽查 `lookup(..., "会议")` 无 `室里`/`的我`，含 `要求/认为/纪要/记录/制度`。

- [ ] **Step 6: Commit**

```bash
git add tools/build_nextword_index.py tools/test_build_nextword_index.py tools/lexicon/nextword_collocations.tsv scripts/rebuild-lexicon.sh app/src/main/assets/dict/msime-nextword.bin
git commit -m "feat(lexicon): 生成完整下一词搭配索引"
```

---

### Task 2: Rust NextWordIndex、联想接入与个人单字词对过滤

**Files:**
- Create: `rust/vendor/msime-engine/src/dictionary/nextword.rs`
- Modify: `rust/vendor/msime-engine/src/dictionary/mod.rs`
- Modify: `rust/vendor/msime-engine/src/dictionary/pinyin.rs`
- Modify: `rust/vendor/msime-engine/src/assets.rs`
- Modify: `rust/vendor/msime-engine/src/user_dictionary/generation.rs`
- Modify: `rust/vendor/msime-engine/src/session/prediction.rs`
- Test: `rust/vendor/msime-engine/src/session/prediction.rs`（内联 `#[cfg(test)]`）
- Test: `rust/tests/nextword_prediction_regression.rs`

**Interfaces:**
- Consumes: Task 1 的 NWX1 资产格式；既有 `DictRow { key, value, weight }`。
- Produces:
  - `NextWordIndex::load(path: &Path) -> Option<Self>`；`NextWordIndex::lookup(&self, word: &str, limit: usize) -> Vec<DictRow>`（`key` 为下一词拼音、`value` 为下一词、`weight` 为搭配分）。
  - `dictionary::nextword::suffix_allowed(previous_chars: usize, suffix: &str) -> bool`。
  - `assets::NEXT_WORD_INDEX = "msime-nextword.bin"`。
  - `PinyinDatabase::query_next_words_with_index(index: &PrefixIndex, next_word_index: Option<&NextWordIndex>, word: &str, pinyin: &str, limit: usize) -> Vec<DictRow>`。
  - `PinyinDatabase::query_next_words_readonly(connection: &Connection, next_word_index: Option<&NextWordIndex>, word: &str, pinyin: &str, limit: usize) -> Vec<DictRow>`。

- [ ] **Step 1: 写失败测试** `rust/tests/nextword_prediction_regression.rs`

```rust
use std::path::Path;
use msime_engine::{Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions, prepare_runtime_paths};

fn session(tag: &str, async_pred: bool) -> (Session, std::path::PathBuf) {
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-nw-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths(&dict, &work.join("user"), &work.join("cache"), "eval-nw").unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut o = SessionOptions::new(paths);
    o.learning = true;
    o.next_word_prediction = true;
    o.fuzzy_pinyin = FuzzyPinyinOptions { rules: 0 };
    let mut s = Session::new(o).unwrap();
    s.set_async_prediction(async_pred);
    (s, work)
}

fn commit_huiyi(s: &mut Session) -> Vec<String> {
    for b in b"huiyi" { s.character(*b, false); }
    s.command(Command::CommitCandidate);
    for _ in 0..50 {
        s.poll_prediction();
        let snap = s.display_snapshot();
        if snap.prediction {
            return snap.candidates.iter().map(|c| c.word.to_string()).collect();
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    panic!("联想未在 500ms 内就绪");
}

#[test]
fn meeting_prediction_is_complete_next_words_sync_and_async() {
    for (tag, is_async) in [("sync", false), ("async", true)] {
        let (mut s, work) = session(tag, is_async);
        let words = commit_huiyi(&mut s);
        for want in ["要求", "认为", "纪要", "记录", "制度", "服务", "系统"] {
            assert!(words.iter().any(|w| w == want), "{} 缺失 {}: {:?}", tag, want, words);
        }
        for bad in ["痪", "上", "室", "的", "室里"] {
            assert!(!words.iter().any(|w| w == bad), "{} 不应出现残片 {}: {:?}", tag, bad, words);
        }
        assert!(words.len() >= 12, "{} 联想过少: {:?}", tag, words);
        let _ = std::fs::remove_dir_all(work);
    }
}

#[test]
fn missing_nextword_index_falls_back_to_filtered_dictionary_continuation() {
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-nw-fallback-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths(&dict, &work.join("user"), &work.join("cache"), "eval-nw-fallback").unwrap();
    // prepare_runtime_paths 已把资源复制到代次目录；删除该代次里的下一篇索引模拟旧数据包。
    let _ = std::fs::remove_file(paths.dictionary("msime-nextword.bin"));
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut o = SessionOptions::new(paths);
    o.learning = false;
    o.next_word_prediction = true;
    o.fuzzy_pinyin = FuzzyPinyinOptions { rules: 0 };
    let mut s = Session::new(o).unwrap();
    let words = commit_huiyi(&mut s);
    assert!(words.iter().any(|w| w == "要求"), "回退仍应给完整下一词: {:?}", words);
    assert!(!words.iter().any(|w| w == "室里" || w == "上" || w == "室"), "回退仍要过滤残片: {:?}", words);
    let _ = std::fs::remove_dir_all(work);
}
```

并在 `prediction.rs` 底部加单元测试：
```rust
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn one_off_single_char_personal_pair_is_hidden() {
        let one = assemble("会议", "hui'yi", vec![("痪".to_string(), 1)], vec![]);
        assert!(one.rows.iter().all(|r| r.word != "痪"));
        let two = assemble("会议", "hui'yi", vec![("痪".to_string(), 2)], vec![]);
        assert!(two.rows.iter().any(|r| r.word == "痪"));
    }
    #[test] fn multi_char_previous_rejects_fragments() {
        assert!(suffix_allowed(2, "要求"));
        assert!(!suffix_allowed(2, "室里"));
        assert!(!suffix_allowed(2, "的我"));
        assert!(!suffix_allowed(2, "上"));
        assert!(suffix_allowed(1, "们"));
    }
}
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline --test nextword_prediction_regression`
Expected: 编译失败（`NextWordIndex` / 新签名不存在）。

- [ ] **Step 3: 实现 `nextword.rs` 与模块/资产/代次接线**

- `NextWordIndex::load`: mmap 文件，校验 magic/version/count/sections/边界/长度；任何失败返回 `None`。
- `lookup`: 在 `prev_index` 上按 UTF-8 字节二分查找 `word`，命中后线性读取该 prev 的 entries 直到下一个 prev start，按原顺序返回 `DictRow`，最多 `limit`。
- `suffix_allowed`: `previous_chars == 1` 返回 `!suffix.is_empty()`；否则要求 `suffix.chars().count() >= 2` 且首/末字不在 Task 1 同一组 `BAD_START/BAD_END`。
- `assets.rs` 加 `NEXT_WORD_INDEX`；`dictionary/mod.rs` 加 `pub mod nextword;`；`generation.rs` 的 `GENERATION_COPIES` 增加到 `[&str; 4]` 并加入 `assets::NEXT_WORD_INDEX`。

- [ ] **Step 4: 接入 `PinyinDatabase` 与异步预取**

- `PinyinDatabase` 增加 `next_word_index: Option<NextWordIndex>`，`open` 时从 `path.with_file_name(assets::NEXT_WORD_INDEX)` 加载。
- `query_next_words`：当 `word.chars().count() >= 2` 时先 `lookup(word, limit)`，非空直接返回；否则走原路径，但 IDXM 与 SQL 结果在收集/截断前都经 `suffix_allowed(word_chars, suffix)` 过滤。注意在过滤后再 `truncate(limit)`。
- `query_next_words_with_index` / `query_next_words_readonly` 增加 `Option<&NextWordIndex>` 参数，内部同样“多字优先索引、缺失回退旧路径并过滤”。
- `prediction.rs` 的 `PrefetchDictionary` 增加 `next_word_index: Option<NextWordIndex>` 并在初始化时与 PrefixIndex 一起加载；调用新签名。`assemble` 的个人行循环加 `if next.chars().count() == 1 && count < 2 { continue; }`。

- [ ] **Step 5: 运行测试验证 GREEN**

Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline --test nextword_prediction_regression`
Expected: PASS。
Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline prediction::tests`
Expected: PASS。再跑 `cargo test --manifest-path rust/Cargo.toml --offline --test prediction_abundance` 确认 `我` 后仍有 `们/的`。

- [ ] **Step 6: Commit**

```bash
git add rust/vendor/msime-engine/src/dictionary/nextword.rs rust/vendor/msime-engine/src/dictionary/mod.rs rust/vendor/msime-engine/src/dictionary/pinyin.rs rust/vendor/msime-engine/src/assets.rs rust/vendor/msime-engine/src/user_dictionary/generation.rs rust/vendor/msime-engine/src/session/prediction.rs rust/tests/nextword_prediction_regression.rs
git commit -m "feat(engine): 联想改用完整下一词搭配索引并过滤低置信个人词对"
```

---

### Task 3: Android 联想回填解除短路与本地词对卫生

**Files:**
- Create: `app/src/main/java/com/milanime/PredictionHygienePolicy.kt`
- Modify: `app/src/main/java/com/milanime/LocalPredictor.kt`
- Modify: `app/src/main/java/com/milanime/ImeService.kt`
- Test: `app/src/test/java/com/milanime/PredictionHygienePolicyTest.kt`
- Test: `app/src/test/java/com/milanime/PredictionRefillSourceTest.kt`

**Interfaces:**
- Consumes: 既有 `PredictionMergePolicy.merge(engineWords, baseMap, localPreds, maxWords)`；`CandidateUi.MAX_CANDIDATES`。
- Produces:
  - `PredictionHygienePolicy.shouldScheduleRefill(composing: Boolean, predictionAllowed: Boolean, predicting: Boolean): Boolean`
  - `PredictionHygienePolicy.displayable(previous: String, next: String, count: Int): Boolean`
  - `ImeService.schedulePredictionRefill()` 改为 32ms/96ms/240ms 三个有界轮询并持有可取消的 `predictionRefill3`。

- [ ] **Step 1: 写失败测试** `PredictionHygienePolicyTest.kt`

```kotlin
package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PredictionHygienePolicyTest {
    @Test fun oneOffSingleCharPairIsHidden() {
        assertFalse(PredictionHygienePolicy.displayable("会议", "痪", 1))
        assertTrue(PredictionHygienePolicy.displayable("会议", "痪", 2))
        assertTrue(PredictionHygienePolicy.displayable("会议", "纪要", 1))
        assertFalse(PredictionHygienePolicy.displayable("会议", "会议", 2))
        assertFalse(PredictionHygienePolicy.displayable("会议", "abc", 5))
    }

    @Test fun refillIsScheduledWhenLocalWordsExistAndEngineIsNotReady() {
        assertTrue(PredictionHygienePolicy.shouldScheduleRefill(false, true, false))
        assertFalse("组字态不回填", PredictionHygienePolicy.shouldScheduleRefill(true, true, false))
        assertFalse("预测关闭不回填", PredictionHygienePolicy.shouldScheduleRefill(false, false, false))
        assertFalse("引擎已就绪无需轮询", PredictionHygienePolicy.shouldScheduleRefill(false, true, true))
    }
}
```

`PredictionRefillSourceTest.kt`：
```kotlin
package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PredictionRefillSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()

    @Test fun applySnapshotSchedulesRefillBeforeLocalEmptyEarlyReturn() {
        val block = ime.substringAfter("val localPreds =").substringBefore("// 组字态")
        assertTrue(block.contains("PredictionHygienePolicy.shouldScheduleRefill("))
        assertTrue("应先安排回填", block.indexOf("schedulePredictionRefill()") < block.indexOf("localPreds.isEmpty()"))
        assertTrue(block.contains("predictionRefill3") || ime.contains("predictionRefill3"))
        assertTrue(ime.contains("mainHandler.postDelayed(r3, 240L)"))
        val cancel = ime.substringAfter("private fun cancelPredictionRefill()").substringBefore("private fun schedulePredictionRefill()")
        assertTrue("取消回填必须移除第三个轮询", cancel.contains("predictionRefill3"))
        val schedule = ime.substringAfter("private fun schedulePredictionRefill()").substringBefore("private fun promoteRemembered")
        assertTrue("第三次轮询仍校验会话 token", schedule.substringAfter("val r3 = Runnable").contains("token == inputSessionToken"))
    }
}
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle ./gradlew :app:testDebugUnitTest --tests "com.milanime.PredictionHygienePolicyTest" --tests "com.milanime.PredictionRefillSourceTest" --console=plain`
Expected: FAIL（类/字段不存在）。

- [ ] **Step 3: 实现 `PredictionHygienePolicy.kt` 并接入 `LocalPredictor`**

```kotlin
object PredictionHygienePolicy {
    fun shouldScheduleRefill(composing: Boolean, predictionAllowed: Boolean, predicting: Boolean): Boolean =
        !composing && predictionAllowed && !predicting

    fun displayable(previous: String, next: String, count: Int): Boolean {
        if (previous.isEmpty() || next.isEmpty() || next == previous || count <= 0) return false
        if (next.length > 6) return false
        for (ch in next) if (ch.code !in 0x4E00..0x9FFF) return false
        return next.length >= 2 || count >= 2
    }
}
```

`LocalPredictor.predict` 排序后遍历 `entries` 时改为 `if (!PredictionHygienePolicy.displayable(prev, e.key, e.value)) continue`，再添加到 `out` 并按 limit 截断。

- [ ] **Step 4: 修改 `ImeService.applySnapshot` 与 `schedulePredictionRefill`**

- 在 `val localPreds = ...` 之后、空态 `if (` 之前加：
```kotlin
if (PredictionHygienePolicy.shouldScheduleRefill(composing, predictionAllowed(), predicting)) {
    schedulePredictionRefill()
}
```
- 保留原 `if (!composing && !predicting && localPreds.isEmpty()) { ...; return }`，但不再在分支内调用 `schedulePredictionRefill()`，确保本地词非空时也会先安排轮询。
- `schedulePredictionRefill` 增加 `predictionRefill3` 字段，`cancelPredictionRefill()` 移除它，`schedulePredictionRefill()` 增加第三个 Runnable 并在 `240L` 毫秒后执行同样 token/composing/chinese 校验的 `refreshCandidateBar()`。

- [ ] **Step 5: 运行 Android 单测验证 GREEN**

Run: 同 Step 2 命令。
Expected: PASS（`PredictionHygienePolicyTest` 与 `PredictionRefillSourceTest`）。
Run: `... ./gradlew :app:testDebugUnitTest --tests "com.milanime.PredictionMergePolicyTest" --console=plain`
Expected: PASS。

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/milanime/PredictionHygienePolicy.kt app/src/main/java/com/milanime/LocalPredictor.kt app/src/main/java/com/milanime/ImeService.kt app/src/test/java/com/milanime/PredictionHygienePolicyTest.kt app/src/test/java/com/milanime/PredictionRefillSourceTest.kt
git commit -m "fix(ime): 本地联想不再短路异步回填并过滤低置信词对"
```

---

### Task 4: 常用词补全与低质整句生僻字过滤

**Files:**
- Create: `tools/lexicon/supplement_common_v2.tsv`
- Create: `tools/build_common_han_table.py`
- Create: `rust/src/common_han_table.rs`
- Create: `rust/src/candidate_hygiene.rs`
- Modify: `rust/src/lib.rs`
- Modify: `rust/src/engine.rs`
- Modify: `scripts/rebuild-lexicon.sh`
- Modify: `tools/lexicon/COVERAGE_REPORT.md`
- Test: `rust/src/candidate_hygiene.rs` 内联测试

**Interfaces:**
- Produces: `candidate_hygiene::has_rare_han(word: &str) -> bool`（仅汉字字符，任一汉字不在 `level1_3500.tsv` 即 true）；`tools/build_common_han_table.py` 生成 `COMMON_HAN: [u32; 3500]` 与 `is_common_han(c: char) -> bool`。
- 消费：Task 1 `msime-nextword.bin` 重建流程。

- [ ] **Step 1: 写失败测试** `rust/src/candidate_hygiene.rs`（先只建测试占位与 `candidate_hygiene` 模块声明）

```rust
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn flags_rare_han_and_keeps_common_sentences() {
        assert!(!has_rare_han("会议纪要"));
        assert!(!has_rare_han("你好世界"));
        assert!(has_rare_han("会议龘"));
        assert!(!has_rare_han("hello"));
    }
}
```

Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline candidate_hygiene`
Expected: FAIL（模块/函数未定义）。

- [ ] **Step 2: 实现常用字表生成与 `candidate_hygiene`**

- `tools/build_common_han_table.py`：读取 `tools/lexicon/level1_3500.tsv`（跳过 `#`，取第二列首字，校验恰好 3500 个唯一汉字），输出排序的 `pub(crate) static COMMON_HAN: [u32; 3500] = [...];` 及 `pub(crate) fn is_common_han(c: char) -> bool { COMMON_HAN.binary_search(&(c as u32)).is_ok() }` 到 `rust/src/common_han_table.rs`。
- `rust/src/candidate_hygiene.rs`：`include!("common_han_table.rs");`；`pub(crate) fn has_rare_han(word: &str) -> bool { word.chars().any(|c| ('\u{4E00}'..='\u{9FFF}').contains(&c) && !is_common_han(c)) }`。
- `rust/src/lib.rs` 增加 `pub(crate) mod candidate_hygiene;`。
- `engine.rs` 的 `snapshot_of_into` 两条循环（borrowed 与 fallback）在 `if word.is_empty()` 之后加：
```rust
if item.sentence_association && crate::candidate_hygiene::has_rare_han(word) {
    continue;
}
```

- [ ] **Step 3: 运行 Rust 测试确认 GREEN**

Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline candidate_hygiene`
Expected: PASS。

- [ ] **Step 4: 生成并审计常用词补充表** `tools/lexicon/supplement_common_v2.tsv`

- 用 `tools/lexicon/common_words_benchmark.tsv` 与 `idioms_benchmark.tsv` 对照当前全量词库列出缺失项；人工审计后写入 TSV（`词\t拼音音节空格分隔\t权重\t类别`，`#` 注释说明来源与排除项）。
- 纳入规则：现代规范常用词、通用规范异形词、常用成语；排除繁体、纯音译人名/地名碎片、数量短语片段、跨词切分残片。权重：2–4 字常用词 ≤10000，成语/长词 ≤6000；不覆盖已有词条。
- 修改 `scripts/rebuild-lexicon.sh` 在 finance 合并后加：
```bash
python3 scripts/merge-common-lexicon.py --db "$FULL" --en-db "$EN_DB" --tsv tools/lexicon/supplement_common_v2.tsv
```
- 运行 `bash scripts/rebuild-lexicon.sh` 两次，确认第二次无 diff；运行 `python3 scripts/audit-dict-coverage.py`（或脚本现有报告入口）更新 `tools/lexicon/COVERAGE_REPORT.md`，记录实际覆盖率、新增词条数、`msime-pinyin.idx` 新字节数。

- [ ] **Step 5: 运行词库与回归验证**

Run: `bash scripts/rebuild-lexicon.sh && git diff --stat`（重复运行一次，确认第二次重建产物无差异，重建幂等）。
Run: `gunzip -c tools/lexicon/msime-pinyin.full.db.gz > /tmp/lexicon_recon/full.db && python3 scripts/audit-dict-coverage.py --db /tmp/lexicon_recon/full.db`
Expected: 报告中 2–4 字覆盖率均 ≥99%、5 字 ≥90%，且 `你好/今天/中国/微信/人工智能/画蛇添足` 抽查命中；不达标则只补审计通过词条或记录原因，不堆碎片。

- [ ] **Step 6: Commit**

```bash
git add tools/lexicon/supplement_common_v2.tsv tools/build_common_han_table.py rust/src/common_han_table.rs rust/src/candidate_hygiene.rs rust/src/engine.rs scripts/rebuild-lexicon.sh tools/lexicon/COVERAGE_REPORT.md tools/lexicon/msime-pinyin.full.db.gz app/src/main/assets/dict/msime-pinyin.idx app/src/main/assets/dict/msime-pinyin.db app/src/main/assets/dict/msime-nextword.bin
git commit -m "feat(lexicon): 补全常用词并过滤整句生僻字候选"
```

---

### Task 5: 数据版本提升、全量回归与指标验收

**Files:**
- Modify: `app/src/main/java/com/milanime/DictInstaller.kt`
- Modify: `rust/src/engine.rs`（`DICT_CONTENT_ID`）
- Modify: `app/build.gradle.kts`
- Modify: `README.md`（版本说明，按既有格式追加）
- Test: 现有 Rust/Android 全套测试与评测脚本

**Interfaces:**
- Consumes: Task 1–4 的资产与代码；Task 4 产出的新 `msime-pinyin.idx` 大小。
- 产出：`DATA_VERSION="2.0.55"`、`DICT_CONTENT_ID="dict-v2_0_55"`、`RUNTIME_FILES` 包含 `"msime-nextword.bin"`、`PINYIN_INDEX_BYTES` 更新为实际新索引长度、`versionCode=179`、`versionName="0.9.138"`。

- [ ] **Step 1: 同步版本与资产清单**

- `DictInstaller.kt`：`DATA_VERSION = "2.0.55"`；`RUNTIME_FILES` 增加 `"msime-nextword.bin"`；`PINYIN_INDEX_BYTES` 更新为 Task 4 重建后的实际字节数。
- `rust/src/engine.rs`：`DICT_CONTENT_ID = "dict-v2_0_55"`。
- `app/build.gradle.kts`：`versionCode = 179`、`versionName = "0.9.138"`。

- [ ] **Step 2: 运行全量 Rust 测试**

Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline`
Expected: 全部 18+ 目标通过，无警告/失败；记录测试目标数。

- [ ] **Step 3: 运行全量 Android 单测与评测**

Run: `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle ./gradlew :app:testDebugUnitTest --console=plain`
Expected: 全部通过（含新增 2 个测试类）。
Run: `bash scripts/run-eval.sh`（及项目既有滑度/隐私脚本）
Expected: 打字质量 Top1/Top5 不回退；延迟 P99≤5ms 且无 >10% 回退；隐私体检 7/7。若整句生僻字降权导致评测回退，按设计保留联想侧过滤并回退该降权后重测。

- [ ] **Step 4: 构建 Release APK 并验证体积**

Run: `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle bash scripts/build-rust.sh`（若 libmilanime.so 需要更新），再 `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle ./gradlew :app:assembleRelease --console=plain`。
Expected: 产出 `app/build/outputs/apk/release/app-release.apk`；检查大小相对 v0.9.137（35,453,772 B）增量 ≤2.5 MB（或按项目 80 MB 门禁）；`sha256sum` 记录。
Run: `bash scripts/check-privacy.sh`、`bash scripts/check-release-signing.sh`。
Expected: 全部通过。

- [ ] **Step 5: 更新 README 版本记录并 Commit**

```bash
git add app/src/main/java/com/milanime/DictInstaller.kt rust/src/engine.rs app/build.gradle.kts README.md
git commit -m "chore(release): 提升词库数据版本并更新应用版本为 v0.9.138"
```

---

### Task 6: 发布 v0.9.138 Release APK（GitHub Release）

**Files:**
- No repo code change；使用 Task 5 产物。
- 交付物：复制到 `/home/user/Doubao/chats/38460722808620290/milanime-v0.9.138.apk`；GitHub Release `v0.9.138` 资产 `milanime-v0.9.138.apk`。

- [ ] **Step 1: 确认本地与远端同步**

Run: `git status --short && git log -3 --oneline`；确认只保留既有 `eval/` 脏文件，不把它们提交。
- 若需 GitHub 发布：按项目既有流程在 OI 环境应用补丁/推送（VM 与远端一致），`gh release view v0.9.138` 不存在后创建 tag 并上传 APK；确认资产状态 `uploaded`。
- 不构建/交付 debug APK。

- [ ] **Step 2: 交付**

- 把 Release APK 复制到项目主目录并调用 `present_files` 交付一次；最终回复给出大小、SHA-256、版本与 Release 链接。
- 确认 deliverable 最新版本，不重复交付同一 APK，不附带中间文件。