//! The pinyin tables `tbl_<n>_<initial>` (quanpin.md §9). A missing file or a missing table is an empty answer, never an error: `i`, `u` and `v` name tables that do not exist, and the reference treated a failed prepare as no rows.

use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::sync::OnceLock;
use std::sync::Mutex;
use std::path::Path;
use std::time::Duration;

use rusqlite::{params_from_iter, Connection, OpenFlags, Row};

use super::qj_index::SyllablePattern;
use super::{column_i64, column_text, sql_limit, DictRow};
use super::nextword::{suffix_allowed, NextWordIndex};
use super::PinyinIndex;
use crate::error::{EngineError, Result};
use crate::format::{
    build_table_name, quanpin_table, MAXIMUM_NUMBERED_SYLLABLES, SHIPPED_INITIALS,
};
use crate::pinyin::jianpin::{
    build_key_like_pattern, build_mixed_jianpin_scan_limit, can_match_exact_key,
    extract_initial_token, is_pure_jianpin, key_prefix_upper_bound, matches_mixed_segments,
    needs_mixed_jianpin_query, QuerySource, JIANPIN_SCAN_HARD_CAP,
};
#[cfg(test)]
use crate::pinyin::segment::split_segments;
use crate::pinyin::segment::{join_segments, segments_to_jianpin};
use crate::pinyin::syllables::{
    canonical_lattice_syllable, has_only_complete_pinyin_segments, intact_pinyin_list,
    intact_pinyin_set, is_intact, is_prefix, prefix_pinyin_set,
    syllable_matches_incomplete_prefix, syllable_matches_vowel_elision,
};

mod nine_key_completions;
mod shuangpin_lattice;

pub const BUSY_TIMEOUT: Duration = Duration::from_millis(250);
/// 整串输入已完全消费且精确同音词不足一页时，补充末音节前缀扩展的同音节词（da'yu → da'yue/da'yuan），上限 96 行。
const SPARSE_EXACT_PREFIX_SIBLING_LIMIT: usize = 96;
/// Weight of a word the user or learning inserts (QD:1243).
pub const INSERTED_WEIGHT: i64 = 10_000;

/// The reference kept every prepared statement for the life of the connection (QQ:572-590). A session touches a few dozen tables with five statement shapes each plus one batch shape per key count, so the rusqlite default of 16 would re-prepare on nearly every keystroke.
const STATEMENT_CACHE_CAPACITY: usize = 512;
/// 词库连接的内存映射上限，见 `open_connection`。主词库约 74 MB，留出学习写入增长的余量。
const DICTIONARY_MMAP_SIZE: i64 = 128 * 1024 * 1024;

// 错误纠正一次最多提交 96 个键；短批次用线性扫描可以省掉临时哈希表分配。
const SMALL_QUERY_KEY_BATCH: usize = 64;

// 普通九宫格简拼最多取 64 行，小页先放栈上，较大扫描继续使用原堆页预算。
const INLINE_JIANPIN_ROWS: usize = 64;

/// The C++ returned an error code without text for these writes (QD:1502-1536); callers map the failure to their own diagnostic.
const DICTIONARY_CLOSED: &str = "Pinyin dictionary is not open";
const INVALID_DICTIONARY_KEY: &str = "Invalid pinyin dictionary key";

/// 联想续词 LRU 缓存：词库更新时清空，避免每次上屏重复多条 SQLite 查询。
struct NextWordCache {
    map: HashMap<(String, String, usize), Vec<DictRow>>,
    order: VecDeque<(String, String, usize)>,
}

impl NextWordCache {
    const CAPACITY: usize = 64;

    fn new() -> Self {
        Self { map: HashMap::new(), order: VecDeque::new() }
    }

    fn get(&mut self, key: &(String, String, usize)) -> Option<Vec<DictRow>> {
        let value = self.map.get(key)?.clone();
        if let Some(pos) = self.order.iter().position(|k| k == key) {
            if let Some(k) = self.order.remove(pos) {
                self.order.push_back(k);
            }
        }
        Some(value)
    }

    fn put(&mut self, key: (String, String, usize), value: Vec<DictRow>) {
        if let Some(pos) = self.order.iter().position(|k| k == &key) {
            self.order.remove(pos);
        }
        self.order.push_back(key.clone());
        self.map.insert(key, value);
        while self.map.len() > Self::CAPACITY {
            if let Some(old) = self.order.pop_front() {
                self.map.remove(&old);
            } else {
                break;
            }
        }
    }

    fn clear(&mut self) {
        self.map.clear();
        self.order.clear();
    }
}

pub struct PinyinDatabase {
    connection: Option<Connection>,
    data_version: Option<i64>,
    /// 只读前缀索引；`None` 表示回退既有 SQLite 查询路径。
    index: Option<PinyinIndex>,
    /// 完整下一词搭配索引；缺失时回退词典续词并按残片规则过滤。
    next_word_index: Option<NextWordIndex>,
    /// 上屏联想续词缓存（word+pinyin+limit -> rows），LRU 上限 64 条。
    next_word_cache: Mutex<NextWordCache>,
}

impl PinyinDatabase {
    /// READWRITE without CREATE, busy timeout 250 ms (QD:239-246). A missing file leaves the database closed and every query empty.
    pub fn open(path: &Path) -> Self {
        let index = PinyinIndex::load(path);
        let next_word_index = NextWordIndex::load(&path.with_file_name(crate::assets::NEXT_WORD_INDEX));
        let mut database = Self {
            connection: open_connection(path),
            data_version: None,
            index,
            next_word_index,
            next_word_cache: Mutex::new(NextWordCache::new()),
        };
        // The reference constructor records the version, so the first poll after opening already compares (QD:268).
        database.database_changed();
        database
    }

    fn index(&self) -> Option<&PinyinIndex> {
        self.index.as_ref()
    }

    pub fn is_open(&self) -> bool {
        self.connection.is_some()
    }

    /// 这个词库的粗俗词表：带 `sentence_excluded` 表时用它，否则（没打开、旧词库没有这张表、表读不出来）用编进引擎的表，见 `lattice::offensive`。
    pub(crate) fn offensive_words(&self) -> crate::lattice::offensive::OffensiveWords {
        self.connection
            .as_ref()
            .map(crate::lattice::offensive::OffensiveWords::from_database)
            .unwrap_or_default()
    }

    /// Whether `PRAGMA data_version` moved since the last call, meaning another connection wrote the file and cached answers are stale (QD:1409-1432). The first call records the version and answers false.
    pub fn database_changed(&mut self) -> bool {
        let Some(connection) = &self.connection else {
            return false;
        };
        // A failed pragma leaves the recorded version alone and reports no change (QD:1415-1425).
        let Ok(mut statement) = connection.prepare_cached("PRAGMA data_version") else {
            return false;
        };
        let Ok(current) = statement.query_row((), |row| row.get::<_, i64>(0)) else {
            return false;
        };
        let changed = self
            .data_version
            .is_some_and(|recorded| recorded != current);
        self.data_version = Some(current);
        if changed {
            if let Ok(mut cache) = self.next_word_cache.lock() {
                cache.clear();
            }
        }
        changed
    }

    /// 开一个读事务，直到 `end_read` 为止的查询共用一把共享锁和同一份快照。自动提交模式下每条语句都要自己加锁、检查热日志、解锁（`stat`/`fcntl`/`pread`），九键一次刷新几百条语句，这部分开销在手机上和查询本身相当。上次的事务没收尾（中途出错）就先结束它。
    pub fn begin_read(&self) {
        let Some(connection) = &self.connection else {
            return;
        };
        if !connection.is_autocommit() {
            // 失败时下面的 `BEGIN` 也会失败，查询照常按自动提交执行。
            let _ = connection.execute_batch("COMMIT");
        }
        let _ = connection.execute_batch("BEGIN");
    }

    /// 结束 `begin_read` 开的读事务；只读事务提交不写任何东西。
    pub fn end_read(&self) {
        let Some(connection) = &self.connection else {
            return;
        };
        if !connection.is_autocommit() {
            let _ = connection.execute_batch("COMMIT");
        }
    }

    /// 当前的 `PRAGMA data_version`，不改 `database_changed` 记下的值；词典没打开或读取失败时为 `None`。
    pub fn data_version(&self) -> Option<i64> {
        let connection = self.connection.as_ref()?;
        let mut statement = connection.prepare_cached("PRAGMA data_version").ok()?;
        statement.query_row((), |row| row.get::<_, i64>(0)).ok()
    }

    /// 整串输入已完全消费且精确同音词不足一页时，返回末音节前缀扩展的同音节词（如 da'yu → da'yue/da'yuan/da'yun），
    /// 用于补足二字节词候选；只走 `.qj` 索引、按同音节数限制，且排除精确键自身的行。
    pub fn query_prefix_sibling_rows(&self, segments: &[String]) -> Vec<DictRow> {
        if self.connection.is_none()
            || segments.len() < 2
            || !has_only_complete_pinyin_segments(segments)
        {
            return Vec::new();
        }
        if self.index().is_none() {
            return Vec::new();
        }
        let pattern = build_key_like_pattern(segments);
        let prefix = &pattern[..pattern.len().saturating_sub(1)];
        let exact_key = join_segments(segments);
        // 统一走 SyllablePattern 模式接口（同音节数 + 排除精确键）。
        self.query_syllable_pattern(&SyllablePattern::sibling_extension(
            prefix,
            segments.len(),
            exact_key,
            SPARSE_EXACT_PREFIX_SIBLING_LIMIT,
        ))
    }

    /// 多音节输入里各段都是合法音节前缀、但至少有一段没打完韵母（zhon'gu → zhong'guo）：
    /// 每段展开为以该段开头的完整音节，枚举少量组合后按完整键精确查库。仅在组合数 ≤64 时启用，
    /// 避免单字母简拼段触发组合爆炸。返回行保留完整 canonical key，由调用方按词频并入。
    /// 漏元音整词恢复：把无撇号的键入串切成 1~4 段，每段可以是完整音节/前缀补全，
    /// 也可以是漏 1~2 个元音的子序列（zhng→zhong/zhang、hi→hai）。末段允许单字母声母补全
    /// （zhngg→zhong'guo）。只查精确整词行，返回按词频排序的候选，组合上限 128。
    pub fn query_vowel_elided_path_exact_rows(&self, raw: &str, limit: usize) -> Vec<DictRow> {
        if self.connection.is_none()
            || limit == 0
            || raw.len() < 3
            || raw.len() > 12
            || !raw.bytes().all(|b| b.is_ascii_lowercase())
        {
            return Vec::new();
        }
        let syllables = intact_pinyin_list();
        let bytes = raw.as_bytes();
        let mut paths: Vec<Vec<String>> = Vec::new();
        let mut stack: Vec<&'static str> = Vec::new();
        let mut visited = 0usize;
        #[allow(clippy::too_many_arguments)]
        fn walk(
            raw: &str,
            bytes: &[u8],
            pos: usize,
            syllables: &'static [&'static str],
            stack: &mut Vec<&'static str>,
            used_elision: bool,
            paths: &mut Vec<Vec<String>>,
            visited: &mut usize,
        ) {
            if paths.len() >= 128 || *visited >= 4096 {
                return;
            }
            *visited += 1;
            let remaining = bytes.len() - pos;
            if remaining == 0 {
                if used_elision && !stack.is_empty() && stack.len() <= 4 {
                    let path: Vec<String> = stack.iter().map(|s| (*s).to_owned()).collect();
                    if !paths.contains(&path) {
                        paths.push(path);
                    }
                }
                return;
            }
            if stack.len() >= 4 {
                return;
            }
            let max_k = remaining.min(6);
            for k in (1..=max_k).rev() {
                // 单字母只允许作为最后一段声母（zhngg 的 g），避免把任意首字母拆成多段。
                if k == 1 && !(k == remaining && !stack.is_empty()) {
                    continue;
                }
                let next_remaining = remaining - k;
                let used_after = stack.len() + 1;
                if next_remaining > 0
                    && (used_after >= 4 || next_remaining > 6 * (4 - used_after))
                {
                    continue;
                }
                let chunk = &raw[pos..pos + k];
                let matches: &[(&'static str, bool)] = PinyinDatabase::vowel_elision_matches(chunk);
                for &(syllable, elided) in matches {
                    stack.push(syllable);
                    walk(
                        raw,
                        bytes,
                        pos + k,
                        syllables,
                        stack,
                        used_elision || elided,
                        paths,
                        visited,
                    );
                    stack.pop();
                    if paths.len() >= 128 || *visited >= 4096 {
                        return;
                    }
                }
            }
        }
        walk(
            raw,
            bytes,
            0,
            syllables,
            &mut stack,
            false,
            &mut paths,
            &mut visited,
        );
        if paths.is_empty() {
            return Vec::new();
        }
        self.query_exact_segmentations_keyed_flat(&paths, limit)
    }

    
/// 每个可能的前缀/漏元音 chunk 到匹配音节列表的静态表（音节顺序保持 intact_pinyin_list 顺序）。
/// 漏元音路径搜索每次按键最多访问数千个节点，旧实现每个节点都线性扫描全部 400 个音节；
/// 查表把单节点成本降到一次哈希查找。生成结果与原 `starts_with || syllable_matches_vowel_elision` 完全一致。
fn vowel_elision_match_table() -> &'static HashMap<String, Vec<(&'static str, bool)>> {
    static TABLE: OnceLock<HashMap<String, Vec<(&'static str, bool)>>> = OnceLock::new();
    TABLE.get_or_init(|| {
        let syllables = intact_pinyin_list();
        let mut table: HashMap<String, Vec<(&'static str, bool)>> = HashMap::new();
        for &syllable in syllables {
            let bytes = syllable.as_bytes();
            for k in 1..=bytes.len().min(6) {
                let chunk = &syllable[..k];
                let bucket = table.entry(chunk.to_owned()).or_default();
                if !bucket.iter().any(|(s, elided)| *s == syllable && !*elided) {
                    bucket.push((syllable, false));
                }
            }
            // 去掉 1~2 个元音得到漏元音写法；完整音节本身不走漏元音分支。
            let vowel_positions: Vec<usize> = syllable
                .bytes()
                .enumerate()
                .filter_map(|(i, b)| matches!(b, b'a' | b'e' | b'i' | b'o' | b'u' | b'v').then_some(i))
                .collect();
            for a in 0..vowel_positions.len() {
                let mut removed = vec![vowel_positions[a]];
                let mut variants = vec![removed.clone()];
                for b in (a + 1)..vowel_positions.len() {
                    removed.push(vowel_positions[b]);
                    variants.push(removed.clone());
                    removed.pop();
                }
                for remove in variants {
                    if syllable.len() <= remove.len() {
                        continue;
                    }
                    let mut chunk = String::with_capacity(syllable.len() - remove.len());
                    for (i, ch) in syllable.chars().enumerate() {
                        if !remove.contains(&i) {
                            chunk.push(ch);
                        }
                    }
                    if chunk.len() < 2 || chunk.len() > 6 || is_intact(&chunk) {
                        continue;
                    }
                    let bucket = table.entry(chunk).or_default();
                    if !bucket.iter().any(|(s, _)| *s == syllable) {
                        bucket.push((syllable, true));
                    }
                }
            }
        }
        // 每个桶内按原始音节顺序排序，保证路径枚举顺序与旧线性过滤一致。
        let order: HashMap<&'static str, usize> = syllables
            .iter()
            .enumerate()
            .map(|(i, &s)| (s, i))
            .collect();
        for bucket in table.values_mut() {
            bucket.sort_by_key(|(s, _)| order.get(s).copied().unwrap_or(usize::MAX));
        }
        table
    })
}

fn vowel_elision_matches(chunk: &str) -> &'static [(&'static str, bool)] {
    Self::vowel_elision_match_table()
        .get(chunk)
        .map(Vec::as_slice)
        .unwrap_or(&[])
}

/// 物理单键误触救援：对每个「与原文只差一个 QWERTY 相邻键」的候选串，枚举完整音节切分
    /// （2~4 段、每段为完整音节）并一次批量精确查整词。只用于原文不是合法完整拼音的输入；
    /// 路径上限 256，不递归进入模糊音/整句/联想。
    pub fn query_complete_pinyin_variants_exact_rows(
        &self,
        variants: &[String],
        limit: usize,
    ) -> Vec<DictRow> {
        if self.connection.is_none() || limit == 0 || variants.is_empty() {
            return Vec::new();
        }
        fn walk(
            raw: &str,
            pos: usize,
            stack: &mut Vec<String>,
            paths: &mut Vec<Vec<String>>,
            seen: &mut HashSet<String>,
        ) {
            if paths.len() >= 256 {
                return;
            }
            if pos == raw.len() {
                if stack.len() >= 2 && stack.len() <= 4 {
                    let key = stack.join("'");
                    if seen.insert(key) {
                        paths.push(stack.clone());
                    }
                }
                return;
            }
            if stack.len() >= 4 {
                return;
            }
            let remaining = raw.len() - pos;
            for k in (1..=remaining.min(6)).rev() {
                let piece = &raw[pos..pos + k];
                if is_intact(piece) {
                    stack.push(piece.to_owned());
                    walk(raw, pos + k, stack, paths, seen);
                    stack.pop();
                    if paths.len() >= 256 {
                        return;
                    }
                }
            }
        }
        let mut paths = Vec::new();
        let mut seen = HashSet::new();
        for variant in variants {
            if variant.len() < 4
                || variant.len() > 12
                || !variant.bytes().all(|b| b.is_ascii_lowercase())
            {
                continue;
            }
            let mut stack = Vec::new();
            walk(variant, 0, &mut stack, &mut paths, &mut seen);
            if paths.len() >= 256 {
                break;
            }
        }
        if paths.is_empty() {
            return Vec::new();
        }
        self.query_exact_segmentations_keyed_flat(&paths, limit)
    }

    pub fn query_incomplete_prefix_exact_rows(
        &self,
        segments: &[String],
        canonical_hint: &[String],
        expand_complete_segments: bool,
        limit: usize,
    ) -> Vec<DictRow> {
        if self.connection.is_none()
            || limit == 0
            || segments.len() < 2
            || segments.len() > 4
            || has_only_complete_pinyin_segments(segments)
            || segments.iter().any(|segment| segment.len() < 2 || !is_prefix(segment))
        {
            return Vec::new();
        }
        let syllables = intact_pinyin_list();
        let hint = if canonical_hint.len() == segments.len()
            && has_only_complete_pinyin_segments(canonical_hint)
        {
            Some(canonical_hint)
        } else {
            None
        };
        let mut paths: Vec<Vec<String>> = vec![Vec::new()];
        for (index, segment) in segments.iter().enumerate() {
            let complete = is_intact(segment);
            let choices: Vec<&str> = if complete && !expand_complete_segments {
                // 未完成前缀由 canonical 已完整推出时（如 niho 的 ni），完整音节不再泛化，
                // 避免 ni 展开成 nian/ning 把组合数撑爆；只有从原始键入显式还原出未完成段时
                // （zhon'gu 的 gu 可能还想补成 guo），才允许完整段继续做前缀补全。
                let hinted = hint
                    .and_then(|list| list.get(index))
                    .map(String::as_str)
                    .filter(|syllable| syllable.starts_with(segment.as_str()));
                match hinted {
                    Some(syllable) if syllable != segment => vec![segment.as_str(), syllable],
                    _ => vec![segment.as_str()],
                }
            } else if complete {
                syllables
                    .iter()
                    .copied()
                    .filter(|syllable| syllable.starts_with(segment.as_str()))
                    .collect()
            } else {
                syllables
                    .iter()
                    .copied()
                    .filter(|syllable| syllable_matches_incomplete_prefix(syllable, segment))
                    .collect()
            };
            if choices.is_empty() || paths.len().saturating_mul(choices.len()) > 64 {
                return Vec::new();
            }
            let mut next = Vec::with_capacity(paths.len() * choices.len());
            for path in &paths {
                for choice in &choices {
                    let mut extended = path.clone();
                    extended.push((*choice).to_owned());
                    next.push(extended);
                }
            }
            paths = next;
        }
        self.query_exact_segmentations_keyed_flat(&paths, limit)
    }

    /// 统一音节模式入口：把查询翻译成同一套键前缀/音节数/排除键条件，底层只查 `.qj` 零拷贝索引。
    pub fn query_syllable_pattern(&self, pattern: &SyllablePattern) -> Vec<DictRow> {
        if self.connection.is_none() {
            return Vec::new();
        }
        self.index().map(|index| index.query_syllable_pattern(pattern)).unwrap_or_default()
    }

    /// Runs the cascade for `n` and `ni` once so the first keystroke does not pay for statement preparation (QQ:1052-1065).
    pub fn warm_up(&self) {
        intact_pinyin_set();
        prefix_pinyin_set();
        if self.connection.is_none() {
            return;
        }
        self.query_single_cut_keyed(&["n".to_owned()], 1, QuerySource::Quanpin);
        self.query_single_cut_keyed(&["ni".to_owned()], 1, QuerySource::Quanpin);
    }

    /// The exact / prefix / mixed-jianpin / pure-jianpin cascade over one segmentation, deduplicated by value, stable-sorted by weight, truncated to `limit` (QQ:840-898, QQ:1248-1266).
    pub fn query_segments_keyed_flat(
        &self,
        segments: &[String],
        limit: usize,
        source: QuerySource,
    ) -> Vec<DictRow> {
        if self.connection.is_none() || segments.is_empty() || limit == 0 {
            return Vec::new();
        }
        let rows = self.query_single_cut_keyed(segments, limit, source);
        finish_flat_rows(rows, limit)
    }

    /// 双拼末段由两键定出时的级联：末段是确定的音节，只能原样匹配，不做前缀补全，也不按简拼展开（#10842）；其余段仍按 `QuerySource::Shuangpin` 的规则匹配。末段只按了一键时用 `query_segments_keyed_flat`。
    pub fn query_fixed_tail_segments_keyed_flat(
        &self,
        segments: &[String],
        limit: usize,
    ) -> Vec<DictRow> {
        if self.connection.is_none() || segments.is_empty() || limit == 0 {
            return Vec::new();
        }
        let rows = self.query_fixed_tail_single_cut_keyed(segments, limit);
        finish_flat_rows(rows, limit)
    }

    /// Rows of `tbl_1_<c>` whose key starts with a one-letter `prefix` (QQ:1067-1098).
    pub fn query_initial(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        let Some(&first) = prefix.as_bytes().first() else {
            return Vec::new();
        };
        if !first.is_ascii_lowercase() || limit == 0 {
            return Vec::new();
        }
        if let Some(index) = self.index() {
            return index.initial_prefix(prefix, limit);
        }
        let sql = initial_sql(first, sql_limit(limit));
        // The upper bound is written out here in the reference too (QQ:1083).
        let upper_bound = key_prefix_upper_bound(prefix);
        self.rows(&sql, [prefix, upper_bound.as_str()], query_capacity(limit))
    }

    /// 完整音节续接（QQ:1305-1343）：按追加音节数查编号表，溢出桶只查一次；按词值去重、权重排序，最多返回 `limit` 行。
    pub fn query_longer_phrases(
        &self,
        segments: &[String],
        extra_syllables: usize,
        limit: usize,
    ) -> Vec<DictRow> {
        if segments.len() < 2
            || extra_syllables == 0
            || limit == 0
            || !has_only_complete_pinyin_segments(segments)
        {
            return Vec::new();
        }
        // Keys separate syllables with `'`, so the trailing `'` admits only whole-syllable continuations: ping'guo' reaches ping'guo'ji and nothing spelled differently.
        let prefix = longer_phrase_prefix(segments);
        // 超过编号上限都落到同一个溢出桶，循环和容量预算只计不同表。
        let pages =
            extra_syllables.min(MAXIMUM_NUMBERED_SYLLABLES.saturating_sub(segments.len()) + 1);
        if self.index().is_some() {
            let mut rows = Vec::new();
            for extra in 1..=pages {
                rows.extend(self.query_syllable_pattern(&SyllablePattern::continued_syllables(
                    &prefix,
                    segments.len() + extra,
                    limit,
                )));
            }
            deduplicate_by_value(&mut rows);
            rows.sort_by(|left, right| {
                right
                    .weight
                    .cmp(&left.weight)
                    .then_with(|| left.key.cmp(&right.key))
                    .then_with(|| left.value.cmp(&right.value))
            });
            rows.truncate(limit);
            return rows;
        }
        if self.connection.is_none() {
            return Vec::new();
        }
        let upper_bound = key_prefix_upper_bound(&prefix);
        let initial = segments[0].as_bytes()[0];
        let mut rows = Vec::new();
        for extra in 1..=pages {
            let Some(table) = quanpin_table(segments.len() + extra, initial) else {
                continue;
            };
            let page = self.rows(
                &range_sql(&table, sql_limit(limit)),
                [prefix.as_str(), upper_bound.as_str()],
                query_capacity(limit),
            );
            if !page.is_empty() {
                if rows.is_empty() && page.len() == limit {
                    // 首个非空页直接接管，避免再分配并搬移一份相同的行存储。
                    rows = page;
                    continue;
                }
                // 短页只按实际行数预留，满页才按剩余页的上限一次性预留。
                let remaining_pages = pages - extra + 1;
                let planned = if page.len() == limit {
                    remaining_pages.saturating_mul(limit)
                } else {
                    page.len()
                };
                let required = rows
                    .len()
                    .saturating_add(planned)
                    .saturating_sub(rows.capacity());
                if required != 0 {
                    rows.reserve_exact(required);
                }
            }
            rows.extend(page);
        }
        deduplicate_by_value(&mut rows);
        rows.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.key.cmp(&right.key))
                .then_with(|| left.value.cmp(&right.value))
        });
        rows.truncate(limit);
        rows
    }

    /// 上屏后的词库续词：先限定完整读音和汉字前缀，再按权重取未上屏的后缀。只遍历对应的索引范围，不反查整份词库。
    pub fn query_next_words(&self, word: &str, pinyin: &str, limit: usize) -> Vec<DictRow> {
        let segments: Vec<String> = pinyin.split('\'').map(str::to_owned).collect();
        if self.connection.is_none()
            || !crate::text::is_all_han(word)
            || segments.len() != word.chars().count()
            || !has_only_complete_pinyin_segments(&segments)
            || limit == 0
        {
            return Vec::new();
        }
        let limit = limit.min(64);
        let cache_key = (word.to_owned(), pinyin.to_owned(), limit);
        if let Ok(mut cache) = self.next_word_cache.lock() {
            if let Some(hit) = cache.get(&cache_key) {
                return hit;
            }
        }
        let word_chars = word.chars().count();
        if word_chars >= 2 {
            if let Some(next_index) = self.next_word_index.as_ref() {
                let result = next_index.lookup(word, limit);
                if !result.is_empty() {
                    if let Ok(mut cache) = self.next_word_cache.lock() {
                        cache.put(cache_key, result.clone());
                    }
                    return result;
                }
            }
        }
        if let Some(index) = self.index() {
            let result = Self::next_words_from_index(index, word, pinyin, limit);
            if let Ok(mut cache) = self.next_word_cache.lock() {
                cache.put(cache_key, result.clone());
            }
            return result;
        }
        let prefix = longer_phrase_prefix(&segments);
        let upper = key_prefix_upper_bound(&prefix);
        let initial = segments[0].as_bytes()[0];
        let fetch_limit = limit.saturating_mul(8).max(64);
        let mut result = Vec::new();
        // 编号表之后只有一个溢出桶；同一词面有多条读音时在 LIMIT 前去重，避免吞掉后面的建议。
        for size in segments.len() + 1..=MAXIMUM_NUMBERED_SYLLABLES.max(segments.len()) + 1 {
            let Some(table) = quanpin_table(size, initial) else {
                continue;
            };
            let sql = format!(
                "SELECT MIN(key), value, MAX(weight) FROM \"{table}\" \
                 WHERE key>=?1 AND key<?2 AND substr(value,1,?3)=?4 \
                 AND length(value)>?3 GROUP BY value ORDER BY MAX(weight) DESC, value LIMIT ?5"
            );
            for mut row in self.rows(
                &sql,
                rusqlite::params![
                    prefix,
                    upper,
                    word_chars as i64,
                    word,
                    fetch_limit as i64
                ],
                Some(fetch_limit),
            ) {
                let Some(suffix) = row.value.strip_prefix(word) else {
                    continue;
                };
                if !crate::text::is_all_han(suffix) || !suffix_allowed(word_chars, suffix) {
                    continue;
                }
                row.value = suffix.to_owned();
                row.key = row.key.strip_prefix(&prefix).unwrap_or_default().to_owned();
                result.push(row);
            }
        }
        result.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.value.cmp(&right.value))
        });
        deduplicate_by_value(&mut result);
        result.truncate(limit);
        if let Ok(mut cache) = self.next_word_cache.lock() {
            cache.put(cache_key, result.clone());
        }
        result
    }

    /// 基于 IDXM 的续词候选：按前缀扫描，按后缀去重，保留 MIN(key)/MAX(weight)，
    /// 最终按权重降序、value 升序，截断到 limit（与 SQLite 版本语义一致）。
    fn next_words_from_index(index: &PinyinIndex, word: &str, pinyin: &str, limit: usize) -> Vec<DictRow> {
        let segments: Vec<String> = pinyin.split('\'').map(str::to_owned).collect();
        let prefix = longer_phrase_prefix(&segments);
        let word_chars = word.chars().count();
        let mut best: HashMap<String, (String, i64)> = HashMap::new();
        for row in index.prefix_rows(&prefix) {
            let Some(suffix) = row.value.strip_prefix(word) else {
                continue;
            };
            if suffix.is_empty() || !crate::text::is_all_han(suffix) || !suffix_allowed(word_chars, suffix) {
                continue;
            }
            let key = row.key.strip_prefix(&prefix).unwrap_or_default().to_owned();
            match best.get_mut(suffix) {
                Some((min_key, max_weight)) => {
                    if key < *min_key {
                        *min_key = key;
                    }
                    if row.weight > *max_weight {
                        *max_weight = row.weight;
                    }
                }
                None => {
                    best.insert(suffix.to_owned(), (key, row.weight));
                }
            }
        }
        let mut result: Vec<DictRow> = best
            .into_iter()
            .map(|(suffix, (key, weight))| DictRow { key, value: suffix, weight })
            .collect();
        result.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.value.cmp(&right.value))
        });
        result.truncate(limit);
        result
    }

    /// 后台联想预取使用 IDXM 的入口（没有连接时也可查）。
    pub(crate) fn query_next_words_with_index(
        index: &PinyinIndex,
        next_word_index: Option<&NextWordIndex>,
        word: &str,
        pinyin: &str,
        limit: usize,
    ) -> Vec<DictRow> {
        let segments: Vec<String> = pinyin.split('\'').map(str::to_owned).collect();
        if !crate::text::is_all_han(word)
            || segments.len() != word.chars().count()
            || !has_only_complete_pinyin_segments(&segments)
            || limit == 0
        {
            return Vec::new();
        }
        let limit = limit.min(64);
        if word.chars().count() >= 2 {
            if let Some(next_index) = next_word_index {
                let result = next_index.lookup(word, limit);
                if !result.is_empty() {
                    return result;
                }
            }
        }
        Self::next_words_from_index(index, word, pinyin, limit)
    }

    /// v0.9.98：给后台联想预取用的轻量只读查询（不加载 37MiB PrefixIndex、不缓存/不占 Session 连接）。
    pub(crate) fn query_next_words_readonly(
        connection: &Connection,
        next_word_index: Option<&NextWordIndex>,
        word: &str,
        pinyin: &str,
        limit: usize,
    ) -> Vec<DictRow> {
        let segments: Vec<String> = pinyin.split('\'').map(str::to_owned).collect();
        if !crate::text::is_all_han(word)
            || segments.len() != word.chars().count()
            || !has_only_complete_pinyin_segments(&segments)
            || limit == 0
        {
            return Vec::new();
        }
        let limit = limit.min(64);
        let word_chars = word.chars().count();
        if word_chars >= 2 {
            if let Some(next_index) = next_word_index {
                let result = next_index.lookup(word, limit);
                if !result.is_empty() {
                    return result;
                }
            }
        }
        let prefix = longer_phrase_prefix(&segments);
        let upper = key_prefix_upper_bound(&prefix);
        let initial = segments[0].as_bytes()[0];
        let fetch_limit = limit.saturating_mul(8).max(64);
        let mut result = Vec::new();
        for size in segments.len() + 1..=MAXIMUM_NUMBERED_SYLLABLES.max(segments.len()) + 1 {
            let Some(table) = quanpin_table(size, initial) else {
                continue;
            };
            let sql = format!(
                "SELECT MIN(key), value, MAX(weight) FROM \"{table}\" \
                 WHERE key>=?1 AND key<?2 AND substr(value,1,?3)=?4 \
                 AND length(value)>?3 GROUP BY value ORDER BY MAX(weight) DESC, value LIMIT ?5"
            );
            let Ok(mut statement) = connection.prepare_cached(&sql) else {
                continue;
            };
            let Ok(mut rows) = statement.query(rusqlite::params![
                prefix,
                upper,
                word_chars as i64,
                word,
                fetch_limit as i64
            ]) else {
                continue;
            };
            while let Ok(Some(row)) = rows.next() {
                let Ok(mut item) = dict_row(row) else {
                    break;
                };
                let Some(suffix) = item.value.strip_prefix(word) else {
                    continue;
                };
                if !crate::text::is_all_han(suffix) || !suffix_allowed(word_chars, suffix) {
                    continue;
                }
                item.value = suffix.to_owned();
                item.key = item.key.strip_prefix(&prefix).unwrap_or_default().to_owned();
                result.push(item);
            }
        }
        result.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.value.cmp(&right.value))
        });
        deduplicate_by_value(&mut result);
        result.truncate(limit);
        result
    }

    /// v0.9.98：后台预取线程使用的只读连接（mmap 读词库，不创建/不写文件）。
    pub(crate) fn open_read_only_connection(path: &Path) -> Option<Connection> {
        if path.as_os_str().is_empty() {
            return None;
        }
        let path = crate::paths::sqlite_path_no_follow(path).ok()?;
        let connection = Connection::open_with_flags(
            &path,
            OpenFlags::SQLITE_OPEN_READ_ONLY
                | OpenFlags::SQLITE_OPEN_NOFOLLOW
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )
        .ok()?;
        let _ = connection.busy_timeout(BUSY_TIMEOUT);
        connection.set_prepared_statement_cache_capacity(STATEMENT_CACHE_CAPACITY);
        let _ = connection.pragma_update(None, "mmap_size", DICTIONARY_MMAP_SIZE);
        let _ = connection.pragma_update(None, "cache_size", -512);
        Some(connection)
    }

    /// Exact-key batch lookup of complete segmentations, one `IN (...)` statement per table in table-name order, stable-sorted by weight; no value dedup (QQ:1268-1303).
    pub fn query_exact_segmentations_keyed_flat(
        &self,
        segmentations: &[Vec<String>],
        limit: usize,
    ) -> Vec<DictRow> {
        if self.connection.is_none() || segmentations.is_empty() || limit == 0 {
            return Vec::new();
        }
        // 青简 `.qj`：模糊音等按位置展开的完整路径集合一次并行区间收窄查询。
        if let Some(index) = self.index() {
            if let Some(rows) = index.lookup_exact_paths(segmentations, limit) {
                return rows;
            }
        }
        let keys_by_table = exact_segmentations_by_table(segmentations);
        let mut rows = Vec::new();
        for (index, (table, keys)) in keys_by_table.iter().enumerate() {
            let page = self.batch_rows(table, keys, limit);
            if page.is_empty() {
                continue;
            }
            if rows.is_empty() {
                // 首个非空页直接接管，不再分配并搬移一份相同的行存储。
                rows = page;
                continue;
            }
            // 满页按剩余有效表数规划，短页仅补实际行数；不可表示的提示退回本页。
            let planned = if page.len() == limit {
                (keys_by_table.len() - index)
                    .checked_mul(limit)
                    .filter(|additional| {
                        rows.len().checked_add(*additional).is_some_and(|total| {
                            total <= isize::MAX as usize / size_of::<DictRow>()
                        })
                    })
                    .unwrap_or(page.len())
            } else {
                page.len()
            };
            if planned > rows.capacity() - rows.len() {
                rows.reserve_exact(planned);
            }
            rows.extend(page);
        }
        sort_rows_canonical(&mut rows);
        rows
    }

    /// Up to `per_key_limit` rows per complete key; keys without rows are absent (QQ:1356-1396).
    pub fn query_exact_keys_per_key(
        &self,
        keys: &[String],
        per_key_limit: usize,
    ) -> HashMap<String, Vec<DictRow>> {
        let mut result: HashMap<String, Vec<DictRow>> = HashMap::new();
        if keys.is_empty() || per_key_limit == 0 {
            return result;
        }
        if let Some(index) = self.index() {
            let mut seen =
                (keys.len() > SMALL_QUERY_KEY_BATCH).then(|| HashSet::with_capacity(keys.len()));
            for (index_i, key) in keys.iter().enumerate() {
                if !query_key_is_new(keys, index_i, &mut seen) {
                    continue;
                }
                let mut rows = index.exact(key.as_str());
                rows.truncate(per_key_limit);
                if !rows.is_empty() {
                    if result.capacity() == 0 {
                        result.reserve(keys.len());
                    }
                    result.insert(key.clone(), rows);
                }
            }
            return result;
        }
        if self.connection.is_none() {
            return result;
        }
        let mut keys_by_table: BTreeMap<String, Vec<&str>> = BTreeMap::new();
        let mut seen =
            (keys.len() > SMALL_QUERY_KEY_BATCH).then(|| HashSet::with_capacity(keys.len()));
        for (index, key) in keys.iter().enumerate() {
            if !query_key_is_new(keys, index, &mut seen) {
                continue;
            }
            let Some((table, syllables)) = complete_key_table(key) else {
                continue;
            };
            if syllables == 1 {
                let rows = self.rows(
                    &exact_sql(&table, sql_limit(per_key_limit)),
                    [key.as_str()],
                    query_capacity(per_key_limit),
                );
                if !rows.is_empty() {
                    if result.capacity() == 0 {
                        result.reserve(keys.len());
                    }
                    result.insert(key.clone(), rows);
                }
                continue;
            }
            keys_by_table.entry(table).or_default().push(key.as_str());
        }
        for (table, table_keys) in &keys_by_table {
            let rows = self.batch_rows(table, table_keys, usize::MAX);
            if !rows.is_empty() && result.capacity() == 0 {
                result.reserve(keys.len());
            }
            // 按权重读取，每个键最先出现的是它的最高权重行；已有槽只借用键查找。
            for row in rows {
                if let Some(slot) = result.get_mut(row.key.as_str()) {
                    if slot.len() < per_key_limit {
                        slot.push(row);
                    }
                } else {
                    let key = row.key.clone();
                    let mut slot =
                        query_capacity(per_key_limit).map_or_else(Vec::new, Vec::with_capacity);
                    slot.push(row);
                    result.insert(key, slot);
                }
            }
        }
        result
    }

    /// 按简拼查词：`codes` 是同样长度的简拼（每个音节的首字母，`mt`、`cflm`），一个字母一个音节，词条的 `jp` 等于其中任何一个就算。按首字母分表，每张表一条 `jp IN (...)` 语句（`jp` 有索引），合起来按权重从高到低取前 `limit` 行；同一个词按不同的码出现时只留第一行。九宫格用它把每个数字当成一个音节的声母来查（#5640）。
    pub fn query_jianpin_codes(&self, codes: &[String], limit: usize) -> Vec<DictRow> {
        let mut rows = self.query_jianpin_codes_per_table(codes, limit);
        rows.truncate(limit);
        rows
    }

    /// v0.9.129：单个简拼码的精确查询，索引热路径直接用借用的 `&str` 访问倒排表，
    /// 不再为每个变体分配 `Vec<String>` 代码容器，并只做一次排序/去重/截断。
    pub fn query_jianpin_code_sorted(&self, code: &str, limit: usize) -> Vec<DictRow> {
        if code.is_empty() || limit == 0 {
            return Vec::new();
        }
        let Some(index) = self.index() else {
            let codes = [code.to_owned()];
            return self.query_jianpin_codes(&codes, limit);
        };
        let mut rows = index.jp_exact(code);
        sort_rows_canonical(&mut rows);
        deduplicate_by_value(&mut rows);
        rows.truncate(limit);
        rows
    }

    /// 同 `query_jianpin_codes`，但只截每张首字母表（各取权重最高的 `table_limit` 行），合起来按权重排、去重之后不再截断，最多是表数乘 `table_limit` 行。出货词库里大量词的权重相同（默认的 100），合起来再截时同权重的行按表的先后取舍，排在后面的表里的词会被整批截掉；九宫格要从中找出用户用过的词，所以先拿到每张表各自的前 `table_limit` 行（#6185）。
    pub fn query_jianpin_codes_per_table(
        &self,
        codes: &[String],
        table_limit: usize,
    ) -> Vec<DictRow> {
        if codes.is_empty() || table_limit == 0 {
            return Vec::new();
        }
        let table_limit = table_limit.min(JIANPIN_SCAN_HARD_CAP);
        if let Some(index) = self.index() {
            let mut rows = Vec::new();
            for code in codes {
                rows.extend(index.jp_exact(code));
            }
            sort_rows_canonical(&mut rows);
            deduplicate_by_value(&mut rows);
            return rows;
        }
        if self.connection.is_none() {
            return Vec::new();
        }
        let mut codes_by_table: BTreeMap<String, Vec<&str>> = BTreeMap::new();
        for code in codes {
            let Some(&first) = code.as_bytes().first() else {
                continue;
            };
            let Some(table) = quanpin_table(code.len(), first) else {
                continue;
            };
            let table_codes = codes_by_table.entry(table).or_default();
            if !table_codes.contains(&code.as_str()) {
                table_codes.push(code.as_str());
            }
        }
        let mut rows = Vec::new();
        for (table, table_codes) in &codes_by_table {
            let sql = jianpin_batch_sql(table, table_codes.len(), sql_limit(table_limit));
            let mut inline = [const { None }; INLINE_JIANPIN_ROWS];
            let mut inline_len = 0;
            let mut overflow = Vec::new();
            self.visit_rows(&sql, params_from_iter(table_codes), |item| {
                if inline_len < INLINE_JIANPIN_ROWS {
                    inline[inline_len] = Some(item);
                    inline_len += 1;
                } else {
                    if overflow.is_empty() {
                        overflow.reserve_exact(query_capacity(table_limit).unwrap_or(128));
                        overflow.extend(inline.iter_mut().map(|row| row.take().unwrap()));
                    }
                    overflow.push(item);
                }
            });
            if inline_len == 0 {
                continue;
            }
            if rows.capacity() == 0 {
                rows.reserve_exact(table_limit.min(128));
            }
            // 按实际页长一次追加，保持不均匀多表结果的原扩容行为。
            if overflow.is_empty() {
                rows.extend(inline.into_iter().take(inline_len).map(Option::unwrap));
            } else {
                rows.extend(overflow);
            }
        }
        sort_rows_canonical(&mut rows);
        deduplicate_by_value(&mut rows);
        rows
    }

    /// 词网格跨度逐音节规范化后只查精确键，`gun'qi` 不会借用 `gun'qiu` 的行（QQ:1398-1418）。
    pub fn query_lattice_span(&self, span: &[String], span_limit: usize) -> Vec<DictRow> {
        if self.connection.is_none() || span.is_empty() || span_limit == 0 {
            return Vec::new();
        }
        let normalized = span
            .iter()
            .map(|syllable| canonical_lattice_syllable(syllable));
        let intact = intact_pinyin_set();
        if !normalized.clone().all(|syllable| intact.contains(syllable)) {
            return Vec::new();
        }
        let initial = normalized
            .clone()
            .next()
            .and_then(|first| first.as_bytes().first());
        let Some(table) = initial.and_then(|first| quanpin_table(span.len(), *first)) else {
            return Vec::new();
        };
        let capacity = normalized.clone().map(str::len).sum::<usize>() + span.len() - 1;
        let mut key = String::with_capacity(capacity);
        for (index, syllable) in normalized.enumerate() {
            if index > 0 {
                key.push('\'');
            }
            key.push_str(syllable);
        }
        // 唯一跨度没有分组与去重需求，直接接管 SQL 页，避免复制同一份行存储。
        let mut rows = self.batch_rows(&table, &[key.as_str()], span_limit);
        sort_rows_canonical(&mut rows);
        rows
    }

    /// 词网格里允许全拼的单字母声母缩写出现在跨度中间；普通整句查询仍保留完整音节的精确语义。
    pub(crate) fn query_lattice_span_with_incomplete_segments(
        &self,
        span: &[String],
        span_limit: usize,
    ) -> Vec<DictRow> {
        if self.connection.is_none() || span.is_empty() || span_limit == 0 {
            return Vec::new();
        }
        if has_only_complete_pinyin_segments(span) {
            return self.query_lattice_span(span, span_limit);
        }
        if !span.iter().all(|segment| is_prefix(segment)) {
            return Vec::new();
        }
        self.query_single_cut_keyed(span, span_limit, QuerySource::Quanpin)
    }

    /// 双拼仅补最后一个声母；枚举合法完整音节后精确查库，词边保留完整读音。
    pub(crate) fn query_lattice_span_with_trailing_initial(
        &self,
        span: &[String],
        span_limit: usize,
    ) -> Vec<DictRow> {
        if has_only_complete_pinyin_segments(span) {
            return self.query_lattice_span(span, span_limit);
        }
        let Some((initial, leading)) = span.split_last() else {
            return Vec::new();
        };
        if self.connection.is_none()
            || span_limit == 0
            || is_intact(initial)
            || extract_initial_token(initial) != initial
            || (!leading.is_empty() && !has_only_complete_pinyin_segments(leading))
        {
            return Vec::new();
        }
        let Some(table) = build_table_name(span) else {
            return Vec::new();
        };
        let mut prefix = String::new();
        for syllable in leading {
            prefix.push_str(canonical_lattice_syllable(syllable));
            prefix.push('\'');
        }
        let mut keys = Vec::new();
        for syllable in intact_pinyin_list() {
            if extract_initial_token(syllable) != initial {
                continue;
            }
            let key = format!("{prefix}{}", canonical_lattice_syllable(syllable));
            if !keys.contains(&key) {
                keys.push(key);
            }
        }
        let mut rows = self.batch_rows(&table, &keys, span_limit);
        sort_rows_canonical(&mut rows);
        rows
    }

    /// Whether any shipped single-character table holds `han` (QQ:1017-1050).
    pub fn han_char_exists(&self, han: &str) -> bool {
        if han.is_empty() {
            return false;
        }
        if let Some(index) = self.index() {
            if index.contains_single_char(han) {
                return true;
            }
        }
        let Some(connection) = &self.connection else {
            return false;
        };
        SHIPPED_INITIALS.bytes().any(|initial| {
            let Some(table) = quanpin_table(1, initial) else {
                return false;
            };
            // A table that fails to prepare is skipped (QQ:1034-1038).
            let Ok(mut statement) = connection.prepare_cached(&han_char_exists_sql(table.as_str()))
            else {
                return false;
            };
            statement.exists((han,)).unwrap_or(false)
        })
    }

    /// 按原键的段数选表，查询 `key` 与 `value` 的首行权重（QD:484-499）。
    pub fn find_weight(&self, key: &str, value: &str) -> Option<i64> {
        if let Some(index) = self.index() {
            if let Some(weight) = index.find_weight(key, value) {
                return Some(weight);
            }
        }
        let connection = self.connection.as_ref()?;
        let (table, _) = word_key_table(key)?;
        // 缺表或首步失败沿用参考实现的未找到结果（QD:490-497）。
        let mut statement = connection.prepare_cached(&find_weight_sql(&table)).ok()?;
        let mut rows = statement.query((key, value)).ok()?;
        let row = rows.next().ok()??;
        column_i64(row, 0).ok()
    }

    /// 插入原键、各非空段的首个字符、词值及 `INSERTED_WEIGHT`；调用方负责查重和键校验。
    pub fn insert_word(&self, key: &str, value: &str) -> Result<()> {
        let connection = self.writable()?;
        let (table, syllables) =
            word_key_table(key).ok_or_else(|| EngineError::invalid(INVALID_DICTIONARY_KEY))?;
        let mut jp = String::with_capacity(syllables);
        for segment in key.split('\'') {
            if let Some(initial) = segment.chars().next() {
                jp.push(initial);
            }
        }
        connection
            .prepare_cached(&insert_word_sql(&table))?
            .execute((key, jp.as_str(), value, INSERTED_WEIGHT))?;
        Ok(())
    }

    fn writable(&self) -> Result<&Connection> {
        self.connection
            .as_ref()
            .ok_or_else(|| EngineError::failed(DICTIONARY_CLOSED))
    }

    /// QQ:840-898, the statement-cached cascade.
    pub(crate) fn query_single_cut_keyed(
        &self,
        segments: &[String],
        limit: usize,
        source: QuerySource,
    ) -> Vec<DictRow> {
        let Some(table) = build_table_name(segments) else {
            return Vec::new();
        };
        let key = join_segments(segments);
        let jp = segments_to_jianpin(segments);
        let bound = sql_limit(limit.min(JIANPIN_SCAN_HARD_CAP));

        // 索引后端：同一套级联顺序（精确全拼 → 前缀范围 → 混合简拼过滤 → 纯简拼），命中即返回；
        // 索引缺失时整段回退下面的 SQLite 路径。
        if let Some(index) = self.index() {
            if can_match_exact_key(segments) {
                let rows = index.exact(&key);
                if !rows.is_empty() {
                    return rows;
                }
            }
            let pattern = build_key_like_pattern(segments);
            let prefix = &pattern[..pattern.len() - 1];
            let rows = index.key_prefix_in_syllables(prefix, segments.len(), limit);
            if !rows.is_empty() {
                return rows;
            }
            if needs_mixed_jianpin_query(segments, source) {
                let mut rows: Vec<DictRow> = index
                    .jp_exact(&jp)
                    .into_iter()
                    .filter(|row| matches_mixed_segments(&row.key, segments, source))
                    .collect();
                if !rows.is_empty() {
                    // 稳定排序：权重相同保持 jp 桶原始顺序；先过滤完再截断，避免字母序提前 break 漏掉高频行。
                    sort_rows_canonical(&mut rows);
                    rows.truncate(limit);
                    return rows;
                }
            }
            if !is_pure_jianpin(segments) {
                return Vec::new();
            }
            return index.jp_exact(&jp);
        }

        if can_match_exact_key(segments) {
            let rows = self.rows(
                &exact_sql(&table, bound),
                [key.as_str()],
                query_capacity(limit),
            );
            if !rows.is_empty() {
                return rows;
            }
        }

        // The pattern always ends in the last segment's `%`; an inner single letter keeps its literal `%`, so that range matches nothing and the input moves on to the mixed step (QQ:854-856).
        let pattern = build_key_like_pattern(segments);
        let prefix = &pattern[..pattern.len() - 1];
        let upper_bound = key_prefix_upper_bound(prefix);
        let rows = self.rows(
            &range_sql(&table, bound),
            [prefix, upper_bound.as_str()],
            query_capacity(limit),
        );
        if !rows.is_empty() {
            return rows;
        }

        if needs_mixed_jianpin_query(segments, source) {
            let scan_limit_value = build_mixed_jianpin_scan_limit(limit);
            let scan_limit = sql_limit(scan_limit_value);
            // 过滤扫描行时直接写入结果；首次命中才按原提示预留，避免整页临时缓冲。
            let mut rows = Vec::new();
            self.visit_rows_until(&jianpin_sql(&table, scan_limit), [jp.as_str()], |row| {
                if rows.len() >= limit {
                    return false;
                }
                if !matches_mixed_segments(&row.key, segments, source) {
                    return true;
                }
                if rows.capacity() == 0 {
                    rows.reserve_exact(limit.min(128));
                }
                rows.push(row);
                rows.len() < limit
            });
            if !rows.is_empty() {
                return rows;
            }
        }

        if !is_pure_jianpin(segments) {
            return Vec::new();
        }
        self.rows(
            &jianpin_sql(&table, bound),
            [jp.as_str()],
            query_capacity(limit),
        )
    }

    /// 末段已定的双拼级联：先精确查整串；没有时只有前面含单键段（手动分隔）才需要按简拼扫描，扫描结果要求末段音节原样相同。前缀区间只会补全末段，纯简拼会把末段也当声母，两步都不做。
    fn query_fixed_tail_single_cut_keyed(&self, segments: &[String], limit: usize) -> Vec<DictRow> {
        let Some(table) = build_table_name(segments) else {
            return Vec::new();
        };
        if can_match_exact_key(segments) {
            let key = join_segments(segments);
            let rows = self.rows(
                &exact_sql(&table, sql_limit(limit)),
                [key.as_str()],
                query_capacity(limit),
            );
            if !rows.is_empty() {
                return rows;
            }
        }
        let source = QuerySource::Shuangpin;
        if !needs_mixed_jianpin_query(segments, source) {
            return Vec::new();
        }
        let tail = segments.last().map(String::as_str);
        let jp = segments_to_jianpin(segments);
        let scan_limit = sql_limit(build_mixed_jianpin_scan_limit(limit));
        let mut rows = Vec::new();
        self.visit_rows_until(&jianpin_sql(&table, scan_limit), [jp.as_str()], |row| {
            if rows.len() >= limit {
                return false;
            }
            if row.key.rsplit('\'').next() != tail
                || !matches_mixed_segments(&row.key, segments, source)
            {
                return true;
            }
            if rows.capacity() == 0 {
                rows.reserve_exact(limit.min(128));
            }
            rows.push(row);
            rows.len() < limit
        });
        rows
    }

    /// QQ:686-740：按键数生成 `IN (...)` 语句，`prepare_cached` 按语句文本分别缓存。
    fn batch_rows<K: AsRef<str>>(&self, table: &str, keys: &[K], limit: usize) -> Vec<DictRow> {
        if table.is_empty() || keys.is_empty() || limit == 0 {
            return Vec::new();
        }
        if let Some(index) = self.index() {
            let mut out: Vec<DictRow> = Vec::new();
            for key in keys {
                out.extend(index.exact(key.as_ref()));
            }
            sort_rows_canonical(&mut out);
            out.truncate(limit);
            return out;
        }
        let sql = batch_sql(table, keys.len(), sql_limit(limit));
        self.rows(
            &sql,
            params_from_iter(keys.iter().map(AsRef::as_ref)),
            query_capacity(limit),
        )
    }

    /// 执行 `key`、`value`、`weight` 查询；缺表返回空页，步进或转换失败时保留已读取的行。
    fn rows(
        &self,
        sql: &str,
        params: impl rusqlite::Params,
        capacity: Option<usize>,
    ) -> Vec<DictRow> {
        let mut result = Vec::new();
        self.visit_rows(sql, params, |item| {
            if let (Some(capacity), 0) = (capacity, result.capacity()) {
                result.reserve_exact(capacity);
            }
            result.push(item);
        });
        result
    }

    /// 按 SQLite 顺序交付成功转换的行，读取失败时结束本页。
    fn visit_rows(&self, sql: &str, params: impl rusqlite::Params, mut visit: impl FnMut(DictRow)) {
        self.visit_rows_until(sql, params, |item| {
            visit(item);
            true
        });
    }

    /// 按 SQLite 顺序交付成功转换的行，读取失败或回调要求停止时结束本页。
    fn visit_rows_until(
        &self,
        sql: &str,
        params: impl rusqlite::Params,
        mut visit: impl FnMut(DictRow) -> bool,
    ) {
        let Some(connection) = &self.connection else {
            return;
        };
        let Ok(mut statement) = connection.prepare_cached(sql) else {
            return;
        };
        let Ok(mut rows) = statement.query(params) else {
            return;
        };
        while let Ok(Some(row)) = rows.next() {
            match dict_row(row) {
                Ok(item) => {
                    if !visit(item) {
                        break;
                    }
                }
                Err(_) => break,
            }
        }
    }
}

fn open_connection(path: &Path) -> Option<Connection> {
    // An empty path is how `RuntimePaths` spells a missing file; SQLite would open a private temporary database for it instead.
    if path.as_os_str().is_empty() {
        return None;
    }
    // No CREATE: a missing dictionary must stay missing instead of becoming an empty file (QD:237-246).
    let path = crate::paths::sqlite_path_no_follow(path).ok()?;
    let connection = Connection::open_with_flags(
        &path,
        OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .ok()?;
    // Learning writes briefly hold the commit lock; waiting keeps a query that lands in that window from becoming an empty page.
    connection.busy_timeout(BUSY_TIMEOUT).ok()?;
    connection.set_prepared_statement_cache_capacity(STATEMENT_CACHE_CAPACITY);
    // v0.9.247：词库页已由 mmap 零拷贝读取，SQLite 自己的页缓存只用于少量元数据/写入，
    // 默认每连接 2 MiB 在多连接下会白占堆；压到 512 KiB 保留热页同时降常驻内存。
    let _ = connection.pragma_update(None, "cache_size", -512);
    // 词库按页映射进地址空间，查询直接读映射的页，不再经 `pread` 把每一页拷进 SQLite 默认约 2 MiB 的页缓存。主词库有 70 多 MB，九键每按一个数字要发一百来条查询，页缓存装不下，同样的页被反复拷入；iPhone XR 上 SQLite 一半以上的时间耗在这些内核拷贝和页缓存的分配清零上，打开映射后九键每个数字的引擎耗时中位数从 39 ms 降到 31 ms。映射的是干净的文件页，iOS 不把它算进键盘扩展的内存上限。运行时从不收缩词库文件（VACUUM 只在离线的 dict-builder 里），学习写入只让文件变长，SQLite 自己处理映射跟着增长；不支持映射的 SQLite 会忽略这条设置，照常走 `pread`。
    let _ = connection.pragma_update(None, "mmap_size", DICTIONARY_MMAP_SIZE);
    Some(connection)
}

const SELECT_ROWS: &str = "SELECT \"key\", \"value\", \"weight\" FROM \"";

/// 行数上限写成字面量，不用 `LIMIT ?`。SQLite 规划查询时会读 `LIMIT` 绑定的值，于是这样的语句每执行一次都过期、整条重新解析和规划一遍（`sqlite3Reprepare`），九键每按一键要查几百次，这部分开销和查询本身相当。重新规划时看到的正是这个值，写成字面量得到同样的计划和同样的行序；不同上限按语句文本分别缓存，上限只有少数几种。
fn push_limit(sql: &mut String, limit: i64) {
    use std::fmt::Write;
    // 写进 `String` 不会失败。
    let _ = write!(sql, "{limit}");
}

/// `push_limit` 写出的字节数，好让语句一次分配到位。
fn limit_len(limit: i64) -> usize {
    let digits = limit
        .unsigned_abs()
        .checked_ilog10()
        .map_or(1, |log| log as usize + 1);
    digits + usize::from(limit < 0)
}

fn select_rows_sql(table: &str, condition: &str, limit: i64) -> String {
    let mut sql =
        String::with_capacity(SELECT_ROWS.len() + table.len() + condition.len() + limit_len(limit));
    sql.push_str(SELECT_ROWS);
    sql.push_str(table);
    sql.push_str(condition);
    push_limit(&mut sql, limit);
    sql
}

fn sort_rows_canonical(rows: &mut [DictRow]) {
    rows.sort_by(|left, right| {
        right
            .weight
            .cmp(&left.weight)
            .then_with(|| left.key.cmp(&right.key))
            .then_with(|| left.value.cmp(&right.value))
    });
}

fn exact_sql(table: &str, limit: i64) -> String {
    select_rows_sql(
        table,
        "\" WHERE \"key\" = ? ORDER BY \"weight\" DESC, \"key\", \"value\" LIMIT ",
        limit,
    )
}

fn range_sql(table: &str, limit: i64) -> String {
    select_rows_sql(
        table,
        "\" WHERE \"key\" >= ? AND \"key\" < ? ORDER BY \"weight\" DESC, \"key\", \"value\" LIMIT ",
        limit,
    )
}

fn longer_phrase_prefix(segments: &[String]) -> String {
    let capacity = segments.iter().map(String::len).sum::<usize>() + segments.len();
    let mut prefix = String::with_capacity(capacity);
    for (index, segment) in segments.iter().enumerate() {
        if index > 0 {
            prefix.push('\'');
        }
        prefix.push_str(segment);
    }
    prefix.push('\'');
    prefix
}

fn batch_sql(table: &str, key_count: usize, limit: i64) -> String {
    let mut sql = String::with_capacity(
        table
            .len()
            .saturating_add(key_count.saturating_mul(2))
            .saturating_add(112)
            .saturating_add(limit_len(limit)),
    );
    sql.push_str(SELECT_ROWS);
    sql.push_str(table);
    sql.push_str("\" WHERE \"key\" IN (");
    for index in 0..key_count {
        if index > 0 {
            sql.push(',');
        }
        sql.push('?');
    }
    sql.push_str(") ORDER BY \"weight\" DESC, \"key\", \"value\" LIMIT ");
    push_limit(&mut sql, limit);
    sql
}

/// `batch_sql` 的简拼版：`jp IN (...)`。
fn jianpin_batch_sql(table: &str, code_count: usize, limit: i64) -> String {
    let mut sql = String::with_capacity(
        table
            .len()
            .saturating_add(code_count.saturating_mul(2))
            .saturating_add(112)
            .saturating_add(limit_len(limit)),
    );
    sql.push_str(SELECT_ROWS);
    sql.push_str(table);
    sql.push_str("\" WHERE \"jp\" IN (");
    for index in 0..code_count {
        if index > 0 {
            sql.push(',');
        }
        sql.push('?');
    }
    sql.push_str(") ORDER BY \"weight\" DESC, \"key\", \"value\" LIMIT ");
    push_limit(&mut sql, limit);
    sql
}

fn jianpin_sql(table: &str, limit: i64) -> String {
    select_rows_sql(
        table,
        "\" WHERE \"jp\" = ? ORDER BY \"weight\" DESC, \"key\", \"value\" LIMIT ",
        limit,
    )
}

fn han_char_exists_sql(table: &str) -> String {
    const PREFIX: &str = "SELECT 1 FROM \"";
    const SUFFIX: &str = "\" WHERE value=?1 LIMIT 1";
    let mut sql = String::with_capacity(PREFIX.len() + table.len() + SUFFIX.len());
    sql.push_str(PREFIX);
    sql.push_str(table);
    sql.push_str(SUFFIX);
    sql
}

fn find_weight_sql(table: &str) -> String {
    const PREFIX: &str = "SELECT weight FROM \"";
    const SUFFIX: &str = "\" WHERE key=?1 AND value=?2 LIMIT 1";
    let mut sql = String::with_capacity(PREFIX.len() + table.len() + SUFFIX.len());
    sql.push_str(PREFIX);
    sql.push_str(table);
    sql.push_str(SUFFIX);
    sql
}

fn insert_word_sql(table: &str) -> String {
    const PREFIX: &str = "INSERT INTO \"";
    const SUFFIX: &str = "\" (\"key\", \"jp\", \"value\", \"weight\") VALUES (?1, ?2, ?3, ?4)";
    let mut sql = String::with_capacity(PREFIX.len() + table.len() + SUFFIX.len());
    sql.push_str(PREFIX);
    sql.push_str(table);
    sql.push_str(SUFFIX);
    sql
}

fn initial_sql(first: u8, limit: i64) -> String {
    const SUFFIX: &str = "\" WHERE \"key\" >= ?1 AND \"key\" < ?2 ORDER BY \"weight\" DESC, \"key\", \"value\" LIMIT ";
    let mut sql = String::with_capacity(
        SELECT_ROWS.len() + "tbl_1_".len() + 1 + SUFFIX.len() + limit_len(limit),
    );
    sql.push_str(SELECT_ROWS);
    sql.push_str("tbl_1_");
    sql.push(first as char);
    sql.push_str(SUFFIX);
    push_limit(&mut sql, limit);
    sql
}

#[cfg(test)]
fn contains_table_key(keys: &[String], key: &str) -> bool {
    keys.iter().any(|existing| existing == key)
}

fn dict_row(row: &Row<'_>) -> rusqlite::Result<DictRow> {
    Ok(DictRow {
        key: column_text(row, 0)?,
        value: column_text(row, 1)?,
        weight: column_i64(row, 2)?,
    })
}

const SMALL_TABLE_KEY_BATCH: usize = 16;

// 小批次直接扫描已保留键；大批次保留哈希去重，避免无界查询的平方级退化。
fn deduplicate_table_keys(table_keys: &mut Vec<(String, String)>) {
    if table_keys.len() <= SMALL_TABLE_KEY_BATCH {
        let mut write = 0;
        for read in 0..table_keys.len() {
            if table_keys[..write]
                .iter()
                .any(|(_, key)| key == &table_keys[read].1)
            {
                continue;
            }
            if write != read {
                table_keys.swap(write, read);
            }
            write += 1;
        }
        table_keys.truncate(write);
        return;
    }
    let mut seen_keys = HashSet::with_capacity(table_keys.len());
    let duplicates = table_keys
        .iter()
        .enumerate()
        .filter_map(|(index, (_, key))| (!seen_keys.insert(key.as_str())).then_some(index))
        .collect::<Vec<_>>();
    drop(seen_keys);
    let mut duplicates = duplicates.into_iter().peekable();
    let mut write = 0;
    for read in 0..table_keys.len() {
        if duplicates.peek() == Some(&read) {
            duplicates.next();
            continue;
        }
        if write != read {
            table_keys.swap(write, read);
        }
        write += 1;
    }
    table_keys.truncate(write);
}

fn exact_segmentations_by_table(segmentations: &[Vec<String>]) -> BTreeMap<String, Vec<String>> {
    let mut keys_by_table: BTreeMap<String, Vec<String>> = BTreeMap::new();
    if segmentations.len() <= SMALL_TABLE_KEY_BATCH {
        for segments in segmentations {
            if !has_only_complete_pinyin_segments(segments) {
                continue;
            }
            let Some(table) = build_table_name(segments) else {
                continue;
            };
            let key = join_segments(segments);
            if key.is_empty() {
                continue;
            }
            let keys = keys_by_table.entry(table).or_default();
            if !keys.iter().any(|existing| existing == &key) {
                keys.push(key);
            }
        }
        return keys_by_table;
    }
    let mut table_keys = Vec::with_capacity(segmentations.len());
    for segments in segmentations {
        if !has_only_complete_pinyin_segments(segments) {
            continue;
        }
        let Some(table) = build_table_name(segments) else {
            continue;
        };
        let key = join_segments(segments);
        if key.is_empty() {
            continue;
        }
        table_keys.push((table, key));
    }
    deduplicate_table_keys(&mut table_keys);
    for (table, key) in table_keys {
        keys_by_table.entry(table).or_default().push(key);
    }
    keys_by_table
}

fn query_capacity(limit: usize) -> Option<usize> {
    (limit < i32::MAX as usize).then_some(limit)
}

/// 词条入口只按段数和首字节规划，保留空段计数且不增加完整音节校验。
fn word_key_table(key: &str) -> Option<(String, usize)> {
    let initial = *key.as_bytes().first()?;
    let syllables = key.bytes().filter(|&byte| byte == b'\'').count() + 1;
    quanpin_table(syllables, initial).map(|table| (table, syllables))
}

/// 借用完整键的音节切片校验并计数，表名仍遵循共享格式规则。
fn complete_key_table(key: &str) -> Option<(String, usize)> {
    let initial = *key.as_bytes().first()?;
    let intact = intact_pinyin_set();
    let mut syllables = 0;
    for segment in key.split('\'') {
        if !intact.contains(segment) {
            return None;
        }
        syllables += 1;
    }
    quanpin_table(syllables, initial).map(|table| (table, syllables))
}

fn query_key_is_new<'a>(
    keys: &'a [String],
    index: usize,
    seen: &mut Option<HashSet<&'a str>>,
) -> bool {
    match seen {
        Some(seen) => seen.insert(keys[index].as_str()),
        None => !keys[..index]
            .iter()
            .any(|existing| existing == &keys[index]),
    }
}

/// 单切分级联的收尾：按词值去重，按权重稳定排序，截断到 `limit`。
fn finish_flat_rows(mut rows: Vec<DictRow>, limit: usize) -> Vec<DictRow> {
    deduplicate_by_value(&mut rows);
    // 权重相同按（读音、词面）定序，保证 .qj 零拷贝索引与 SQLite 回退路径结果一致。
    sort_rows_canonical(&mut rows);
    rows.truncate(limit);
    rows
}

/// First occurrence wins (QQ:774-780).
fn deduplicate_by_value(rows: &mut Vec<DictRow>) {
    if rows.len() < 2 {
        return;
    }
    // 行数少时用已保留行线性扫描比建立哈希表更省分配，超过这个规模才值得开 `HashSet`。长词续接现在每次最多
    // 收集 `LONGER_PHRASE_EXTRA_SYLLABLES * LONGER_PHRASE_LIMIT` 行；阈值不由那一个调用点决定，`query_segments_keyed_flat`
    // 和多表合并给的行数由各自的 limit 决定，所以这里写一个跨调用点都成立的规模，而不是某一条通路的行数。
    if rows.len() <= 36 {
        let mut write = 0;
        for read in 0..rows.len() {
            if rows[..write]
                .iter()
                .any(|row| row.value.as_str() == rows[read].value.as_str())
            {
                continue;
            }
            if write != read {
                rows.swap(write, read);
            }
            write += 1;
        }
        rows.truncate(write);
        return;
    }
    // Check duplicate values through borrowed slices, then retain in place after releasing the set.
    let mut seen = HashSet::with_capacity(rows.len());
    let duplicates = rows
        .iter()
        .enumerate()
        .filter_map(|(index, row)| (!seen.insert(row.value.as_str())).then_some(index))
        .collect::<Vec<_>>();
    drop(seen);
    let mut duplicates = duplicates.into_iter().peekable();
    let mut write = 0;
    for read in 0..rows.len() {
        if duplicates.peek() == Some(&read) {
            duplicates.next();
            continue;
        }
        if write != read {
            rows.swap(write, read);
        }
        write += 1;
    }
    rows.truncate(write);
}



#[cfg(test)]
#[path = "pinyin/empty_page_tests.rs"]
mod empty_page_tests;

#[cfg(test)]
#[path = "pinyin/empty_aggregate_tests.rs"]
mod empty_aggregate_tests;

#[cfg(test)]
#[path = "pinyin/empty_key_map_tests.rs"]
mod empty_key_map_tests;

#[cfg(test)]
#[path = "pinyin/dedup_before_split_tests.rs"]
mod dedup_before_split_tests;

#[cfg(test)]
#[path = "pinyin/borrowed_key_plan_tests.rs"]
mod borrowed_key_plan_tests;

#[cfg(test)]
#[path = "pinyin/borrowed_key_groups_tests.rs"]
mod borrowed_key_groups_tests;

#[cfg(test)]
#[path = "pinyin/result_key_reuse_tests.rs"]
mod result_key_reuse_tests;

#[cfg(test)]
#[path = "pinyin/lattice_span_key_plan_tests.rs"]
mod lattice_span_key_plan_tests;

#[cfg(test)]
#[path = "pinyin/aggregate_page_reuse_tests.rs"]
mod aggregate_page_reuse_tests;

#[cfg(test)]
#[path = "pinyin/per_key_unbounded_slot_tests.rs"]
mod per_key_unbounded_slot_tests;

#[cfg(test)]
#[path = "pinyin/word_key_plan_tests.rs"]
mod word_key_plan_tests;

#[cfg(test)]
#[path = "pinyin/jianpin_inline_page_tests.rs"]
mod jianpin_inline_page_tests;

#[cfg(test)]
#[path = "pinyin/mixed_jianpin_filter_tests.rs"]
mod mixed_jianpin_filter_tests;

#[cfg(test)]
#[path = "pinyin/longer_overflow_page_tests.rs"]
mod longer_overflow_page_tests;
