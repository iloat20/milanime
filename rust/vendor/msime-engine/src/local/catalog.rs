//! The emoji, symbol and kaomoji catalog the host's picker pages through (api-contract §1c, bridge.cpp:1018-1137, 1237-1260). Errors deliberately carry no SQLite detail.

use std::collections::HashSet;
use std::path::Path;

use rusqlite::{Connection, Statement};

use super::database::open_read_only;
use crate::assets;
use crate::diagnostics;
use crate::error::{EngineError, Result};

pub const MAXIMUM_PAGE: usize = 4_096;
// 常见目录页很短时直接扫描已保留文本，避免每页创建临时哈希表。
const SMALL_CATALOG_DEDUP: usize = 64;

const KAOMOJI_CATEGORY: &str = "kaomoji";
const SYMBOLS_CATEGORY: &str = "symbols";

const KAOMOJI_SQL: &str = "SELECT kaomoji,'All',keywords FROM kaomoji_catalog WHERE (?1 = '' OR kaomoji LIKE ?2 OR keywords LIKE ?2) AND (?5 = '' OR ?5 = 'All') ORDER BY sort_order LIMIT ?3 OFFSET ?4";
const SYMBOLS_SQL: &str = "SELECT symbol,category,keywords FROM symbol_catalog WHERE (?1 = '' OR symbol LIKE ?2 OR category LIKE ?2 OR parent_category LIKE ?2 OR keywords LIKE ?2) AND (?5 = '' OR category = ?5) AND (?6 = '' OR COALESCE(NULLIF(parent_category,''),category) = ?6) ORDER BY sort_order LIMIT ?3 OFFSET ?4";
const EMOJI_SQL: &str = "SELECT emoji,category,keywords FROM emoji WHERE (?1 = '' OR category = ?1) AND (?2 = '' OR pinyin LIKE ?3 OR keywords LIKE ?3 OR emoji LIKE ?3) ORDER BY sort_order LIMIT ?4 OFFSET ?5";

const KAOMOJI_GROUPS_SQL: &str = "SELECT 'All' FROM kaomoji_catalog LIMIT 1";
const SYMBOLS_GROUPS_SQL: &str = "SELECT category FROM symbol_catalog WHERE category IS NOT NULL AND category != '' GROUP BY category ORDER BY MIN(sort_order), category";
const EMOJI_GROUPS_SQL: &str = "SELECT category FROM emoji WHERE category IS NOT NULL AND category != '' GROUP BY category ORDER BY MIN(sort_order), category";
const SYMBOL_PARENTS_SQL: &str = "SELECT COALESCE(NULLIF(parent_category,''),category) AS parent, category FROM symbol_catalog WHERE category IS NOT NULL AND category != '' GROUP BY parent, category ORDER BY MIN(sort_order), parent, category";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EmojiCatalogItem {
    pub text: String,
    pub annotation: String,
    pub group: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EmojiCatalogSlice {
    pub items: Vec<EmojiCatalogItem>,
    /// One past the last row scanned, skipped rows included.
    pub next_offset: usize,
    pub complete: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EmojiSymbolGroup {
    pub parent: String,
    pub title: String,
}

/// One page of `category` (`kaomoji`, `symbols`, or an emoji category) from `resources/msime-others.db`. `limit` is 1..=4096. With `deduplicate` the first occurrence of each text wins; without it rows with empty text (or empty group, except kaomoji) are skipped.
#[allow(clippy::too_many_arguments)]
pub fn read_emoji_catalog_slice(
    resources: &Path,
    search: &str,
    category: &str,
    group: &str,
    offset: usize,
    limit: usize,
    parent: &str,
    deduplicate: bool,
) -> Result<EmojiCatalogSlice> {
    let Some(sql_offset) = i64::try_from(offset)
        .ok()
        .filter(|_| (1..=MAXIMUM_PAGE).contains(&limit))
    else {
        return Err(EngineError::invalid(
            diagnostics::INVALID_EMOJI_CATALOG_PAGE,
        ));
    };
    let connection = open_catalog(resources)?;
    let kaomoji = category == KAOMOJI_CATEGORY;
    let symbols = category == SYMBOLS_CATEGORY;
    let sql = if kaomoji {
        KAOMOJI_SQL
    } else if symbols {
        SYMBOLS_SQL
    } else {
        EMOJI_SQL
    };
    let mut statement = prepare(&connection, sql)?;
    let pattern = search_pattern(search);
    let sql_limit = limit as i64;
    let bound = if kaomoji || symbols {
        bind(&mut statement, 1, search)
            .and_then(|()| bind(&mut statement, 2, &pattern))
            .and_then(|()| bind(&mut statement, 3, sql_limit))
            .and_then(|()| bind(&mut statement, 4, sql_offset))
            .and_then(|()| bind(&mut statement, 5, group))
            .and_then(|()| {
                if symbols {
                    bind(&mut statement, 6, parent)
                } else {
                    Ok(())
                }
            })
    } else {
        let selected_group = if group.is_empty() { category } else { group };
        bind(&mut statement, 1, selected_group)
            .and_then(|()| bind(&mut statement, 2, search))
            .and_then(|()| bind(&mut statement, 3, &pattern))
            .and_then(|()| bind(&mut statement, 4, sql_limit))
            .and_then(|()| bind(&mut statement, 5, sql_offset))
    };
    bound.map_err(|_| EngineError::failed(diagnostics::EMOJI_CATALOG_QUERY_REJECTED))?;

    let mut result = EmojiCatalogSlice {
        items: Vec::new(),
        next_offset: offset,
        complete: false,
    };
    let mut rows = statement.raw_query();
    loop {
        let row = match rows.next() {
            Ok(Some(row)) => row,
            Ok(None) => break,
            Err(_) => return Err(read_failed()),
        };
        // The returned cursor is fed back as the next page's SQL OFFSET, so it must stay representable as an i64 (bridge.cpp:1087-1088).
        if i64::try_from(result.next_offset + 1).is_err() {
            return Err(EngineError::invalid(
                diagnostics::INVALID_EMOJI_CATALOG_CURSOR,
            ));
        }
        result.next_offset += 1;
        let column = |index| {
            row.get::<_, Option<String>>(index)
                .map_err(|_| read_failed())
        };
        let (text, group, annotation) = (column(0)?, column(1)?, column(2)?);
        let blank = |value: &Option<String>| value.as_deref().is_none_or(str::is_empty);
        if !deduplicate && (blank(&text) || (!kaomoji && blank(&group))) {
            continue;
        }
        if let Some(text) = text {
            if result.items.capacity() == 0 {
                result.items.reserve_exact(limit);
            }
            result.items.push(EmojiCatalogItem {
                text,
                annotation: annotation.unwrap_or_default(),
                group: group.unwrap_or_default(),
            });
        }
    }
    if deduplicate {
        deduplicate_catalog_items(&mut result.items);
    }
    result.complete = result.next_offset - offset < limit;
    Ok(result)
}

fn deduplicate_catalog_items(items: &mut Vec<EmojiCatalogItem>) {
    if items.len() <= SMALL_CATALOG_DEDUP {
        let mut write = 0;
        for read in 0..items.len() {
            if items[..write]
                .iter()
                .any(|existing| existing.text == items[read].text)
            {
                continue;
            }
            if write != read {
                items.swap(write, read);
            }
            write += 1;
        }
        items.truncate(write);
        return;
    }
    // 借用文本计算重复项，释放集合后再原地压缩，避免移动时仍持有借用。
    let mut seen = HashSet::with_capacity(items.len());
    let duplicates = items
        .iter()
        .enumerate()
        .filter_map(|(index, item)| (!seen.insert(item.text.as_str())).then_some(index))
        .collect::<Vec<_>>();
    drop(seen);
    let mut duplicates = duplicates.into_iter().peekable();
    let mut write = 0;
    for read in 0..items.len() {
        if duplicates.peek() == Some(&read) {
            duplicates.next();
            continue;
        }
        if write != read {
            items.swap(write, read);
        }
        write += 1;
    }
    items.truncate(write);
}

fn search_pattern(search: &str) -> String {
    let mut pattern = String::with_capacity(search.len() + 2);
    pattern.push('%');
    pattern.push_str(search);
    pattern.push('%');
    pattern
}

/// The groups of a category in first-appearance order.
pub fn emoji_catalog_groups(resources: &Path, category: &str) -> Result<Vec<String>> {
    let sql = match category {
        KAOMOJI_CATEGORY => KAOMOJI_GROUPS_SQL,
        SYMBOLS_CATEGORY => SYMBOLS_GROUPS_SQL,
        _ => EMOJI_GROUPS_SQL,
    };
    let connection = open_catalog(resources)?;
    let mut statement = prepare(&connection, sql)?;
    let rows = statement
        .query_map([], |row| row.get::<_, Option<String>>(0))
        .map_err(|_| read_failed())?;
    let mut groups = Vec::new();
    for row in rows {
        if let Some(group) = row.map_err(|_| read_failed())? {
            groups.push(group);
        }
    }
    Ok(groups)
}

/// Symbol groups under their parent categories.
pub fn emoji_symbol_groups(resources: &Path) -> Result<Vec<EmojiSymbolGroup>> {
    let connection = open_catalog(resources)?;
    let mut statement = prepare(&connection, SYMBOL_PARENTS_SQL)?;
    let rows = statement
        .query_map([], |row| {
            Ok((
                row.get::<_, Option<String>>(0)?,
                row.get::<_, Option<String>>(1)?,
            ))
        })
        .map_err(|_| read_failed())?;
    let mut groups = Vec::new();
    for row in rows {
        if let (Some(parent), Some(title)) = row.map_err(|_| read_failed())? {
            groups.push(EmojiSymbolGroup { parent, title });
        }
    }
    Ok(groups)
}

/// A fresh read-only connection per call, as bridge.cpp:1024-1030 opened one. The picker's calls are not per keystroke, and a cached handle would keep reading a replaced or once-unreadable `msime-others.db` until the process restarts.
///
/// 比引擎新的 `msime-others.db`（`format::check_format_version`）报它自己的错误，只带文件名不带路径；读不出 schema 的文件照旧交给后面的查询报 `EMOJI_CATALOG_QUERY_UNAVAILABLE`。
fn open_catalog(resources: &Path) -> Result<Connection> {
    let connection = open_read_only(&resources.join(assets::OTHER_DICTIONARY))
        .map_err(|_| EngineError::failed(diagnostics::EMOJI_CATALOG_UNAVAILABLE))?;
    match crate::format::check_format_version(&connection, assets::OTHER_DICTIONARY) {
        Ok(_) | Err(EngineError::Sqlite(_)) => Ok(connection),
        Err(error) => Err(error),
    }
}

// SQLite's messages can expose resource paths or data, so every failure maps to a fixed message (bridge.cpp:1062).

fn prepare<'a>(connection: &'a Connection, sql: &str) -> Result<rusqlite::CachedStatement<'a>> {
    connection
        .prepare_cached(sql)
        .map_err(|_| EngineError::failed(diagnostics::EMOJI_CATALOG_QUERY_UNAVAILABLE))
}

fn bind(
    statement: &mut Statement<'_>,
    index: usize,
    value: impl rusqlite::ToSql,
) -> rusqlite::Result<()> {
    statement.raw_bind_parameter(index, value)
}

fn read_failed() -> EngineError {
    EngineError::failed(diagnostics::EMOJI_CATALOG_READ_FAILED)
}


