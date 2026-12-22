//! SQLite access to the working dictionaries: the pinyin tables of `msime-pinyin.db` (quanpin.md §9), `msime-english.db` with its glosses and the custom translations sidecar (schemes-lang.md §4, data-formats.md §5, §10, §11), and the reading lookup `hanzi_to_pinyin` the import path uses. Every statement goes through `prepare_cached`; weights are `i64`.

pub mod english;
#[cfg(any(test, feature = "test-support"))]
pub(crate) mod fixtures;
pub mod hanzi;
pub mod nextword;
pub mod pinyin;
pub mod prefix_index;
pub mod qj_index;

use rusqlite::types::ValueRef;
use rusqlite::Row;

/// 运行时只读词典索引后端：优先青简 `.qj`（零拷贝 mmap + 音节区间收窄），缺失或损坏时回退旧 IDXM v1。
pub enum PinyinIndex {
    Qj(qj_index::QjIndex),
    Idxm(prefix_index::PrefixIndex),
}

impl PinyinIndex {
    pub fn load(dict_path: &std::path::Path) -> Option<Self> {
        if let Some(index) = qj_index::QjIndex::load(&dict_path.with_file_name(crate::assets::PINYIN_QJ)) {
            return Some(Self::Qj(index));
        }
        prefix_index::PrefixIndex::load(&dict_path.with_file_name(crate::assets::PINYIN_INDEX)).map(Self::Idxm)
    }

    pub fn exact(&self, key: &str) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.exact(key),
            Self::Idxm(index) => index.exact(key),
        }
    }

    pub fn jp_exact(&self, code: &str) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.jp_exact(code),
            Self::Idxm(index) => index.jp_exact(code),
        }
    }

    pub(crate) fn prefix_rows(&self, prefix: &str) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.prefix_rows(prefix),
            Self::Idxm(index) => index.prefix_rows(prefix),
        }
    }

    #[allow(dead_code)]
    pub fn key_prefix(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.key_prefix(prefix, limit),
            Self::Idxm(index) => index.key_prefix(prefix, limit),
        }
    }

    /// 统一音节模式查询：`.qj` 走 SyllablePattern；旧 IDXM 回退用等价音节数过滤，保持同一语义。
    pub fn query_syllable_pattern(&self, pattern: &qj_index::SyllablePattern) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.query_pattern(pattern),
            Self::Idxm(index) => {
                let mut rows = match pattern.filter {
                    qj_index::SyllableCountFilter::SingleSyllable => {
                        index.initial_prefix(&pattern.prefix, pattern.limit)
                    }
                    qj_index::SyllableCountFilter::Exactly(n)
                    | qj_index::SyllableCountFilter::AtLeast(n) => {
                        let take = pattern.limit.saturating_add(pattern.exclude_keys.len());
                        index.key_prefix_in_syllables(&pattern.prefix, n, take)
                    }
                };
                rows.retain(|row| !pattern.exclude_keys.iter().any(|k| k == &row.key));
                rows.truncate(pattern.limit);
                rows
            }
        }
    }

    pub fn key_prefix_in_syllables(&self, prefix: &str, syllable_count: usize, limit: usize) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.key_prefix_in_syllables(prefix, syllable_count, limit),
            Self::Idxm(index) => index.key_prefix_in_syllables(prefix, syllable_count, limit),
        }
    }

    pub fn initial_prefix(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        match self {
            Self::Qj(index) => index.initial_prefix(prefix, limit),
            Self::Idxm(index) => index.initial_prefix(prefix, limit),
        }
    }

    pub fn contains_single_char(&self, han: &str) -> bool {
        match self {
            Self::Qj(index) => index.contains_single_char(han),
            Self::Idxm(index) => index.contains_single_char(han),
        }
    }

    pub fn lookup_exact_paths(&self, paths: &[Vec<String>], limit: usize) -> Option<Vec<DictRow>> {
        match self {
            Self::Qj(index) => index.lookup_exact_paths(paths, limit),
            Self::Idxm(_) => None,
        }
    }

    pub fn find_weight(&self, key: &str, value: &str) -> Option<i64> {
        match self {
            Self::Qj(index) => index.find_weight(key, value),
            Self::Idxm(index) => index.find_weight(key, value),
        }
    }
}

/// One dictionary row.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DictRow {
    pub key: String,
    pub value: String,
    pub weight: i64,
}

/// A `LIMIT` bind. The reference bound an `int`, and callers that want everything pass `usize::MAX` where it passed `INT_MAX`.
fn sql_limit(limit: usize) -> i64 {
    limit.min(i32::MAX as usize) as i64
}

/// `sqlite3_column_text` semantics: NULL reads as empty. The shipped tables hold UTF-8, and a stray invalid byte is replaced rather than dropping the row.
fn column_text(row: &Row<'_>, index: usize) -> rusqlite::Result<String> {
    Ok(match row.get_ref(index)? {
        ValueRef::Null => String::new(),
        ValueRef::Text(bytes) | ValueRef::Blob(bytes) => {
            String::from_utf8_lossy(bytes).into_owned()
        }
        ValueRef::Integer(value) => value.to_string(),
        ValueRef::Real(value) => value.to_string(),
    })
}

/// `sqlite3_column_int64` semantics for the weight columns: NULL reads as 0 and a REAL is truncated. Every shipped weight is an INTEGER; this only keeps a hand-edited row from ending the result early.
fn column_i64(row: &Row<'_>, index: usize) -> rusqlite::Result<i64> {
    Ok(match row.get_ref(index)? {
        ValueRef::Integer(value) => value,
        ValueRef::Real(value) => value as i64,
        ValueRef::Null => 0,
        ValueRef::Text(bytes) | ValueRef::Blob(bytes) => std::str::from_utf8(bytes)
            .ok()
            .and_then(|text| text.trim().parse().ok())
            .unwrap_or(0),
    })
}
