# 词库质量重建 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 清洗现有 58 万条拼音词库，按现代汉语词频重排权重，清除繁体/异读/扩充区/碎片噪声并重建 IDXM、壳库与 NWX1 联想索引，交付 v0.9.139 Release APK。

**Architecture:** 保留当前全量库为不可变基线源；新增可复现的 Python 清洗/校准管线（OpenCC 繁→简、一级 3500 字单字表、停用词、`wordfreq` zipf 权重、核心/扩展权重带、pypinyin 读音校验），输出同 schema 的干净 `full.db`，再沿用现有 `build_pinyin_index.py` / `build_runtime_shell_db.py` / `build_nextword_index.py` 重建运行时资产。Rust 与 IDXM/NWX1 二进制格式不变，只同步数据版本、索引字节长度与应用版本号。

**Tech Stack:** Python 3.12（sqlite3、opencc-python-reimplemented、pypinyin、wordfreq + jieba、unittest）、Bash；Rust/Android 仅做版本常量同步与全量回归。

**Spec:** `docs/superpowers/specs/2026-12-22-lexicon-quality-rebuild-design.md`

## Global Constraints

- 只构建与交付 Release APK，不构建/交付 debug APK；发布时 release APK 作为 GitHub Release 资产上传。
- 禁止使用子代理；实现者自己完成并做 self-review。
- 不修改或提交既有工作树脏文件：`eval/eval_report_zh_product.txt`、`eval/eval_smoothness_jvm_after.txt`、`eval/eval_smoothness_jvm_decode_v099.txt`（实现期间跑评测可覆盖其内容，但不得 `git add`）。
- 新词源必须许可证清晰且登记在 `tools/lexicon/sources.lock.json`；不引入商业词库、不新增网络权限、不收集真实用户输入。
- IDXM v1 与 NWX1 v1 二进制格式不变；不修改 Rust 查询接口。
- 版本目标：`versionCode = 180`、`versionName = "0.9.139"`、`DictInstaller.DATA_VERSION = "2.0.56"`、`rust/src/engine.rs DICT_CONTENT_ID = "dict-v2_0_56"`；`PINYIN_INDEX_BYTES` 由最终重建结果填入。
- 单字核心严格使用 `tools/lexicon/level1_3500.tsv` 的 3500 字与参考读音；多字词按词频/来源分层，不能一刀切删除一级字表外汉字词条。
- 性能门禁：host 逐键 P99 ≤5ms；APK 体积 ≤ v0.9.138（37,083,408 B）+ 2.5 MB（目标净下降）。
- 幂等：连续两次 `bash scripts/rebuild-lexicon.sh`，`full.db.gz` / `msime-pinyin.idx` / `msime-pinyin.db` / `msime-nextword.bin` 哈希一致。

## Review Focus

1. **源与产物同路径导致自吞**：builder 若直接以 `msime-pinyin.full.db.gz` 同时作为输入源和输出，第二次重建会基于已清洗库漂移；Task 4 必须测试 `base_db == out_db` 路径时拒绝执行，并固定从 `tools/lexicon/sources/base-2.0.55.db.gz` 读。
2. **合法项目词被清洗规则误删**：`common_lexicon/finance_stock_lexicon/supplement_common*/` 含一级字表外汉字或专名；Task 3 测试必须保证这些 TSV 词条按项目源进入结果且不被停用正则/单字规则误删。
3. **繁体从单字/名字/多字词侧面漏回**：OpenCC 只按字符转换，不能漏掉单字繁体与多字繁体重复；Task 1 审计与 Task 5 门禁都断言运行库含繁体条目为 0、繁简重复组为 0。
4. **索引资产与运行时指纹脱节**：重建后 `PINYIN_INDEX_BYTES`、`DATA_VERSION`、`DICT_CONTENT_ID` 未同步会让覆盖安装设备保留旧索引/空候选；Task 5 必须跑 Android 资产回归并校验 APK 内 `msime-pinyin.idx` 长度与常量一致。
5. **清洗后 NWX1 搭配不足或含垃圾**：过滤后 4–8 字词条减少可能让「会议」联想空掉；Task 5 必须验证 NWX1 中「会议」top 含纪要/记录/要求/召开等完整词且无单字残片，并保留 `nextword_prediction_regression` 通过。

---

### Task 1: 词库质量审计工具与基线报告

**Files:**
- Create: `tools/audit_lexicon_quality.py`
- Create: `tools/test_audit_lexicon_quality.py`
- Create: `tools/lexicon/QUALITY_REPORT.md`

**Interfaces:**
- Produces:
  - `audit_lexicon_quality.iter_rows(db_path: str) -> list[Row]`，`Row = namedtuple("Row", "table key jp value weight")`；
  - `audit_lexicon_quality.audit(db_path: str, level1_path: str) -> dict`，返回 `total`, `contains_traditional`, `trad_simp_duplicate_groups`, `single_entries`, `single_unique_chars`, `single_outside_level1`, `single_keys_with_trad_top8`, `single_keys_with_non_l1_top8`, `non_basic_han_entries`, `weight_flat_9`, `weight_flat_100`, `weight_zero` 等整数指标；
  - CLI：`python3 tools/audit_lexicon_quality.py --db <full.db> --level1 tools/lexicon/level1_3500.tsv --md-out tools/lexicon/QUALITY_REPORT.md`。

- [ ] **Step 1: 写失败测试**

```python
# tools/test_audit_lexicon_quality.py
import importlib.util, sqlite3, tempfile, os, unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("audit_lexicon_quality.py")

def load_module():
    spec = importlib.util.spec_from_file_location("alq", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod

class AuditLexiconQualityTest(unittest.TestCase):
    def test_counts_traditional_duplicates_and_single_char_noise(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db")
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE tbl_1_g (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.execute("CREATE TABLE tbl_2_a (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.executemany("INSERT INTO tbl_1_g VALUES (?,?,?,?)", [
                ("ai", "a", "爱", 500000), ("ai", "a", "愛", 1900),
                ("guo", "g", "过", 100000), ("guo", "g", "過", 90000),
                ("cen", "c", "岑", 5000), ("cen", "c", "嵾", 4000),
                ("guo", "g", "果", 80000), ("guo", "g", "国", 70000),
                ("guo", "g", "锅", 60000), ("guo", "g", "郭", 50000),
                ("guo", "g", "裹", 40000), ("guo", "g", "帼", 30000),
            ])
            con.executemany("INSERT INTO tbl_2_a VALUES (?,?,?,?)", [
                ("ai'qing", "aq", "爱情", 100), ("ai'qing", "aq", "愛情", 9),
                ("da'lao", "dl", "大佬", 100), ("ji'𭎂", "jj", "鸡𭎂", 9),
            ])
            con.commit(); con.close()
            l1 = os.path.join(td, "l1.tsv")
            Path(l1).write_text("# h\n1\t爱\ta i\n2\t过\tguo\n3\t岑\tcen\n4\t果\tguo\n5\t国\tguo\n6\t锅\tguo\n7\t郭\tguo\n8\t裹\tguo\n9\t帼\tguo\n", encoding="utf-8")
            r = load_module().audit(db, l1)
            self.assertEqual(r["total"], 14)
            self.assertEqual(r["contains_traditional"], 3)
            self.assertGreaterEqual(r["trad_simp_duplicate_groups"], 2)
            self.assertEqual(r["single_entries"], 12)
            self.assertEqual(r["single_unique_chars"], 12)
            self.assertGreaterEqual(r["single_keys_with_trad_top8"], 2)
            self.assertGreaterEqual(r["single_keys_with_non_l1_top8"], 1)
            self.assertEqual(r["non_basic_han_entries"], 1)
            self.assertEqual(r["weight_flat_9"], 2)

if __name__ == "__main__":
    unittest.main()
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `cd /home/user/Doubao/chats/38460722808620290/MiniIME && python3 -m unittest tools/test_audit_lexicon_quality.py -v`
Expected: FAIL（`audit_lexicon_quality.py` 不存在）。

- [ ] **Step 3: 实现审计脚本**

实现要求：
- 读取全部 `tbl_%` 表；用 `opencc.OpenCC("t2s")` 判断 `convert(value) != value` 为含繁体；
- 按 `convert(value)` 分组统计繁简重复组（组内既有繁体又有简体时计入）；
- 对单字表按 `key` 分组、`weight DESC, value ASC` 排序取 top8，统计多少 key 的 top8 含繁体/非一级字；
- 统计 CJK 扩充区（`U+3400..U+4DBF`、`U+20000..U+3134F`）与含非汉字字符条目数；
- 统计 `weight == 9 / 100 / 0` 条目数；
- 输出 Markdown 报告与可读 JSON 到 stdout（`--json` 时只输出 JSON）。

- [ ] **Step 4: 跑测试并生成基线报告**

Run: `gzip -dc tools/lexicon/msime-pinyin.full.db.gz > /tmp/quality_audit/full.db 2>/dev/null || (mkdir -p /tmp/quality_audit && gzip -dc tools/lexicon/msime-pinyin.full.db.gz > /tmp/quality_audit/full.db); python3 tools/audit_lexicon_quality.py --db /tmp/quality_audit/full.db --level1 tools/lexicon/level1_3500.tsv --md-out tools/lexicon/QUALITY_REPORT.md`
Expected: PASS；报告记录总词条 581,970、含繁体 5,427、繁简重复组 3,283、单字 27,308/20,901、单字 top8 含繁体 104 键、非一级 270 键、扩充区 23,036、weight=9 28,348 等基线。

- [ ] **Step 5: Commit**

```bash
git add tools/audit_lexicon_quality.py tools/test_audit_lexicon_quality.py tools/lexicon/QUALITY_REPORT.md
git commit -m "feat(lexicon): 新增词库质量审计工具与基线报告"
```

---

### Task 2: 1000 条真实质量评测集与质量评测器

**Files:**
- Create: `tools/lexicon/eval_seed_v1.tsv`
- Create: `tools/build_lexicon_quality_eval.py`
- Create: `eval/lexicon_quality_v1.tsv`
- Create: `tools/eval_lexicon_quality.py`
- Create: `tools/test_eval_lexicon_quality.py`

**Interfaces:**
- `eval/lexicon_quality_v1.tsv` 列：`input_key <TAB> expected <TAB> category <TAB> note`（`input_key` 为带单引号规范音节键，如 `hui'yi`；至少 1000 行 + 注释）。
- Produces:
  - `eval_lexicon_quality.load_eval(path) -> list[EvalCase]`，`EvalCase = namedtuple("EvalCase","input_key expected category note")`；
  - `eval_lexicon_quality.evaluate(db_path: str, cases: Sequence[EvalCase], level1_path: str) -> dict`，返回 `total`, `top1`, `top5`, `top8`, `noise_at_8_cases`, `noise_at_8_rate`, `trad_at_8`, `non_l1_single_at_8`；
  - `build_lexicon_quality_eval.build_cases(seed_path, benchmark_path, zipf_fn) -> list[EvalCase]`。

- [ ] **Step 1: 写失败测试**

```python
# tools/test_eval_lexicon_quality.py
import importlib.util, sqlite3, tempfile, os, unittest
from pathlib import Path

EVAL_SCRIPT = Path(__file__).with_name("eval_lexicon_quality.py")

def load_module():
    spec = importlib.util.spec_from_file_location("elq", EVAL_SCRIPT)
    mod = importlib.util.module_from_spec(spec); spec.loader.exec_module(mod); return mod

class EvalLexiconQualityTest(unittest.TestCase):
    def test_evaluate_top1_noise_and_traditional(self):
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "full.db"); con = sqlite3.connect(db)
            con.execute("CREATE TABLE tbl_2_h (key TEXT, jp TEXT, value TEXT, weight INTEGER)")
            con.executemany("INSERT INTO tbl_2_h VALUES (?,?,?,?)", [
                ("hui'yi", "hy", "会议", 500000),
                ("hui'yi", "hy", "回役", 300000),
                ("shi'jie", "sj", "世界", 500000),
                ("shi'jie", "sj", "十节课", 400000),
                ("shi'jie", "sj", "世界额", 300000),
                ("shi'jie", "sj", "世界额", 200000),
            ]); con.commit(); con.close()
            cases = [load_module().EvalCase("hui'yi", "会议", "daily", ""),
                     load_module().EvalCase("shi'jie", "世界", "daily", "")]
            r = load_module().evaluate(db, cases, "tools/lexicon/level1_3500.tsv")
            self.assertEqual((r["total"], r["top1"], r["top8"]), (2, 2, 2))
            self.assertEqual(r["noise_at_8_cases"], 1)  # shi'jie 的 top8 含重复“世界额/十节课”噪声

if __name__ == "__main__":
    unittest.main()
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `python3 -m unittest tools/test_eval_lexicon_quality.py -v`
Expected: FAIL（脚本不存在）。

- [ ] **Step 3: 创建种子与生成 1000 条评测集**

`tools/lexicon/eval_seed_v1.tsv` 至少 50 条手工场景，必须包含：
- 历史真实反馈：`hui'yi`→会议、`guo`→过、`shi'jie`→世界、`shi'jiee`→世界、`zhong'guo'guo`→中国、长句 `ni'h'b'j`→你好北京（category=protect）；
- 类别 `daily/office/name/polyphone/jianpin/typo/long/mix` 每类至少 4 条；
- 期望词包含 `会议/世界/中国/你好/深圳/大佬/烹饪`，并包含多音字 `重庆/银行/长城/音乐`。

`tools/build_lexicon_quality_eval.py`：
- 读取种子 TSV 原样保留（注释以 `#` 写入输出）；
- 从 `tools/lexicon/common_words_benchmark.tsv` 按文件顺序取高频 2–4 字纯汉字词，跳过种子已覆盖词与 deprecated/停用模式，使用 `pypinyin.lazy_pinyin(word, style=Style.NORMAL)` 生成带 `'` 的 key（音节数需等于字数），补足到 **1000 条**；
- 输出 `eval/lexicon_quality_v1.tsv`，保证确定性（同样输入两次生成字节一致）。

Run: `python3 tools/build_lexicon_quality_eval.py --seed tools/lexicon/eval_seed_v1.tsv --benchmark tools/lexicon/common_words_benchmark.tsv --out eval/lexicon_quality_v1.tsv && wc -l eval/lexicon_quality_v1.tsv`
Expected: 数据行 ≥1000（含注释行总行数 >1000）；输出稳定。

- [ ] **Step 4: 实现质量评测器**

`tools/eval_lexicon_quality.py` CLI：`--db <full.db> --eval eval/lexicon_quality_v1.tsv --level1 tools/lexicon/level1_3500.tsv --json-out <path>`。
- 对每个 `(input_key)` 查 `tbl_*(key=?)`，按 `weight DESC, value ASC` 排序；
- `top1/top5/top8` 命中期望；`noise_at_8` 定义为 top8 中出现任一：繁体字、CJK 扩充区字、重复的简化词形、或单字非一级字；
- 输出 JSON，退出码在 `top1` 低于 0.85 时非 0（仅作为基线工具，正式门禁在 Task 5 单独断言）。

- [ ] **Step 5: 跑测试与基线评测**

Run: `python3 -m unittest tools/test_eval_lexicon_quality.py -v && python3 tools/eval_lexicon_quality.py --db /tmp/quality_audit/full.db --eval eval/lexicon_quality_v1.tsv --level1 tools/lexicon/level1_3500.tsv --json-out /tmp/quality_audit/eval_before.json`
Expected: unittest PASS；生成基线评测 JSON，记录当前 Top1/Top5/Top8 与 noise@8。

- [ ] **Step 6: Commit**

```bash
git add tools/lexicon/eval_seed_v1.tsv tools/build_lexicon_quality_eval.py tools/eval_lexicon_quality.py tools/test_eval_lexicon_quality.py eval/lexicon_quality_v1.tsv
git commit -m "feat(lexicon): 建立 1000 条词库质量评测集与评测器"
```

---

### Task 3: 清洗库（规范化、一级单字表、停用词、源登记）

**Files:**
- Create: `tools/lexicon/sources/base-2.0.55.db.gz`（由当前 `tools/lexicon/msime-pinyin.full.db.gz` 复制）
- Create: `tools/lexicon/sources.lock.json`
- Create: `tools/lexicon/stoplist.tsv`
- Create: `tools/lexicon/syllables_413.txt`
- Create: `tools/lexicon_clean.py`
- Create: `tools/test_lexicon_clean.py`

**Interfaces:**
- 数据类：`Row = namedtuple("Row", "key jp value weight")`；`SourceRow = namedtuple("SourceRow", "word pinyin weight category source_id")`；`SourceLock = namedtuple("SourceLock", "base_db gz tsv_sources wordfreq_lang")`。
- Produces:
  - `load_source_lock(path: Path) -> SourceLock`；校验 base 文件存在且 sha256 与 lock 中一致；
  - `load_level1(path: Path) -> dict[str, tuple[str, ...]]`（`长` → `("chang","zhang")`；保持参考拼音顺序并去重）；
  - `load_stoplist(path: Path) -> tuple[re.Pattern[str], ...]`；
  - `is_stopped(word: str, rules: Sequence[re.Pattern[str]]) -> bool`；
  - `normalize_word(raw: str) -> str | None`（空/非纯汉字/含 CJK 扩充区/含间隔号 → None；OpenCC t2s 后返回简体串）；
  - `load_base_rows(path: Path) -> list[Row]` 与 `load_tsv_sources(lock: SourceLock) -> list[SourceRow]`；
  - `load_syllables(path: Path) -> frozenset[str]`。
- `tools/lexicon_clean.py` 不直接写 DB；只提供清洗与校验纯函数，Task 4 调用。

- [ ] **Step 1: 写失败测试**

```python
# tools/test_lexicon_clean.py（至少包含以下测试）
class LexiconCleanTest(unittest.TestCase):
    def test_level1_polyphone_and_line_format(self):
        mod = load_module()
        l1 = mod.load_level1(Path("tools/lexicon/level1_3500.tsv"))
        self.assertEqual(len(l1), 3500)
        self.assertEqual(l1["长"], ("chang", "zhang"))
        self.assertIn("xing", l1["行"])

    def test_normalize_drops_traditional_and_extension(self):
        mod = load_module()
        self.assertEqual(mod.normalize_word("会议"), "会议")
        self.assertIsNone(mod.normalize_word("會議"))  # t2s 后与原串不同：繁体条目丢弃
        self.assertIsNone(mod.normalize_word("鸡𭎂"))
        self.assertIsNone(mod.normalize_word("abc"))

    def test_stoplist_filters_quantity_fragments(self):
        mod = load_module()
        rules = mod.load_stoplist(Path("tools/lexicon/stoplist.tsv"))
        self.assertTrue(mod.is_stopped("万美金", rules))
        self.assertFalse(mod.is_stopped("会议", rules))

    def test_syllables_413_matches_ranker_table(self):
        mod = load_module()
        syl = mod.load_syllables(Path("tools/lexicon/syllables_413.txt"))
        self.assertEqual(len(syl), 413)
        ranker = Path("app/src/main/java/com/milanime/CandidateRanker.kt").read_text(encoding="utf-8")
        for s in syl:
            self.assertIn(s, ranker)

    def test_source_lock_hashes_and_tsv_preserves_project_words(self):
        mod = load_module()
        lock = mod.load_source_lock(Path("tools/lexicon/sources.lock.json"))
        rows = mod.load_tsv_sources(lock)
        words = {r.word for r in rows}
        self.assertTrue({"会议", "股票", "ETF", "其它"} <= words)
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `python3 -m unittest tools/test_lexicon_clean.py -v`
Expected: FAIL（模块/文件不存在）。

- [ ] **Step 3: 固定基线源、源清单与停用词**

- `cp tools/lexicon/msime-pinyin.full.db.gz tools/lexicon/sources/base-2.0.55.db.gz`；
- `tools/lexicon/sources.lock.json` 内容至少：
```json
{
  "version": 1,
  "base": {
    "path": "tools/lexicon/sources/base-2.0.55.db.gz",
    "sha256": "<实际 sha256>",
    "license": "MPL-2.0 / GPL-3.0 / CC-BY-SA-4.0（沿用项目既有词典来源）"
  },
  "tsv_sources": [
    {"id": "common", "path": "tools/lexicon/common_lexicon.tsv", "license": "project"},
    {"id": "finance", "path": "tools/lexicon/finance_stock_lexicon.tsv", "license": "project"},
    {"id": "supplement_v2", "path": "tools/lexicon/supplement_common_v2.tsv", "license": "project"}
  ],
  "wordfreq_lang": "zh"
}
```
- `tools/lexicon/syllables_413.txt` 从 `CandidateRanker.kt` 的 `SYLLABLES` 常量逐行导出（413 行）。
- `tools/lexicon/stoplist.tsv` 采用 `regex<TAB>reason`，以 `#` 注释；首批至少包含数量短语碎片（`^[一二三四五六七八九十百千万亿两]+(美元|美金|英镑|日元|港元|欧元|公里|公顷|平方米|立方米)$`、`^[一二三四五六七八九十百千万亿两]+(元|万|亿)$`）和单字重复（`^(.)\1+$`）。

- [ ] **Step 4: 实现 `tools/lexicon_clean.py`**

实现上述函数；`load_tsv_sources` 用项目 TSV 的列格式（词、拼音、权重、类别），跳过 `#` 与空行；拼音按 `scripts/merge-common-lexicon.py` 的 `strip_tone` 规则去声调、ü→v、空格或单引号统一为 `'`（如 `chang zhang` → `chang'zhang`）；若 TSV 词无法通过 `normalize_word`（如 `ETF` 非纯汉字）则保留一条 `normalize_word` 允许的豁免：**项目 TSV 中非纯汉字词条仅保留给 `msime-english.db` 的后续流程，不在拼音 `full.db` 中写入**；对纯汉字 `normalize_word` 为繁体的 TSV 词直接丢弃并在 stdout 打印数量。

- [ ] **Step 5: 运行测试确认 GREEN**

Run: `python3 -m unittest tools/test_lexicon_clean.py -v`
Expected: PASS（全部测试通过）。

- [ ] **Step 6: Commit**

```bash
git add tools/lexicon/sources/base-2.0.55.db.gz tools/lexicon/sources.lock.json tools/lexicon/stoplist.tsv tools/lexicon/syllables_413.txt tools/lexicon_clean.py tools/test_lexicon_clean.py
git commit -m "feat(lexicon): 建立词库清洗基础与可追溯源清单"
```

---

### Task 4: 权重校准、清洗构建器与 full.db 输出

**Files:**
- Create: `tools/build_clean_lexicon.py`
- Create: `tools/test_build_clean_lexicon.py`
- Modify: `scripts/rebuild-lexicon.sh`

**Interfaces:**
- Consumes：Task 3 的 `Row`, `SourceRow`, `SourceLock`, `load_source_lock`, `load_level1`, `load_stoplist`, `is_stopped`, `normalize_word`, `load_base_rows`, `load_tsv_sources`, `load_syllables`。
- Produces:
  - `calibrate_weight(word: str, zipf: float, project_weight: int, length: int) -> int`（返回 0 表示丢弃）；
  - `pinyin_key_for(word: str, base_key: str | None, project_pinyin: str | None, overrides: Mapping[str,str]) -> str | None`；
  - `build_clean_rows(lock: SourceLock, level1_path: Path, stoplist_path: Path, syllables_path: Path, overrides_path: Path, zipf_fn=zipf_frequency) -> list[Row]`；
  - `write_full_db(rows: Sequence[Row], quick_parases: Sequence[tuple[str,str,int]], out_path: Path, data_revision: str) -> None`；
  - CLI：`python3 tools/build_clean_lexicon.py --lock tools/lexicon/sources.lock.json --level1 tools/lexicon/level1_3500.tsv --stoplist tools/lexicon/stoplist.tsv --syllables tools/lexicon/syllables_413.txt --overrides tools/lexicon/polyphone_overrides.tsv --out-db <path> --revision 2.0.56`。

权重规则（固定，不允许实现时另择）：
- 单字：只保留 `load_level1` 中的字和读音；`base = 500_000 + int(max(zipf,0)*500_000)`；首个读音权重 `base`，后续读音 `max(100_000, int(base*0.8))`；`jp` 为首字母。
- 多字项目/可信核心：`project_weight > 0` 或 `zipf >= 3.0` → `max(200_000, 100_000 + int(max(zipf*300_000, project_weight*5)))`，上限 `9_000_000`。
- 多字扩展：`zipf >= 1.0` 或基础源 `weight >= 5000` → `max(1_000, min(50_000, 1_000 + int(max(zipf,0)*10_000)))`。
- 其他低质/无来源词：返回 0 丢弃；`len(word) > 8` 仅保留项目 TSV 词。
- 多字拼音：项目 TSV 用其提供拼音（必须音节数=字数且全在 `syllables_413.txt`）；基础库用原 `key`，必须通过 `pypinyin.lazy_pinyin(word, style=Style.NORMAL)` 对照或命中 `polyphone_overrides.tsv`（两列：词<TAB>带 ' 拼音）；否则丢弃该行。

- [ ] **Step 1: 写失败测试**

```python
# tools/test_build_clean_lexicon.py 至少覆盖
class BuildCleanLexiconTest(unittest.TestCase):
    def test_calibrate_weight_bands_and_drop(self):
        mod = load_module()
        self.assertGreaterEqual(mod.calibrate_weight("会议", 5.5, 0, 2), 200_000)
        self.assertGreater(mod.calibrate_weight("会议", 5.5, 0, 2),
                           mod.calibrate_weight("罕词", 1.5, 0, 2))
        self.assertEqual(mod.calibrate_weight("垃圾", 0.2, 0, 2), 0)

    def test_build_drops_trad_extension_and_keeps_project_words(self):
        # 构造含 愛/會議/鸡𭎂/会议/大佬/万美金的临时 base sqlite 与 tsv，
        # 断言输出无繁体/扩充区，包含 会议、大佬，且项目词权重 > 扩展词。
        ...

    def test_single_chars_only_level1_and_polyphone(self):
        # 临时 base 含 长/chang、长/zhang、長/chang、嵾/cen、给/gei、給/gei
        # 输出：无 長/嵾/給；长有两读音权重；给存在。
        ...

    def test_refuses_base_equals_out(self):
        # build_clean_lexicon CLI 若 --out-db 指向 lock.base 路径，抛 SystemExit/ValueError
        ...

    def test_write_full_db_schema_and_quick_parases(self):
        # 写出后用 sqlite3 检查 tbl_1_* / tbl_2_*、metadata(data_revision=2.0.56)、quick_parases 保留
        ...
```

- [ ] **Step 2: 运行测试确认 RED**

Run: `python3 -m unittest tools/test_build_clean_lexicon.py -v`
Expected: FAIL（builder 未实现）。

- [ ] **Step 3: 实现 `tools/build_clean_lexicon.py`**

实现上述接口与固定权重规则：
- 读 `load_base_rows(base)` + `load_tsv_sources(lock)`，按 `(normalized_word, pinyin)` 合并；基础源先进入，项目 TSV 覆盖同词条权重；
- 建立 `word -> pinyin` 规范键；`jp` 由各音节首字母拼接；
- 用 `zipf_frequency(word, "zh")` 计算 `zipf`；`wordfreq` 异常时失败并打印缺依赖提示（不要静默 0）；
- 输出表名 `tbl_{len}_{first}`（`>7` 用 `tbl_others_{first}`）；DDL 与索引与现有 full.db 一致；
- 复制 base 的 `quick_parases` 与表结构，写 `metadata`：`data_revision=<revision>`、`format_version=1`；
- 输出前 `VACUUM` + `ANALYZE` + `PRAGMA integrity_check`；若 `out_path.resolve() == lock.base.resolve()` 直接退出码 2 并打印错误，绝不原地覆盖基线；
- 创建空 `tools/lexicon/polyphone_overrides.tsv`（仅注释行）。

- [ ] **Step 4: 修改 `scripts/rebuild-lexicon.sh` 接入清洗构建器**

脚本流程改为：
1. `python3 tools/build_clean_lexicon.py --lock ... --out-db "$TMP/full.db" --revision 2.0.56`
2. `gzip -9 -n -c "$FULL" > "$SRC_GZ.tmp"; mv ...`
3. 保留 `build_pinyin_index.py` / `build_runtime_shell_db.py` / `build_nextword_index.py` 调用；不再调用 `merge-common-lexicon.py`（项目 TSV 已由 builder 合并）；保留英文库 `msime-english.db` 不变。
4. 确保 `set -euo pipefail` 与临时目录清理不变。

- [ ] **Step 5: 跑测试与一次 dry-run 重建**

Run: `python3 -m unittest tools/test_lexicon_clean.py tools/test_build_clean_lexicon.py -v`
Expected: PASS。

Run: `python3 tools/build_clean_lexicon.py --lock tools/lexicon/sources.lock.json --level1 tools/lexicon/level1_3500.tsv --stoplist tools/lexicon/stoplist.tsv --syllables tools/lexicon/syllables_413.txt --overrides tools/lexicon/polyphone_overrides.tsv --out-db /tmp/quality_audit/clean.db --revision 2.0.56 && python3 tools/audit_lexicon_quality.py --db /tmp/quality_audit/clean.db --level1 tools/lexicon/level1_3500.tsv`
Expected: 生成 clean.db；审计指标：含繁体 0、繁简重复组 0、单字条目约 3500–4200、单字 top8 含繁体 0、含非一级字 270 键降为 0（或仅一级字不足 8 个的尾部扩展）、扩充区 0；总词条显著少于 581,970。

- [ ] **Step 6: Commit**

```bash
git add tools/build_clean_lexicon.py tools/test_build_clean_lexicon.py tools/lexicon/polyphone_overrides.tsv scripts/rebuild-lexicon.sh
git commit -m "feat(lexicon): 按词频校准并构建干净词库"
```

---

### Task 5: 重建资产、质量门禁与报告

**Files:**
- Modify: `tools/lexicon/msime-pinyin.full.db.gz`
- Modify: `app/src/main/assets/dict/msime-pinyin.idx`
- Modify: `app/src/main/assets/dict/msime-pinyin.db`
- Modify: `app/src/main/assets/dict/msime-nextword.bin`
- Modify: `tools/lexicon/nextword_collocations.tsv`（如需要补常用前词）
- Modify: `tools/lexicon/QUALITY_REPORT.md`
- Modify: `tools/lexicon/COVERAGE_REPORT.md`
- Modify: `tools/lexicon/SOURCES.md`
- Test: `tools/test_quality_gates.py`（新增，执行门禁断言）

**Interfaces:**
- Consumes Task 4 的 builder 与 Task 1/2 的审计/评测器。
- Produces：干净运行时资产、`QUALITY_REPORT.md` 前后对比、质量门禁测试。

- [ ] **Step 1: 写质量门禁测试（RED）**

```python
# tools/test_quality_gates.py
class QualityGatesTest(unittest.TestCase):
    def test_clean_runtime_db_has_no_traditional_or_duplicates(self):
        # 解压 tools/lexicon/msime-pinyin.full.db.gz 到临时文件，
        # assert contains_traditional == 0, trad_simp_duplicate_groups == 0,
        # non_basic_han_entries == 0, single_outside_level1 == 0
        ...
    def test_quality_eval_meets_floor(self):
        # 用 clean db 跑 tools/eval_lexicon_quality.py 结果：
        # top1 >= 0.95, top8 >= 0.995, noise_at_8_rate < 0.02
        ...
    def test_meeting_nextword_contains_expected_and_no_single_char_fragments(self):
        # 解析 msime-nextword.bin（复用 build_nextword_index.lookup 或本地读取）：
        # 会议 top8 含{"纪要","记录","要求","召开","讨论","议程"}中至少4个，且所有 next len>=2
        ...
```

- [ ] **Step 2: 运行确认 RED**

Run: `python3 -m unittest tools/test_quality_gates.py -v`
Expected: FAIL（当前旧资产含繁体/噪声）。

- [ ] **Step 3: 执行真实重建并验证幂等**

Run: `bash scripts/rebuild-lexicon.sh`（一次，约 2–4 分钟）
Run: `sha256sum tools/lexicon/msime-pinyin.full.db.gz app/src/main/assets/dict/msime-pinyin.idx app/src/main/assets/dict/msime-pinyin.db app/src/main/assets/dict/msime-nextword.bin > /tmp/quality_audit/rebuild1.sha`
Run: `bash scripts/rebuild-lexicon.sh`
Run: `sha256sum -c /tmp/quality_audit/rebuild1.sha`
Expected: 两次产物哈希全部 OK；如有质量门禁未过（例如 `会议` 联想掉出），只允许补 `nextword_collocations.tsv` 或停用词/权重规则，不得重新引入繁体或片段。

- [ ] **Step 4: 更新报告并保存门禁证据**

Run: `gzip -dc tools/lexicon/msime-pinyin.full.db.gz > /tmp/quality_audit/clean.db && python3 tools/audit_lexicon_quality.py --db /tmp/quality_audit/clean.db --level1 tools/lexicon/level1_3500.tsv --md-out tools/lexicon/QUALITY_REPORT.md`
Run: `python3 tools/eval_lexicon_quality.py --db /tmp/quality_audit/clean.db --eval eval/lexicon_quality_v1.tsv --level1 tools/lexicon/level1_3500.tsv --json-out /tmp/quality_audit/eval_after.json`
Run: `python3 -m unittest tools/test_quality_gates.py tools/test_audit_lexicon_quality.py tools/test_eval_lexicon_quality.py tools/test_lexicon_clean.py tools/test_build_clean_lexicon.py -v`
Expected: 全部 PASS；`QUALITY_REPORT.md` 写入前后对照表与剩余缺口；`COVERAGE_REPORT.md` 更新本轮结果，`SOURCES.md` 登记 `sources.lock.json` 与基线源。

- [ ] **Step 5: Commit 词库与报告**

```bash
git add tools/lexicon/msime-pinyin.full.db.gz app/src/main/assets/dict/msime-pinyin.idx app/src/main/assets/dict/msime-pinyin.db app/src/main/assets/dict/msime-nextword.bin tools/lexicon/nextword_collocations.tsv tools/lexicon/QUALITY_REPORT.md tools/lexicon/COVERAGE_REPORT.md tools/lexicon/SOURCES.md tools/test_quality_gates.py
git commit -m "feat(lexicon): 清洗并重建拼音词库与下一词索引"
```

---

### Task 6: 版本同步、全量回归、Release APK 与发布

**Files:**
- Modify: `app/src/main/java/com/milanime/DictInstaller.kt`（`DATA_VERSION="2.0.56"`，`PINYIN_INDEX_BYTES` 填入实际字节，注释同步）
- Modify: `rust/src/engine.rs`（`DICT_CONTENT_ID="dict-v2_0_56"`）
- Modify: `app/build.gradle.kts`（`versionCode=180`, `versionName="0.9.139"`）
- Modify: `app/src/test/java/com/milanime/EngineOrderingTest.kt`（如资产指纹回归需更新）
- Modify: `README.md`（追加 v0.9.139 版本说明）
- Create: `/home/user/Doubao/chats/38460722808620290/milanime-v0.9.139.apk`（由 `app/build/outputs/apk/release/app-release.apk` 复制）

**Interfaces:**
- Consumes Task 5 的最终 `msime-pinyin.idx` 字节数与资产。
- Produces：v0.9.139 Release APK、GitHub Release 资产。

- [ ] **Step 1: 写/更新版本同步失败测试（RED）**

在 `EngineOrderingTest.kt` 增加断言（或新增 `LexiconVersionTest.kt`）：`DictInstaller.kt` 含 `DATA_VERSION = "2.0.56"`、`PINYIN_INDEX_BYTES = <stat 得到的实际字节>L`、`RUNTIME_FILES` 含 `msime-nextword.bin`；`rust/src/engine.rs` 含 `dict-v2_0_56`；`app/build.gradle.kts` 含 `versionCode = 180` 与 `versionName = "0.9.139"`。
Run 该单测 Expected: FAIL（尚未更新）。

- [ ] **Step 2: 同步版本并跑全量测试**

```bash
STAT=$(stat -c %s app/src/main/assets/dict/msime-pinyin.idx)
# 编辑 DictInstaller.kt：DATA_VERSION 2.0.56，PINYIN_INDEX_BYTES=${STAT}L
# 编辑 rust/src/engine.rs：DICT_CONTENT_ID "dict-v2_0_56"
# 编辑 app/build.gradle.kts：versionCode 180 / versionName 0.9.139
```
Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true cargo test --manifest-path rust/Cargo.toml --offline > /tmp/rust_full_139.log 2>&1 && grep -E "^test result|Running" /tmp/rust_full_139.log | tail -30`
Expected: 全部 18+ 测试目标 PASS。

Run: `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle ./gradlew :app:testDebugUnitTest --console=plain > /tmp/android_full_139.log 2>&1 && tail -8 /tmp/android_full_139.log`
Expected: `BUILD SUCCESSFUL`，全部单测通过（含新增版本断言）。

- [ ] **Step 3: 跑评测、隐私、性能与 Release 构建**

Run: `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle bash scripts/run-eval.sh > /tmp/run_eval_139.log 2>&1 && grep -E "^OVERALL|latency" eval/eval_report_zh.txt eval/eval_report_zh_product.txt`
Expected: Top1/Top5 不低于 v0.9.138 baseline，且 `eval_lexicon_quality` 门禁通过。

Run: `PATH="/home/user/.cargo/bin:$PATH" CARGO_NET_OFFLINE=true bash scripts/bench-host.sh`
Expected: host p99 ≤5ms（记录实际值）。

Run: 交叉编译 Rust 引擎（如 cargo 锁冲突使用临时 target）：
`PATH="/home/user/.cargo/bin:$PATH" ANDROID_HOME=/home/user/.andtools/sdk ANDROID_NDK_HOME="$(ls -d /home/user/.andtools/sdk/ndk/* | sort -V | tail -1)" CARGO_NET_OFFLINE=true CARGO_TARGET_DIR=/tmp/milanime-rust-target bash scripts/build-rust.sh`
Run: `JAVA_HOME=/home/user/.andtools/jdk-17.0.21.1+2 ANDROID_HOME=/home/user/.andtools/sdk GRADLE_USER_HOME=/home/user/.gradle ./gradlew :app:assembleRelease --console=plain`
Run: `PATH="/home/user/.andtools/sdk/build-tools/36.0.0:$PATH" bash scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk && bash scripts/check-release-signing.sh`
Expected: 隐私体检全 OK；签名证书与 v0.9.138 一致；APK 内 `assets/dict/msime-pinyin.idx` 大小等于 `PINYIN_INDEX_BYTES`；APK 大小 ≤39,583,408 B（v0.9.138 + 2.5MB，目标 ≤37,083,408 B）。

- [ ] **Step 4: 更新 README 并 Commit**

README 追加 v0.9.139 bullet，记录清理/权重策略、前后审计数字、评测/性能/隐私结果、APK 大小与 SHA-256。
Run: `git add app/src/main/java/com/milanime/DictInstaller.kt rust/src/engine.rs app/build.gradle.kts app/src/test/java/com/milanime/EngineOrderingTest.kt app/src/main/jniLibs/arm64-v8a/libmilanime.so README.md && git commit -m "chore(release): 发布词库质量重建 v0.9.139"`
Expected: commit 成功；工作树只剩既有 3 个 eval 脏文件。

- [ ] **Step 5: 复制 APK、推送并发布 GitHub Release**

- 复制 `app/build/outputs/apk/release/app-release.apk` 到 `/home/user/Doubao/chats/38460722808620290/milanime-v0.9.139.apk`，记录 `sha256sum`；
- 按既有发布流程（VM 生成 git bundle，OI 环境 `gh` 已登录账号 `iloat20`）推送 main 并创建 Release：
  `gh release create v0.9.139 <apk>#milanime-v0.9.139.apk --repo iloat20/milanime --title "v0.9.139" --notes-file <notes>`
- 用 `gh api repos/iloat20/milanime/releases/tags/v0.9.139 --jq '.assets[] | [.name,.state,.size] | @tsv'` 确认资产 `uploaded` 且大小一致；
- 最终通过 `present_files` 交付一次 APK，并报告大小、SHA-256、版本与 Release 链接。
- 不构建/交付 debug APK。

---

## Self-Review

- **Spec coverage:** 审计（Task 1）、真实评测集与评测器（Task 2）、源清单（基线库 + 3 个活跃项目 TSV）/繁简清洗/一级字表/停用词/读音表（Task 3）、权重校准/核心扩展分层/拼音校验/构建器（Task 4）、资产重建/幂等/门禁/报告（Task 5）、版本同步/全量回归/Release APK/GitHub Release（Task 6），覆盖 spec 第 4.1–4.9 与第 5 节全部条目。
- **Step scan:** 每个任务均有 RED→GREEN 测试、明确命令、明确产出与 commit；未留 TBD/“适当处理”。
- **Type consistency:** Task 3 定义的 `Row/SourceRow/SourceLock` 与函数名在 Task 4/5 原样使用；Task 1/2 的审计/评测函数名与 CLI 参数在 Task 5 门禁测试中原样引用。
- **Review Focus:** 5 条均已绑定测试：自吞（Task 4 `test_refuses_base_equals_out`）、项目词误删（Task 3 `test_source_lock_hashes_and_tsv_preserves_project_words` + Task 4 test）、繁体漏回（Task 1/5）、指纹脱节（Task 6 Step 1 版本单测）、NWX1 搭配不足（Task 5 `test_meeting_nextword_contains_expected_and_no_single_char_fragments`）。
- **Proportion:** 计划按任务/接口/关键断言组织，未抄写完整实现代码；长度约为 spec 的 1.5 倍，符合执行需要。