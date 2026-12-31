//! `E` and `M` modes and the mixed emoji / kaomoji rows (emoji_query.cpp:59-140, kaomoji_query.cpp). Shuangpin also queries the code normalised to quanpin.
//!
//! 混排（26 键和九宫格）用 `query_mixed_*` / `query_*_readings`：行带上目录里的关键词，混排按关键词把它接在描绘的那个候选词后面。九宫格的数字串没有唯一的拼音，按几种可能的读法依次查。

use std::borrow::Cow;
use std::path::Path;

use rusqlite::Connection;

use super::database::{lock, open_local_database};
use super::LocalQueryResult;
use crate::diagnostics;
use crate::shuangpin::query::normalize_input;
use crate::shuangpin::ShuangpinProfile;
use crate::types::{CandidateSource, SchemeType, WordItem};

pub const MODE_RESULT_LIMIT: usize = 10;
/// 混排时每组（emoji、颜文字）最多留几行接不上任何候选词的行，它们排在列表末尾。
pub const MIXED_RESULT_LIMIT: usize = 3;
/// 混排时每种读法最多取几行：编码与读法完全相同的排在前面，再按目录顺序。行要靠关键词接到候选词后面，取得太少会漏掉候选里那个词的 emoji（`ji` 有两百多行，🐔 按目录顺序排在九十几位），取得太多又拖慢每次按键。
pub const MIXED_FETCH_PER_READING: usize = 16;
/// 混排时每组最多取几行，各种读法合计。不超过 64，混排去重用一个 `u64` 记每组的去留。
pub const MIXED_FETCH_LIMIT: usize = 48;

/// 混排的一行 emoji 或颜文字，带着它在目录里的关键词（`emoji.keywords` / `kaomoji_catalog.keywords`，空格分隔，中文词在前）。
#[derive(Debug, Clone, PartialEq, Default)]
pub struct ExpressiveRow {
    pub item: WordItem,
    pub keywords: String,
}

/// The one difference between the two files of the reference: the table, the source and the diagnostics.
struct Catalog {
    sql: &'static str,
    /// 混排用的语句：取回文字、命中的两列编码（emoji 只有 `key`，第二列为空）和目录里的关键词；编码与读法完全相同的在前，再按目录顺序。不带 `LIMIT`，由调用方核对编码后取够为止。
    mixed_sql: &'static str,
    /// 资源里没有目录表（`emoji` / `kaomoji_catalog`）时退回的语句：同样的行，关键词为空，混排时都接不上候选词，排在末尾。
    mixed_sql_without_keywords: &'static str,
    source: CandidateSource,
    unavailable: &'static str,
    query_failed: &'static str,
}

const EMOJI: Catalog = Catalog {
    sql: "SELECT emoji,sort_order FROM emoji_pinyin WHERE key>=?1 AND key<?2 ORDER BY sort_order LIMIT ?3",
    mixed_sql: "SELECT p.emoji,p.key,'',COALESCE(e.keywords,'') FROM emoji_pinyin p LEFT JOIN emoji e ON e.emoji=p.emoji WHERE p.key>=?1 AND p.key<?2 ORDER BY p.key<>?1,p.sort_order",
    mixed_sql_without_keywords: "SELECT emoji,key,'','' FROM emoji_pinyin WHERE key>=?1 AND key<?2 ORDER BY key<>?1,sort_order",
    source: CandidateSource::Emoji,
    unavailable: diagnostics::EMOJI_UNAVAILABLE,
    query_failed: diagnostics::EMOJI_QUERY_FAILED,
};

const KAOMOJI: Catalog = Catalog {
    sql: "SELECT kaomoji,sort_order FROM kaomoji WHERE (pinyin>=?1 AND pinyin<?2) OR (jianpin>=?1 AND jianpin<?2) ORDER BY sort_order LIMIT ?3",
    mixed_sql: "SELECT k.kaomoji,k.pinyin,k.jianpin,COALESCE(c.keywords,'') FROM kaomoji k LEFT JOIN kaomoji_catalog c ON c.kaomoji=k.kaomoji WHERE (k.pinyin>=?1 AND k.pinyin<?2) OR (k.jianpin>=?1 AND k.jianpin<?2) ORDER BY k.pinyin<>?1 AND k.jianpin<>?1,k.sort_order",
    mixed_sql_without_keywords: "SELECT kaomoji,pinyin,jianpin,'' FROM kaomoji WHERE (pinyin>=?1 AND pinyin<?2) OR (jianpin>=?1 AND jianpin<?2) ORDER BY pinyin<>?1 AND jianpin<>?1,sort_order",
    source: CandidateSource::Kaomoji,
    unavailable: diagnostics::KAOMOJI_UNAVAILABLE,
    query_failed: diagnostics::KAOMOJI_QUERY_FAILED,
};

struct QueryPrefixes<'a> {
    lower: &'a str,
    normalized: Option<String>,
}

impl<'a> QueryPrefixes<'a> {
    fn new(lower: &'a str, scheme: SchemeType, profile: &ShuangpinProfile) -> Self {
        let normalized = if scheme == SchemeType::Shuangpin {
            let quanpin = normalize_input(lower, profile);
            (!quanpin.is_empty() && quanpin != lower).then_some(quanpin)
        } else {
            None
        };
        Self { lower, normalized }
    }

    fn len(&self) -> usize {
        1 + usize::from(self.normalized.is_some())
    }

    fn iter(&self) -> impl Iterator<Item = &str> + Clone {
        std::iter::once(self.lower).chain(self.normalized.iter().map(String::as_str))
    }
}

pub fn query_emoji(
    code: &str,
    scheme: SchemeType,
    others_db: &Path,
    limit: usize,
    profile: &ShuangpinProfile,
) -> LocalQueryResult {
    query(&EMOJI, code, scheme, others_db, limit, profile)
}

pub fn query_kaomoji(
    code: &str,
    scheme: SchemeType,
    others_db: &Path,
    limit: usize,
    profile: &ShuangpinProfile,
) -> LocalQueryResult {
    query(&KAOMOJI, code, scheme, others_db, limit, profile)
}

/// 26 键混排：按输入码查 emoji（双拼另查归一成全拼的码），见 `query_readings`。输入码只收字母和 `'`，双拼方案使用分号键时还收作为 `ing` 韵母的 `;`。
pub fn query_mixed_emoji(
    code: &str,
    scheme: SchemeType,
    others_db: &Path,
    profile: &ShuangpinProfile,
) -> Vec<ExpressiveRow> {
    query_mixed(&EMOJI, code, scheme, others_db, profile)
}

/// 26 键混排：按输入码查颜文字，见 `query_mixed_emoji`。
pub fn query_mixed_kaomoji(
    code: &str,
    scheme: SchemeType,
    others_db: &Path,
    profile: &ShuangpinProfile,
) -> Vec<ExpressiveRow> {
    query_mixed(&KAOMOJI, code, scheme, others_db, profile)
}

fn query_mixed(
    catalog: &Catalog,
    code: &str,
    scheme: SchemeType,
    others_db: &Path,
    profile: &ShuangpinProfile,
) -> Vec<ExpressiveRow> {
    if code.is_empty()
        || !code.bytes().all(|byte| {
            byte.is_ascii_alphabetic()
                || byte == b'\''
                || (byte == b';' && scheme == SchemeType::Shuangpin && profile.uses_semicolon_key())
        })
    {
        return Vec::new();
    }
    let lower = if code
        .bytes()
        .all(|byte| byte.is_ascii_lowercase() || byte == b'\'')
    {
        Cow::Borrowed(code)
    } else {
        Cow::Owned(code.to_ascii_lowercase())
    };
    // 热路径缓存：混排表情/颜文字目录只读，查询结果按 (库路径, 目录, 输入) 缓存，
    // 避免每个按键重复打开 others 库；结果与 accept 恒真、单输入码一一对应。
    use std::collections::HashMap;
    use std::sync::{Mutex, OnceLock};
    static MIXED_CACHE: OnceLock<Mutex<HashMap<(std::path::PathBuf, CandidateSource, String), Vec<ExpressiveRow>>>> = OnceLock::new();
    let key = (others_db.to_path_buf(), catalog.source, format!("{:?}:{}", scheme, lower));
    if let Some(rows) = MIXED_CACHE.get_or_init(|| Mutex::new(HashMap::new())).lock().ok().and_then(|m| m.get(&key).cloned()) {
        return rows;
    }
    let prefixes = QueryPrefixes::new(lower.as_ref(), scheme, profile);
    let rows = query_readings(catalog, prefixes.iter(), others_db, &|_| true);
    if let Ok(mut map) = MIXED_CACHE.get_or_init(|| Mutex::new(HashMap::new())).lock() {
        if map.len() < 1024 { map.insert(key, rows.clone()); }
    }
    rows
}

/// 九宫格混排：依次按 `readings`（小写全拼，可能性高的在前）查 emoji，见 `query_readings`。
pub fn query_emoji_readings(
    readings: &[String],
    others_db: &Path,
    accept: &dyn Fn(&str) -> bool,
) -> Vec<ExpressiveRow> {
    query_readings(
        &EMOJI,
        readings.iter().map(String::as_str),
        others_db,
        accept,
    )
}

/// 九宫格混排：依次按 `readings` 查颜文字，见 `query_readings`。
pub fn query_kaomoji_readings(
    readings: &[String],
    others_db: &Path,
    accept: &dyn Fn(&str) -> bool,
) -> Vec<ExpressiveRow> {
    query_readings(
        &KAOMOJI,
        readings.iter().map(String::as_str),
        others_db,
        accept,
    )
}

/// 读法逐个查，每种读法内编码与读法完全相同的在前、再按目录顺序；命中的编码（emoji 的 `key`，颜文字的 `pinyin` 或 `jianpin`）以这个读法开头、并且通过 `accept`，这一行才算。每种读法最多 `MIXED_FETCH_PER_READING` 行，跨读法按文字去重，合计取够 `MIXED_FETCH_LIMIT` 行就不再查。行的 `pinyin` 是命中的读法，权重从行数往下数。混排不报诊断：资源打不开或查询失败时只是没有这些行。
fn query_readings<'a, I>(
    catalog: &Catalog,
    readings: I,
    others_db: &Path,
    accept: &dyn Fn(&str) -> bool,
) -> Vec<ExpressiveRow>
where
    I: IntoIterator<Item = &'a str> + Clone,
{
    if readings.clone().into_iter().next().is_none() {
        return Vec::new();
    }
    let Some(database) = open_local_database(others_db) else {
        return Vec::new();
    };
    let connection = lock(&database);
    let mut entries = match read_readings(
        &connection,
        catalog.mixed_sql,
        readings.clone(),
        accept,
        catalog.source,
    ) {
        Ok(entries) => entries,
        // 目录表缺失只是接不上候选词，行照样给；其他失败由退回的语句再报一次，同样没有行。
        Err(_) => read_readings(
            &connection,
            catalog.mixed_sql_without_keywords,
            readings,
            accept,
            catalog.source,
        )
        .unwrap_or_default(),
    };
    let count = entries.len();
    for (index, row) in entries.iter_mut().enumerate() {
        row.item.weight = (count - index) as i64;
    }
    entries
}

fn read_readings<'a, I>(
    connection: &Connection,
    sql: &str,
    readings: I,
    accept: &dyn Fn(&str) -> bool,
    source: CandidateSource,
) -> rusqlite::Result<Vec<ExpressiveRow>>
where
    I: IntoIterator<Item = &'a str>,
{
    let mut statement = connection.prepare_cached(sql)?;
    let mut entries: Vec<ExpressiveRow> = Vec::new();
    for reading in readings {
        let upper_bound = prefix_upper_bound(reading);
        let mut rows = statement.query(rusqlite::params![reading, upper_bound])?;
        let mut taken = 0;
        while let Some(row) = rows.next()? {
            let Some(text) = row.get::<_, Option<String>>(0)? else {
                continue;
            };
            // `OR` 的另一列可能才是命中的那一列，两列各自核对。
            let mut matched = false;
            for column in 1..=2 {
                let key = row.get::<_, Option<String>>(column)?.unwrap_or_default();
                if key.starts_with(reading) && accept(&key) {
                    matched = true;
                    break;
                }
            }
            if !matched
                || entries
                    .iter()
                    .any(|entry: &ExpressiveRow| entry.item.word == text)
            {
                continue;
            }
            let keywords = row.get::<_, Option<String>>(3)?.unwrap_or_default();
            if entries.is_empty() {
                entries.reserve_exact(MIXED_FETCH_PER_READING);
            }
            entries.push(ExpressiveRow {
                item: WordItem::new(reading, text, 0, source, ""),
                keywords,
            });
            if entries.len() == MIXED_FETCH_LIMIT {
                return Ok(entries);
            }
            taken += 1;
            if taken == MIXED_FETCH_PER_READING {
                break;
            }
        }
    }
    Ok(entries)
}

fn query(
    catalog: &Catalog,
    code: &str,
    scheme: SchemeType,
    others_db: &Path,
    limit: usize,
    profile: &ShuangpinProfile,
) -> LocalQueryResult {
    if code.is_empty()
        || limit == 0
        || !code
            .bytes()
            .all(|byte| byte.is_ascii_alphabetic() || byte == b'\'')
    {
        return LocalQueryResult::default();
    }
    let lower = code.to_ascii_lowercase();
    let prefixes = QueryPrefixes::new(&lower, scheme, profile);
    let Some(database) = open_local_database(others_db) else {
        return LocalQueryResult::failure(catalog.unavailable);
    };
    let entries = match read(
        &lock(&database),
        catalog.sql,
        prefixes.iter(),
        prefixes.len(),
        limit,
    ) {
        Ok(entries) => entries,
        // Reported without SQLite's text, which could name the path or the typed code (emoji_query.cpp:98-127).
        Err(_) => return LocalQueryResult::failure(catalog.query_failed),
    };
    let count = entries.len().min(limit);
    let candidates = entries
        .into_iter()
        .take(count)
        .enumerate()
        .map(|(index, (text, _))| {
            WordItem::new(
                lower.clone(),
                text,
                (count - index) as i64,
                catalog.source,
                "",
            )
        })
        .collect();
    LocalQueryResult {
        candidates,
        diagnostic: None,
    }
}

/// Every prefix's rows, the first occurrence of a text kept, then stably ordered by `sort_order` so the raw and normalised shuangpin matches interleave in catalog order.
fn read<'a, I>(
    connection: &Connection,
    sql: &str,
    prefixes: I,
    prefix_count: usize,
    limit: usize,
) -> rusqlite::Result<Vec<(String, i64)>>
where
    I: IntoIterator<Item = &'a str>,
{
    let mut statement = connection.prepare_cached(sql)?;
    let capacity = limit.saturating_mul(prefix_count);
    let mut entries = Vec::new();
    for prefix in prefixes {
        let upper_bound = prefix_upper_bound(prefix);
        let rows = statement.query_map(
            rusqlite::params![prefix, upper_bound, super::sql_limit(limit)],
            |row| {
                Ok((
                    row.get::<_, Option<String>>(0)?,
                    row.get::<_, Option<i64>>(1)?,
                ))
            },
        )?;
        for row in rows {
            if let (Some(text), sort_order) = row? {
                // The result page is deliberately small (normally ten rows, at most one
                // page per spelling). Scanning the collected rows avoids allocating a
                // second owned copy of every emoji/kaomoji just to deduplicate it.
                if !entries.iter().any(|(entry, _)| entry == &text) {
                    if entries.is_empty() {
                        entries.reserve_exact(capacity);
                    }
                    entries.push((text, sort_order.unwrap_or(0)));
                }
            }
        }
    }
    entries.sort_by_key(|(_, sort_order)| *sort_order);
    Ok(entries)
}

fn prefix_upper_bound(prefix: &str) -> String {
    let mut upper_bound = String::with_capacity(prefix.len() + 1);
    upper_bound.push_str(prefix);
    upper_bound.push('\x7f');
    upper_bound
}

#[cfg(test)]
fn contains_text(entries: &[(String, i64)], text: &str) -> bool {
    entries.iter().any(|(entry, _)| entry == text)
}


