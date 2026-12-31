//! `hanzi_to_pinyin`, the reading lookup the dictionary import uses (bridge.cpp:239-305, 735-776). Bridge-local logic in the C++; it reads the working `msime-pinyin.db` directly.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::fmt::Write;
use std::num::NonZeroUsize;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::time::Duration;

use lru::LruCache;
use rusqlite::types::ValueRef;
use rusqlite::{params_from_iter, Connection, OpenFlags};

use super::column_text;

/// The longest text the bridge looks up (bridge.cpp:750).
const MAXIMUM_CHARACTERS: usize = 128;
const HANZI_CACHE_CAPACITY: usize = 8;

type HanziReadings = HashMap<String, String>;

static HANZI_CACHE: OnceLock<Mutex<LruCache<PathBuf, Arc<HanziReadings>>>> = OnceLock::new();

/// The highest-weighted key whose value is exactly `text`, over every `tbl_<len>_<c>`; failing that, each character's first key from the single-character tables joined with `'`. Empty unless `text` is 1..=128 Han characters and every one has a reading. Never errors. The per-character map is built once per database path for the process.
pub fn hanzi_to_pinyin(main_db: &Path, text: &str) -> String {
    let length = text.chars().count();
    if length == 0 || length > MAXIMUM_CHARACTERS || !text.chars().all(is_bridge_han) {
        return String::new();
    }
    let Some(connection) = open(main_db) else {
        return String::new();
    };
    let exact = exact_hanzi_pinyin(&connection, text, length);
    if !exact.is_empty() {
        return exact;
    }
    let singles = cached_single_hanzi_map(&connection, main_db);
    let Some(readings) = collect_single_hanzi_readings(text, &singles) else {
        return String::new();
    };
    readings.join("'")
}

/// 联系人等整批姓名共用一次词库连接；同长度姓名按有界参数批量查整词，结果与逐条查询相同。
pub fn hanzi_to_pinyin_batch(main_db: &Path, texts: &[&str]) -> Vec<String> {
    const BATCH_SIZE: usize = 500;
    let mut readings = vec![String::new(); texts.len()];
    let mut by_length: BTreeMap<usize, Vec<usize>> = BTreeMap::new();
    for (index, text) in texts.iter().enumerate() {
        let length = text.chars().count();
        if (1..=MAXIMUM_CHARACTERS).contains(&length) && text.chars().all(is_bridge_han) {
            by_length.entry(length).or_default().push(index);
        }
    }
    if by_length.is_empty() {
        return readings;
    }
    let valid_indexes: Vec<usize> = by_length.values().flatten().copied().collect();
    let Some(connection) = open(main_db) else {
        return readings;
    };

    for (length, indexes) in by_length {
        for chunk in indexes.chunks(BATCH_SIZE) {
            let mut unresolved: HashMap<&str, Vec<usize>> = HashMap::new();
            for &index in chunk {
                unresolved.entry(texts[index]).or_default().push(index);
            }
            for initial in b'a'..=b'z' {
                if unresolved.is_empty() {
                    break;
                }
                let names: Vec<&str> = unresolved.keys().copied().collect();
                let placeholders = vec!["?"; names.len()].join(",");
                let sql = format!(
                    "SELECT \"value\", \"key\" FROM \"tbl_{length}_{}\" WHERE \"value\" IN ({placeholders}) ORDER BY \"weight\" DESC, \"key\" ASC",
                    initial as char
                );
                let Ok(mut statement) = connection.prepare_cached(&sql) else {
                    continue;
                };
                let Ok(mut rows) = statement.query(params_from_iter(names)) else {
                    continue;
                };
                let mut seen = HashSet::new();
                while let Ok(Some(row)) = rows.next() {
                    let Ok(value) = column_text(row, 0) else {
                        continue;
                    };
                    if !seen.insert(value.clone()) {
                        continue;
                    }
                    if matches!(row.get_ref(1), Ok(ValueRef::Null)) {
                        continue;
                    }
                    let Ok(key) = column_text(row, 1) else {
                        continue;
                    };
                    if let Some(indices) = unresolved.remove(value.as_str()) {
                        for index in indices {
                            readings[index] = key.clone();
                        }
                    }
                }
            }
        }
    }

    if valid_indexes
        .iter()
        .all(|&index| !readings[index].is_empty())
    {
        return readings;
    }
    let singles = cached_single_hanzi_map(&connection, main_db);
    for index in valid_indexes {
        if readings[index].is_empty() {
            if let Some(parts) = collect_single_hanzi_readings(texts[index], &singles) {
                readings[index] = parts.join("'");
            }
        }
    }
    readings
}

fn collect_single_hanzi_readings<'a>(
    text: &str,
    singles: &'a HanziReadings,
) -> Option<Vec<&'a str>> {
    let mut buffer = [0; 4];
    for character in text.chars() {
        if !singles.contains_key(character.encode_utf8(&mut buffer) as &str) {
            return None;
        }
    }
    let mut readings = Vec::with_capacity(text.chars().count());
    let mut buffer = [0; 4];
    for character in text.chars() {
        let reading = singles
            .get(character.encode_utf8(&mut buffer) as &str)
            .expect("单字读音已在预检中确认");
        readings.push(reading.as_str());
    }
    Some(readings)
}

/// The bridge's own Han ranges (bridge.cpp:143-148). Narrower than `text::is_han`: no U+3007 and nothing past U+2FA1F, and the import path keeps rejecting those.
fn is_bridge_han(character: char) -> bool {
    matches!(character as u32, 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x2FA1F)
}

fn open(path: &Path) -> Option<Connection> {
    // An empty path is a missing file; SQLite would open a private temporary database for it.
    if path.as_os_str().is_empty() {
        return None;
    }
    let path = crate::paths::sqlite_read_only_path_no_follow(path).ok()?;
    let connection = Connection::open_with_flags(
        &path,
        OpenFlags::SQLITE_OPEN_READ_ONLY
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_FULL_MUTEX,
    )
    .ok()?;
    // bridge.cpp:749-753 set no busy timeout, so SQLite's default of none applied: a locked dictionary answers empty at once rather than stalling each word of a validation batch for rusqlite's default 5 s.
    connection.busy_timeout(Duration::ZERO).ok()?;
    Some(connection)
}

/// bridge.cpp:285-305. The table is `tbl_<len>_<c>` written out for every letter, not `quanpin_table`, so past seven characters no table exists and the per-character path answers; tables that fail to prepare (`i`, `u`, `v`) are skipped.
fn exact_hanzi_pinyin(connection: &Connection, word: &str, length: usize) -> String {
    for initial in b'a'..=b'z' {
        let sql = exact_hanzi_sql(length, initial);
        let Ok(mut statement) = connection.prepare_cached(&sql) else {
            continue;
        };
        let Ok(mut rows) = statement.query((word,)) else {
            continue;
        };
        if let Ok(Some(row)) = rows.next() {
            // A NULL key falls through to the next table (bridge.cpp:296-301).
            if !matches!(row.get_ref(0), Ok(ValueRef::Null)) {
                if let Ok(key) = column_text(row, 0) {
                    return key;
                }
            }
        }
    }
    String::new()
}

fn exact_hanzi_sql(length: usize, initial: u8) -> String {
    const PREFIX: &str = "SELECT \"key\" FROM \"tbl_";
    const SUFFIX: &str = "\" WHERE \"value\"=?1 ORDER BY \"weight\" DESC, \"key\" ASC LIMIT 1";
    let mut digits = 1;
    let mut value = length;
    while value >= 10 {
        digits += 1;
        value /= 10;
    }
    let mut sql = String::with_capacity(PREFIX.len() + digits + 2 + SUFFIX.len());
    sql.push_str(PREFIX);
    write!(&mut sql, "{length}").expect("writing to a String cannot fail");
    sql.push('_');
    sql.push(initial as char);
    sql.push_str(SUFFIX);
    sql
}

/// Walks all single-character tables, heaviest first, keeping the first key per character (bridge.cpp:239-256). The flag is false when a table could not be read because the file was busy, so the partial map is used once but not cached.
fn single_hanzi_map(connection: &Connection) -> (HanziReadings, bool) {
    let busy = |error: &rusqlite::Error| {
        matches!(
            error.sqlite_error_code(),
            Some(rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked)
        )
    };
    let mut complete = true;
    let mut result = HanziReadings::new();
    for initial in b'a'..=b'z' {
        let sql = single_hanzi_sql(initial);
        let mut statement = match connection.prepare_cached(&sql) {
            Ok(statement) => statement,
            Err(error) => {
                complete &= !busy(&error);
                continue;
            }
        };
        let mut rows = match statement.query(()) {
            Ok(rows) => rows,
            Err(error) => {
                complete &= !busy(&error);
                continue;
            }
        };
        while let Ok(Some(row)) = rows.next() {
            let null = |index| matches!(row.get_ref(index), Ok(ValueRef::Null));
            if null(0) || null(1) {
                continue;
            }
            let (Ok(key), Ok(value)) = (column_text(row, 0), column_text(row, 1)) else {
                break;
            };
            result.entry(value).or_insert(key);
        }
    }
    (result, complete)
}

fn single_hanzi_sql(initial: u8) -> String {
    const PREFIX: &str = "SELECT \"key\", \"value\" FROM \"tbl_1_";
    const SUFFIX: &str = "\" ORDER BY \"weight\" DESC, \"key\" ASC";
    let mut sql = String::with_capacity(PREFIX.len() + 1 + SUFFIX.len());
    sql.push_str(PREFIX);
    sql.push(initial as char);
    sql.push_str(SUFFIX);
    sql
}

/// The single-character scan walks about twenty thousand rows with no index to sort by, and the personal dictionary validation calls this once per word for up to a thousand words, so the map is built once per dictionary path (bridge.cpp:257-284). Keyed by path because two sessions may point at different dictionaries. It is built outside the lock: two callers arriving together may both scan, the first to finish wins, and no caller waits behind another's scan.
fn cached_single_hanzi_map(connection: &Connection, path: &Path) -> Arc<HanziReadings> {
    let cache = HANZI_CACHE.get_or_init(|| {
        Mutex::new(LruCache::new(
            NonZeroUsize::new(HANZI_CACHE_CAPACITY).unwrap(),
        ))
    });
    if let Some(found) = cache
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .get(path)
    {
        return Arc::clone(found);
    }
    let (built, complete) = single_hanzi_map(connection);
    let built = Arc::new(built);
    // With no busy timeout (bridge.cpp parity) a scan that met a writer's lock is partial; keeping it would answer empty for the rest of the process.
    if !complete {
        return built;
    }
    let mut cache = cache.lock().unwrap_or_else(PoisonError::into_inner);
    if let Some(found) = cache.get(path) {
        return Arc::clone(found);
    }
    cache.put(path.to_path_buf(), built);
    Arc::clone(cache.get(path).expect("inserted hanzi cache entry"))
}


