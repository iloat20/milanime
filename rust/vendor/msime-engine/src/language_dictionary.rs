//! The read-only dictionaries of the Cantonese, Zhuyin and Stroke schemes (`msime-cantonese.db`, `msime-zhuyin.db`, `msime-stroke.db`). They ship beside the resource set rather than inside it, so the engine opens one only when its scheme is activated and treats a missing or unknown file as the scheme being unavailable.
//!
//! dict-builder writes every file with `SCHEMA` and the metadata below; this module is the one definition of that contract.

use std::path::Path;

use rusqlite::{types::Type, Connection, OpenFlags, OptionalExtension};

use crate::diagnostics;
use crate::error::{EngineError, Result};

/// The schema version the engine reads. A file with any other `format_version` is refused.
pub const FORMAT_VERSION: u32 = 1;

/// The whole schema. `entries.key` is the syllables of an entry joined by a single space; in `msime-stroke.db` it is the character's stroke code (`hspnz` letters, no spaces).
pub const SCHEMA: &str = "\
CREATE TABLE metadata(name TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID;
CREATE TABLE syllables(syllable TEXT PRIMARY KEY) WITHOUT ROWID;
CREATE TABLE entries(key TEXT NOT NULL, text TEXT NOT NULL, weight INTEGER NOT NULL, PRIMARY KEY(key, text)) WITHOUT ROWID;
CREATE INDEX entries_by_key_weight ON entries(key, weight DESC);
";

/// `metadata` row holding `FORMAT_VERSION` as decimal text.
pub const METADATA_FORMAT_VERSION: &str = "format_version";
/// `metadata` row holding the commit of the source data the file was built from.
pub const METADATA_SOURCE_COMMIT: &str = "source_commit";
/// `metadata` row holding the SPDX identifier of the source data's licence.
pub const METADATA_LICENSE: &str = "license";

/// One row of `entries`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LanguageEntry {
    pub text: String,
    pub weight: i64,
}

/// An open language dictionary whose format version has been checked.
pub struct LanguageDictionary {
    connection: Connection,
}

/// Opens `path` read-only and checks its format version (`LANGUAGE_DICTIONARY_UNAVAILABLE`, `LANGUAGE_DICTIONARY_VERSION_UNSUPPORTED`); never creates the file.
pub fn open_read_only(path: &Path) -> Result<LanguageDictionary> {
    // An empty path would open a private temporary database rather than fail.
    if path.as_os_str().is_empty() {
        return Err(EngineError::failed(
            diagnostics::LANGUAGE_DICTIONARY_UNAVAILABLE,
        ));
    }
    let unavailable =
        |_: rusqlite::Error| EngineError::failed(diagnostics::LANGUAGE_DICTIONARY_UNAVAILABLE);
    // A shipped resource like the offline glosses (host/glosses.rs), not user data: no symlink policy on the parent path and no busy wait, since nothing writes the file.
    let path = crate::paths::sqlite_path_no_follow_allow_parent_symlinks(path)
        .map_err(|_| EngineError::failed(diagnostics::LANGUAGE_DICTIONARY_UNAVAILABLE))?;
    let connection = Connection::open_with_flags(
        &path,
        OpenFlags::SQLITE_OPEN_READ_ONLY
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_FULL_MUTEX,
    )
    .map_err(unavailable)?;
    connection
        .busy_timeout(std::time::Duration::ZERO)
        .map_err(unavailable)?;
    let dictionary = LanguageDictionary { connection };
    // SQLite opens lazily, so a file that is not a database first fails on this read.
    let version = dictionary
        .metadata(METADATA_FORMAT_VERSION)
        .map_err(|_| EngineError::failed(diagnostics::LANGUAGE_DICTIONARY_UNAVAILABLE))?;
    if version.as_deref() != Some(FORMAT_VERSION.to_string().as_str()) {
        return Err(EngineError::failed(
            diagnostics::LANGUAGE_DICTIONARY_VERSION_UNSUPPORTED,
        ));
    }
    Ok(dictionary)
}

impl LanguageDictionary {
    /// 按完整读音的后继音节范围查长词，再核对已上屏词的词面。返回长词的完整读音与原文。
    pub(crate) fn next_words(
        &self,
        key: &str,
        word: &str,
        limit: usize,
    ) -> Result<Vec<crate::dictionary::DictRow>> {
        if key.is_empty() || word.is_empty() || limit == 0 {
            return Ok(Vec::new());
        }
        let lower = format!("{key} ");
        let upper = format!("{key}!");
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        let mut statement = self.connection.prepare_cached(
            "SELECT MIN(key), text, MAX(weight) FROM entries
             WHERE key >= ?1 AND key < ?2 AND substr(text, 1, length(?3)) = ?3 AND text <> ?3
             GROUP BY text ORDER BY MAX(weight) DESC, text LIMIT ?4",
        )?;
        let rows = statement.query_map((&lower, &upper, word, limit), |row| {
            Ok(crate::dictionary::DictRow {
                key: row.get(0)?,
                value: row.get(1)?,
                weight: row.get(2)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// 浏览全部词条，或按编码前缀、词条文字筛选后分页；`instr` 按字面处理通配符。
    pub(crate) fn browse(
        &self,
        query: &str,
        offset: usize,
        limit: usize,
    ) -> Result<Vec<crate::dictionary::DictRow>> {
        let query = query.to_ascii_lowercase();
        let mut statement = self.connection.prepare_cached(
            "SELECT key,text,weight FROM entries WHERE ?1='' OR instr(key,?1)=1 OR instr(text,?1)>0 ORDER BY key,text LIMIT ?2 OFFSET ?3",
        )?;
        let rows = statement.query_map((query, limit as i64, offset as i64), |row| {
            Ok(crate::dictionary::DictRow {
                key: row.get(0)?,
                value: row.get(1)?,
                weight: row.get(2)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
    }

    /// The `metadata` value stored under `name`.
    pub fn metadata(&self, name: &str) -> Result<Option<String>> {
        Ok(self
            .connection
            .prepare_cached("SELECT value FROM metadata WHERE name = ?1")?
            .query_row((name,), |row| row.get(0))
            .optional()?)
    }

    /// The entries stored under exactly `key`, heaviest first and by text within a weight, at most `limit`.
    pub fn lookup(&self, key: &str, limit: usize) -> Result<Vec<LanguageEntry>> {
        let mut result = Vec::new();
        self.lookup_into(key, limit, &mut result)?;
        Ok(result)
    }

    /// 将精确键的查询结果写入已有缓冲，保留其中字符串的容量。
    pub fn lookup_into(
        &self,
        key: &str,
        limit: usize,
        result: &mut Vec<LanguageEntry>,
    ) -> Result<()> {
        let capacity = query_capacity(limit);
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        let mut statement = self.connection.prepare_cached(
            "SELECT text, weight FROM entries WHERE key = ?1 ORDER BY weight DESC, text ASC LIMIT ?2",
        )?;
        let mut length = 0;
        let mut rows = statement.query((key, limit))?;
        while let Some(row) = rows.next()? {
            let text = row.get_ref(0)?.as_str().map_err(|error| {
                rusqlite::Error::FromSqlConversionFailure(0, Type::Text, Box::new(error))
            })?;
            let weight = row.get(1)?;
            reserve_query_capacity(result, length, capacity);
            if let Some(entry) = result.get_mut(length) {
                entry.text.clear();
                entry.text.push_str(text);
                entry.weight = weight;
            } else {
                result.push(LanguageEntry {
                    text: text.to_owned(),
                    weight,
                });
            }
            length += 1;
        }
        result.truncate(length);
        Ok(())
    }

    /// `key` 下有没有 `text` 这一行。用 `lookup_into` 那条已经缓存的语句逐行比文字，不复制行：粤语选词上屏时调用，那条路有分配上限（`selecting_a_cantonese_candidate_does_not_clone_the_full_row`）。
    pub fn contains(&self, key: &str, text: &str) -> Result<bool> {
        let mut statement = self.connection.prepare_cached(
            "SELECT text, weight FROM entries WHERE key = ?1 ORDER BY weight DESC, text ASC LIMIT ?2",
        )?;
        let mut rows = statement.query((key, i64::MAX))?;
        while let Some(row) = rows.next()? {
            if row.get_ref(0)?.as_str().is_ok_and(|stored| stored == text) {
                return Ok(true);
            }
        }
        Ok(false)
    }

    /// Whether `syllable` is in the scheme's syllable inventory.
    pub fn has_syllable(&self, syllable: &str) -> Result<bool> {
        Ok(self
            .connection
            .prepare_cached("SELECT 1 FROM syllables WHERE syllable = ?1")?
            .exists((syllable,))?)
    }

    /// The whole syllable inventory, for a scheme that segments typed letters against it in memory.
    pub fn syllables(&self) -> Result<Vec<String>> {
        let mut statement = self
            .connection
            .prepare_cached("SELECT syllable FROM syllables")?;
        let rows = statement.query_map((), |row| row.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// The entries whose key completes the last syllable of `prefix`: the key starts with `prefix` and has no syllable boundary after it, so `nei h` finds `nei hou` but not `nei hou aa`. Each comes with its key, heaviest first and by text within a weight, at most `limit`.
    pub fn lookup_completions(
        &self,
        prefix: &str,
        limit: usize,
    ) -> Result<Vec<(String, LanguageEntry)>> {
        let mut result = Vec::new();
        self.lookup_completions_into(prefix, limit, &mut result)?;
        Ok(result)
    }

    /// 将补全查询结果写入已有缓冲，保留键和值字符串的容量。
    pub fn lookup_completions_into(
        &self,
        prefix: &str,
        limit: usize,
        result: &mut Vec<(String, LanguageEntry)>,
    ) -> Result<()> {
        let capacity = query_capacity(limit);
        // Keys are space-joined syllables, so every key starting with `prefix` sorts at or after it and before `prefix` with its last character incremented.
        let Some(upper) = completion_upper_bound(prefix) else {
            result.clear();
            return Ok(());
        };
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        let mut statement = self.connection.prepare_cached(
            "SELECT key, text, weight FROM entries WHERE key >= ?1 AND key < ?2 AND instr(substr(key, length(?1) + 1), ' ') = 0 ORDER BY weight DESC, text ASC LIMIT ?3",
        )?;
        let mut length = 0;
        let mut rows = statement.query((prefix, upper, limit))?;
        while let Some(row) = rows.next()? {
            let key = row.get_ref(0)?.as_str().map_err(|error| {
                rusqlite::Error::FromSqlConversionFailure(0, Type::Text, Box::new(error))
            })?;
            let text = row.get_ref(1)?.as_str().map_err(|error| {
                rusqlite::Error::FromSqlConversionFailure(1, Type::Text, Box::new(error))
            })?;
            let weight = row.get(2)?;
            reserve_query_capacity(result, length, capacity);
            if let Some((existing_key, entry)) = result.get_mut(length) {
                existing_key.clear();
                existing_key.push_str(key);
                entry.text.clear();
                entry.text.push_str(text);
                entry.weight = weight;
            } else {
                result.push((
                    key.to_owned(),
                    LanguageEntry {
                        text: text.to_owned(),
                        weight,
                    },
                ));
            }
            length += 1;
        }
        result.truncate(length);
        Ok(())
    }

    /// 键以 `prefix` 开头的全部词条的文字，不分先后、可能重复。九宫格的笔画筛选用它取「笔顺以这几笔开头的字」：键按前缀落在一段连续区间里，只扫这一段。
    pub fn texts_with_key_prefix(&self, prefix: &str) -> Result<Vec<String>> {
        let Some(upper) = completion_upper_bound(prefix) else {
            return Ok(Vec::new());
        };
        let mut statement = self
            .connection
            .prepare_cached("SELECT text FROM entries WHERE key >= ?1 AND key < ?2")?;
        let rows = statement.query_map((prefix, upper), |row| row.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// 匹配 `pattern` 的词条，`wildcard` 匹配任意非空格字符，其他字符按字面匹配。补全只匹配键前缀且余下部分不能有音节边界；精确匹配整个键。按权重降序、文字升序返回至多 `limit` 条。首个通配符前的字面前缀限制扫描范围，只有开头通配符需要整表过滤。
    pub fn lookup_pattern(
        &self,
        pattern: &str,
        wildcard: char,
        completions: bool,
        limit: usize,
    ) -> Result<Vec<(String, LanguageEntry)>> {
        if pattern.is_empty() {
            return Ok(Vec::new());
        }
        let mut result = Vec::new();
        self.lookup_pattern_into(pattern, wildcard, completions, limit, &mut result)?;
        Ok(result)
    }

    /// 将通配查询写入已有缓冲，复用键与文字的字符串容量；空模式清空结果。
    pub fn lookup_pattern_into(
        &self,
        pattern: &str,
        wildcard: char,
        completions: bool,
        limit: usize,
        result: &mut Vec<(String, LanguageEntry)>,
    ) -> Result<()> {
        if pattern.is_empty() {
            result.clear();
            return Ok(());
        }
        let glob = glob_pattern(pattern, wildcard, completions);
        let length = i64::try_from(pattern.chars().count()).unwrap_or(i64::MAX);
        let literal = pattern.split(wildcard).next().unwrap_or_default();
        let capacity = query_capacity(limit);
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        // 字面前缀为空（通配符打头）时没有可用的键范围，只能整表按 GLOB 过滤。
        match completion_upper_bound(literal) {
            Some(upper) => {
                let mut statement = self.connection.prepare_cached(
                    "SELECT key, text, weight FROM entries WHERE key >= ?1 AND key < ?2 AND key GLOB ?3 AND instr(substr(key, ?4 + 1), ' ') = 0 ORDER BY weight DESC, text ASC LIMIT ?5",
                )?;
                read_keyed_rows_into(
                    &mut statement.query((literal, upper, glob, length, limit))?,
                    result,
                    capacity,
                )?;
            }
            None => {
                let mut statement = self.connection.prepare_cached(
                    "SELECT key, text, weight FROM entries WHERE key GLOB ?1 AND instr(substr(key, ?2 + 1), ' ') = 0 ORDER BY weight DESC, text ASC LIMIT ?3",
                )?;
                read_keyed_rows_into(
                    &mut statement.query((glob, length, limit))?,
                    result,
                    capacity,
                )?;
            }
        }
        Ok(())
    }

    /// 键按位置逐段取自 `positions[i]`（以单个空格连接）的词条，各带自己的键；按权重从重到轻，再按文字、键排序，至多 `limit` 条。每个位置都只有一个读音时就是 `lookup` 对连接后的键查询，结果与它逐条相同。
    pub fn lookup_readings(
        &self,
        positions: &[&[String]],
        limit: usize,
    ) -> Result<Vec<(String, LanguageEntry)>> {
        let Some((first, rest)) = positions.split_first() else {
            return Ok(Vec::new());
        };
        if positions.iter().all(|readings| readings.len() == 1) {
            let key = join_single_readings(positions);
            let mut entries = self.lookup(&key, limit)?;
            if entries.len() <= 1 {
                return Ok(entries
                    .pop()
                    .map(|entry| vec![(key, entry)])
                    .unwrap_or_default());
            }
            let mut entries = entries.into_iter();
            let first = entries.next().expect("多结果查询至少有一条结果");
            let mut result = Vec::with_capacity(entries.len() + 1);
            result.push((key, first));
            for entry in entries {
                result.push((result[0].0.clone(), entry));
            }
            return Ok(result);
        }
        let mut result = Vec::new();
        if rest.is_empty() {
            let limit = i64::try_from(limit).unwrap_or(i64::MAX);
            let mut statement = self.connection.prepare_cached(
                "SELECT text, weight FROM entries WHERE key = ?1 ORDER BY weight DESC, text ASC LIMIT ?2",
            )?;
            for reading in first.iter() {
                let mut rows = statement.query((reading, limit))?;
                while let Some(row) = rows.next()? {
                    result.push((
                        reading.clone(),
                        LanguageEntry {
                            text: row.get(0)?,
                            weight: row.get(1)?,
                        },
                    ));
                }
            }
        } else {
            // 后面各位置拼成一个 GLOB，配合首个读音的键范围只扫以它开头的多音节词；不加 SQL `LIMIT`，因为 GLOB 只是粗筛，精确的校验在 Rust 里做，提前截断可能丢掉正确的行。
            let tail = readings_glob(rest);
            let mut statement = self.connection.prepare_cached(
                "SELECT key, text, weight FROM entries WHERE key >= ?1 AND key < ?2 AND key GLOB ?3",
            )?;
            let mut lower = String::new();
            let mut upper = String::new();
            let mut glob = String::new();
            for reading in first.iter() {
                // 每个首读音查询结束后复用范围与 GLOB 的存储，容量不足时再补足。
                lower.clear();
                lower.reserve_exact(reading.len() + 1);
                lower.push_str(reading);
                lower.push(' ');
                upper.clear();
                upper.reserve_exact(reading.len() + 1);
                upper.push_str(reading);
                upper.push('!');
                glob.clear();
                glob.reserve_exact(reading.len() * 2 + 1 + tail.len());
                push_glob_literal(&mut glob, reading);
                glob.push(' ');
                glob.push_str(&tail);
                let mut rows = statement.query((lower.as_str(), upper.as_str(), glob.as_str()))?;
                while let Some(row) = rows.next()? {
                    let key = row.get_ref(0)?.as_str().map_err(|error| {
                        rusqlite::Error::FromSqlConversionFailure(0, Type::Text, Box::new(error))
                    })?;
                    let text = row.get_ref(1)?.as_str().map_err(|error| {
                        rusqlite::Error::FromSqlConversionFailure(1, Type::Text, Box::new(error))
                    })?;
                    let weight = row.get(2)?;
                    if key_matches(key, positions) {
                        result.push((
                            key.to_owned(),
                            LanguageEntry {
                                text: text.to_owned(),
                                weight,
                            },
                        ));
                    }
                }
            }
        }
        result.sort_by(|(left_key, left), (right_key, right)| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.text.cmp(&right.text))
                .then_with(|| left_key.cmp(right_key))
        });
        result.truncate(limit);
        Ok(result)
    }
}

fn join_single_readings(positions: &[&[String]]) -> String {
    let capacity = positions
        .iter()
        .map(|readings| readings[0].len())
        .sum::<usize>()
        .saturating_add(positions.len().saturating_sub(1));
    let mut key = String::with_capacity(capacity);
    for (index, readings) in positions.iter().enumerate() {
        if index != 0 {
            key.push(' ');
        }
        key.push_str(&readings[0]);
    }
    key
}

/// `positions` 各位置的 GLOB，位置之间用空格。只有一个读音的位置按字面匹配；多个读音且字数相同时，逐个字符下标写出该下标上出现过的字符组成的字符类；字数不同、或字符类里会混进 GLOB 自己的 `]` `^` `-` 时退成任意字符，交给 `key_matches` 精确校验。
fn readings_glob(positions: &[&[String]]) -> String {
    let mut glob = String::new();
    for (index, readings) in positions.iter().enumerate() {
        if index > 0 {
            glob.push(' ');
        }
        if let [reading] = readings {
            push_glob_literal(&mut glob, reading);
            continue;
        }
        let lengths: Vec<usize> = readings
            .iter()
            .map(|reading| reading.chars().count())
            .collect();
        if lengths.windows(2).any(|pair| pair[0] != pair[1]) {
            glob.push('*');
            continue;
        }
        for position in 0..lengths.first().copied().unwrap_or_default() {
            let mut class: Vec<char> = readings
                .iter()
                .filter_map(|reading| reading.chars().nth(position))
                .collect();
            class.sort_unstable();
            class.dedup();
            match class.as_slice() {
                [only] => push_glob_literal(&mut glob, &only.to_string()),
                _ if class
                    .iter()
                    .any(|character| matches!(character, ']' | '^' | '-')) =>
                {
                    glob.push('?');
                }
                _ => {
                    glob.push('[');
                    glob.extend(class);
                    glob.push(']');
                }
            }
        }
    }
    glob
}

/// 按字面匹配 `text`：GLOB 的元字符写成只含它自己的字符类。
fn push_glob_literal(glob: &mut String, text: &str) {
    for character in text.chars() {
        match character {
            '*' | '?' | '[' => {
                glob.push('[');
                glob.push(character);
                glob.push(']');
            }
            _ => glob.push(character),
        }
    }
}

/// `key` 的每个音节是否都是对应位置允许的读音，且音节数与位置数相同。
pub(crate) fn key_matches(key: &str, positions: &[&[String]]) -> bool {
    let mut syllables = key.split(' ');
    positions.iter().all(|readings| {
        syllables
            .next()
            .is_some_and(|syllable| readings.iter().any(|reading| reading == syllable))
    }) && syllables.next().is_none()
}

/// `pattern` as a GLOB: the wildcard becomes `[^ ]`, so it never matches a syllable boundary, GLOB's own metacharacters are matched literally, and a pattern for completions ends in `*`.
fn glob_pattern(pattern: &str, wildcard: char, completions: bool) -> String {
    let mut glob = String::with_capacity(pattern.len() * 4 + 1);
    for character in pattern.chars() {
        match character {
            _ if character == wildcard => glob.push_str("[^ ]"),
            '*' | '?' | '[' => {
                glob.push('[');
                glob.push(character);
                glob.push(']');
            }
            _ => glob.push(character),
        }
    }
    if completions {
        glob.push('*');
    }
    glob
}

fn read_keyed_rows_into(
    rows: &mut rusqlite::Rows<'_>,
    result: &mut Vec<(String, LanguageEntry)>,
    capacity: Option<usize>,
) -> rusqlite::Result<()> {
    let mut length = 0;
    while let Some(row) = rows.next()? {
        let key = row.get_ref(0)?.as_str().map_err(|error| {
            rusqlite::Error::FromSqlConversionFailure(0, Type::Text, Box::new(error))
        })?;
        let text = row.get_ref(1)?.as_str().map_err(|error| {
            rusqlite::Error::FromSqlConversionFailure(1, Type::Text, Box::new(error))
        })?;
        let weight = row.get(2)?;
        reserve_query_capacity(result, length, capacity);
        if let Some((existing_key, entry)) = result.get_mut(length) {
            existing_key.clear();
            existing_key.push_str(key);
            entry.text.clear();
            entry.text.push_str(text);
            entry.weight = weight;
        } else {
            result.push((
                key.to_owned(),
                LanguageEntry {
                    text: text.to_owned(),
                    weight,
                },
            ));
        }
        length += 1;
    }
    result.truncate(length);
    Ok(())
}

fn reserve_query_capacity<T>(result: &mut Vec<T>, length: usize, capacity: Option<usize>) {
    if length == 0 && result.is_empty() && result.capacity() == 0 {
        if let Some(capacity) = capacity {
            result.reserve_exact(capacity);
        }
    }
}

fn completion_upper_bound(prefix: &str) -> Option<String> {
    let last = prefix.chars().next_back()?;
    let next = char::from_u32(u32::from(last) + 1)?;
    let head = &prefix[..prefix.len() - last.len_utf8()];
    let mut upper = String::with_capacity(head.len() + next.len_utf8());
    upper.push_str(head);
    upper.push(next);
    Some(upper)
}

fn query_capacity(limit: usize) -> Option<usize> {
    (limit < i32::MAX as usize).then_some(limit)
}


