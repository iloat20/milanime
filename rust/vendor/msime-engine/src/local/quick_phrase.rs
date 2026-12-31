//! `K` mode (quick_phrase_query.cpp:46-98). The table is really named `quick_parases`.

use std::path::Path;

use rusqlite::Connection;

use super::database::{lock, open_local_database};
use super::LocalQueryResult;
use crate::diagnostics;
use crate::types::{CandidateSource, QuickPhraseEntry, WordItem};

mod expansion;
pub use expansion::{expand_quick_phrase, QuickPhraseExpansion};

pub const RESULT_LIMIT: usize = 100;
/// 宿主短语表最多保留的行数，多出的按启用顺序丢弃。
// 覆盖宿主允许同时启用的 16 个包，每包至多 2,000 行。
pub const TABLE_LIMIT: usize = 32_000;
/// 宿主短语的编码长度上限。
pub const KEY_LIMIT: usize = 32;
/// 宿主短语文本的 UTF-16 长度上限，与 Windows 候选管道的文本字段一致（`CandidateTextMaxLength`）。
pub const TEXT_UTF16_LIMIT: usize = 199;

const SQL: &str = "SELECT key,value,weight FROM quick_parases WHERE key>=?1 AND key<?2 ORDER BY weight DESC,key,value LIMIT ?3";
const EXACT_SQL: &str =
    "SELECT key,value,weight FROM quick_parases WHERE key=?1 ORDER BY weight DESC,value LIMIT ?2";

/// `SELECT key,value,weight FROM quick_parases WHERE key>=?1 AND key<?2 ORDER BY weight DESC,key,value LIMIT ?3`, upper bound `prefix + "\x7f"`; QuickPhrase rows.
pub fn query_quick_phrases(prefix: &str, main_db: &Path) -> LocalQueryResult {
    query_quick_phrases_with_limit(prefix, main_db, RESULT_LIMIT)
}

/// `query_quick_phrases` with the reference's explicit limit; zero answers nothing.
pub fn query_quick_phrases_with_limit(
    prefix: &str,
    main_db: &Path,
    limit: usize,
) -> LocalQueryResult {
    if prefix.is_empty() || !prefix.bytes().all(|byte| byte.is_ascii_lowercase()) || limit == 0 {
        return LocalQueryResult::default();
    }
    let Some(database) = open_local_database(main_db) else {
        return LocalQueryResult::failure(diagnostics::QUICK_PHRASE_UNAVAILABLE);
    };
    let upper_bound = prefix_upper_bound(prefix);
    let rows = read(
        &lock(&database),
        SQL,
        rusqlite::params![prefix, upper_bound, super::sql_limit(limit)],
        limit,
    );
    match rows {
        Ok(candidates) => LocalQueryResult {
            candidates,
            diagnostic: None,
        },
        // A corrupt or schema-less file is reported without SQLite's text, which could name the path or the typed code (quick_phrase_query.cpp:78-96).
        Err(_) => LocalQueryResult::failure(diagnostics::QUICK_PHRASE_QUERY_FAILED),
    }
}

/// 普通组字追加的快捷短语：只取编码恰好是 `code` 的行，先是数据库行（按权重），再接上编码相同的宿主短语行，文本重复的跳过，总数不超过 `RESULT_LIMIT`。K 模式按前缀列出整张表，普通组字若也按前缀匹配，`x`、`p` 这类单个字母就会把以它开头的短语全部带进普通候选。`table` 必须先经过 [`usable_quick_phrase_table`]。
pub fn query_exact_quick_phrases(
    code: &str,
    main_db: &Path,
    table: &[QuickPhraseEntry],
) -> LocalQueryResult {
    if code.is_empty() || !code.bytes().all(|byte| byte.is_ascii_lowercase()) {
        return LocalQueryResult::default();
    }
    // 热路径缓存：内置 quick_parases 是随词典发布的只读表（当前词典 8 行），
    // 每个按键重复打开 SQLite 并加锁会耗 3–4ms。按 (db, code) 缓存精确查询结果；
    // 仅缓存成功结果，损坏/缺表时仍每次走原路径给出诊断。
    let database = {
        use std::collections::HashMap;
        use std::sync::{Mutex, OnceLock};
        static CACHE: OnceLock<Mutex<HashMap<(std::path::PathBuf, String), Vec<WordItem>>>> = OnceLock::new();
        let key = (main_db.to_path_buf(), code.to_string());
        let cached = CACHE.get_or_init(|| Mutex::new(HashMap::new())).lock().ok()
            .and_then(|m| m.get(&key).cloned());
        if let Some(candidates) = cached {
            LocalQueryResult { candidates, diagnostic: None }
        } else {
            match open_local_database(main_db) {
                None => LocalQueryResult::failure(diagnostics::QUICK_PHRASE_UNAVAILABLE),
                Some(database) => match read(
                    &lock(&database),
                    EXACT_SQL,
                    rusqlite::params![code, super::sql_limit(RESULT_LIMIT)],
                    RESULT_LIMIT,
                ) {
                    Ok(candidates) => {
                        if let Ok(mut map) = CACHE.get_or_init(|| Mutex::new(HashMap::new())).lock() {
                            if map.len() < 512 { map.insert(key, candidates.clone()); }
                        }
                        LocalQueryResult { candidates, diagnostic: None }
                    }
                    Err(_) => LocalQueryResult::failure(diagnostics::QUICK_PHRASE_QUERY_FAILED),
                }
            }
        }
    };
    // 宿主短语表按编码排好序，编码相同的行连在一起；只把这一段交给前缀合并，结果就是精确匹配。
    let start = table.partition_point(|entry| entry.key.as_str() < code);
    let end = start + table[start..].partition_point(|entry| entry.key == code);
    merge_quick_phrases(code, database, &table[start..end])
}

fn read<P: rusqlite::Params>(
    connection: &Connection,
    sql: &str,
    params: P,
    limit: usize,
) -> rusqlite::Result<Vec<WordItem>> {
    let mut statement = connection.prepare_cached(sql)?;
    let rows = statement.query_map(params, |row| {
        Ok((
            row.get::<_, Option<String>>(0)?,
            row.get::<_, Option<String>>(1)?,
            row.get::<_, Option<i64>>(2)?,
        ))
    })?;
    let mut candidates = Vec::new();
    for row in rows {
        // A NULL key or value is skipped and a NULL weight reads as 0, as `sqlite3_column_*` did.
        if let (Some(key), Some(value), weight) = row? {
            if candidates.capacity() == 0 {
                candidates.reserve_exact(limit);
            }
            candidates.push(WordItem::new(
                key,
                value,
                weight.unwrap_or(0),
                CandidateSource::QuickPhrase,
                "",
            ));
        }
    }
    Ok(candidates)
}

/// 宿主短语表里 Engine 能用的行：编码是 1..=`KEY_LIMIT` 个小写字母，文本非空白、不超过 `TEXT_UTF16_LIMIT` 个 UTF-16 单元、不含控制字符；按启用顺序最多保留 `TABLE_LIMIT` 行，再按编码稳定排序，同一编码内保持启用顺序。
pub fn usable_quick_phrase_table(table: &[QuickPhraseEntry]) -> Vec<QuickPhraseEntry> {
    let mut usable = Vec::new();
    for entry in table
        .iter()
        .filter(|entry| usable_entry(entry))
        .take(TABLE_LIMIT)
    {
        if usable.capacity() == 0 {
            usable.reserve_exact(table.len().min(TABLE_LIMIT));
        }
        usable.push(entry.clone());
    }
    usable.sort_by(|a, b| a.key.cmp(&b.key));
    usable
}

fn usable_entry(entry: &QuickPhraseEntry) -> bool {
    (1..=KEY_LIMIT).contains(&entry.key.len())
        && entry.key.bytes().all(|byte| byte.is_ascii_lowercase())
        && !entry.text.trim().is_empty()
        && entry.text.encode_utf16().count() <= TEXT_UTF16_LIMIT
        && !entry.text.chars().any(char::is_control)
        && entry
            .position
            .is_none_or(|position| (1..=RESULT_LIMIT).contains(&usize::from(position)))
}

/// K 模式的结果：先是数据库行（内置与用户自己的，顺序不变），再接上编码以 `prefix` 开头的宿主短语行；文本已经出现过的跳过，总数不超过 `RESULT_LIMIT`。数据库不可用时照样给出宿主短语行，并保留原来的诊断。`table` 必须先经过 [`usable_quick_phrase_table`]。
pub fn merge_quick_phrases(
    prefix: &str,
    database: LocalQueryResult,
    table: &[QuickPhraseEntry],
) -> LocalQueryResult {
    if table.is_empty() || prefix.is_empty() || !prefix.bytes().all(|b| b.is_ascii_lowercase()) {
        return database;
    }
    let mut result = database;
    if result.candidates.len() >= RESULT_LIMIT {
        return result;
    }
    let start = table.partition_point(|entry| entry.key.as_str() < prefix);
    let (additions, additions_len) =
        unique_quick_phrase_indices(&result.candidates, table, start, prefix);
    for &index in &additions[..additions_len] {
        let entry = &table[index];
        result.candidates.push(WordItem::new(
            entry.key.clone(),
            entry.text.clone(),
            0,
            CandidateSource::QuickPhrase,
            "",
        ));
    }
    result
}

fn unique_quick_phrase_indices(
    existing: &[WordItem],
    table: &[QuickPhraseEntry],
    start: usize,
    prefix: &str,
) -> ([usize; RESULT_LIMIT], usize) {
    assert!(existing.len() < RESULT_LIMIT);
    let mut indices = [0usize; RESULT_LIMIT];
    let mut index_len = 0;
    let mut seen: [Option<&str>; RESULT_LIMIT] = [None; RESULT_LIMIT];
    let mut seen_len = 0;
    for candidate in existing {
        seen[seen_len] = Some(candidate.word.as_str());
        seen_len += 1;
    }
    for (offset, entry) in table[start..]
        .iter()
        .take_while(|entry| entry.key.starts_with(prefix))
        .enumerate()
    {
        if seen[..seen_len]
            .iter()
            .flatten()
            .any(|existing| *existing == entry.text)
        {
            continue;
        }
        seen[seen_len] = Some(entry.text.as_str());
        seen_len += 1;
        indices[index_len] = start + offset;
        index_len += 1;
        if existing.len() + index_len == RESULT_LIMIT {
            break;
        }
    }
    (indices, index_len)
}

fn prefix_upper_bound(prefix: &str) -> String {
    let mut result = String::with_capacity(prefix.len() + 1);
    result.push_str(prefix);
    result.push('\x7f');
    result
}


