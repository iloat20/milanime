//! `J` mode, super jianpin (jianpin_query.cpp:138-219): one letter per syllable initial, shuangpin keys mapped back to their initials.

use std::path::Path;

use rusqlite::Connection;

use super::database::{lock, open_local_database};
use super::LocalQueryResult;
use crate::diagnostics;
use crate::format;
use crate::shuangpin::ShuangpinProfile;
use crate::types::{CandidateSource, SchemeType, WordItem};

/// 24 for a single letter, else 100.
pub fn result_limit(code: &str) -> usize {
    if code.len() == 1 {
        24
    } else {
        100
    }
}

/// Database rows with `pinyin` = the joined expanded initials and `canonical_pinyin` = the dictionary key.
pub fn query_jianpin(
    code: &str,
    scheme: SchemeType,
    main_db: &Path,
    limit: usize,
    profile: &ShuangpinProfile,
) -> LocalQueryResult {
    if limit == 0 {
        return LocalQueryResult::default();
    }
    let Some(initials) = expand_code(code, scheme, profile) else {
        return LocalQueryResult::default();
    };
    let Some(table) = format::build_table_name(&initials) else {
        return LocalQueryResult::default();
    };
    let Some(database) = open_local_database(main_db) else {
        return LocalQueryResult::failure(diagnostics::SUPER_JIANPIN_UNAVAILABLE);
    };
    // A shuangpin key can expand to zh/ch/sh, but `jp` keeps only first letters, so Xiaohe `nu` (n'sh) and `ns` (n's) both select `jp = 'ns'`. Rows are filtered by their full initials after an oversized scan (jianpin_query.cpp:122-129, 188-189).
    let filter_initials = scheme == SchemeType::Shuangpin;
    let scan_limit = if filter_initials {
        limit.saturating_mul(32).max(512)
    } else {
        limit
    };
    let rows = read(
        &lock(&database),
        &table,
        &initials,
        scan_limit,
        limit,
        filter_initials,
    );
    match rows {
        Ok(candidates) => LocalQueryResult {
            candidates,
            diagnostic: None,
        },
        // A missing table included: the reference prepared the statement and reported any failure (jianpin_query.cpp:190-195).
        Err(_) => LocalQueryResult::failure(diagnostics::SUPER_JIANPIN_QUERY_FAILED),
    }
}

/// The ranking and fixed-position context for a jianpin code: the joined expanded initials.
pub fn jianpin_ranking_context(
    code: &str,
    scheme: SchemeType,
    profile: &ShuangpinProfile,
) -> String {
    expand_code(code, scheme, profile)
        .map(|initials| initials.join("'"))
        .unwrap_or_default()
}

/// One initial per letter, uppercase folded; `None` for an empty code or any non-letter.
fn expand_code(code: &str, scheme: SchemeType, profile: &ShuangpinProfile) -> Option<Vec<String>> {
    if code.is_empty() || !code.bytes().all(|byte| byte.is_ascii_alphabetic()) {
        return None;
    }
    Some(
        code.bytes()
            .map(|byte| {
                let key = byte.to_ascii_lowercase();
                if scheme == SchemeType::Shuangpin {
                    if let Some((initial, _)) = profile
                        .initials
                        .iter()
                        .find(|(_, mapped)| mapped.as_bytes() == [key])
                    {
                        return (*initial).to_owned();
                    }
                }
                char::from(key).to_string()
            })
            .collect(),
    )
}

fn read(
    connection: &Connection,
    table: &str,
    initials: &[String],
    scan_limit: usize,
    limit: usize,
    filter_initials: bool,
) -> rusqlite::Result<Vec<WordItem>> {
    let sql = jianpin_sql(table);
    let jianpin: String = initials
        .iter()
        .filter_map(|initial| initial.get(..1))
        .collect();
    let matched_code = initials.join("'");
    let mut statement = connection.prepare_cached(&sql)?;
    let mut rows = statement.query(rusqlite::params![jianpin, super::sql_limit(scan_limit)])?;
    let mut candidates = Vec::new();
    while let Some(row) = rows.next()? {
        let Some(value) = row.get::<_, Option<String>>(1)? else {
            continue;
        };
        let canonical = row.get::<_, Option<String>>(0)?.unwrap_or_default();
        if filter_initials && !key_matches_initials(&canonical, initials) {
            continue;
        }
        if candidates.capacity() == 0 {
            candidates.reserve_exact(limit);
        }
        candidates.push(WordItem::new(
            matched_code.clone(),
            value,
            row.get::<_, Option<i64>>(2)?.unwrap_or(0),
            CandidateSource::Database,
            canonical,
        ));
        if candidates.len() >= limit {
            break;
        }
    }
    Ok(candidates)
}

fn jianpin_sql(table: &str) -> String {
    let mut sql = String::with_capacity(table.len() + 83);
    sql.push_str("SELECT \"key\",\"value\",\"weight\" FROM \"");
    sql.push_str(table);
    sql.push_str("\" WHERE \"jp\"=?1 ORDER BY \"weight\" DESC LIMIT ?2");
    sql
}

fn key_matches_initials(key: &str, initials: &[String]) -> bool {
    let mut syllables = key.split('\'');
    initials.iter().all(|initial| {
        syllables
            .next()
            .is_some_and(|syllable| syllable_initial(syllable) == initial)
    }) && syllables.next().is_none()
}

fn syllable_initial(syllable: &str) -> &str {
    match syllable.get(..2) {
        Some(prefix @ ("zh" | "ch" | "sh")) => prefix,
        _ => syllable.get(..1).unwrap_or(""),
    }
}


