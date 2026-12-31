//! 把用户确认的新词按各版五笔单字全码取码，并与回放日志一起保存。

use rusqlite::{params, Connection, TransactionBehavior};
use std::path::Path;

use super::journal::{ensure_user_database, open_dictionary_for_writing, tombstone_sql};
use super::ranking::MANAGED_WEIGHT_CEILING;
use super::replay::attach;
use crate::assets;
use crate::error::Result;
use crate::paths::RuntimePaths;
use crate::types::{PersonalDictionaryKind, WubiPhrasePlacement, WubiProfileKind};
use crate::wubi::code::{character_prefix, phrase_code};

/// 自动生成的词不挤占已有同码候选；显式调频仍由原来的学习规则负责。
const MAX_INITIAL_WEIGHT: i64 = 9;
/// `Top`（置顶）档在同码没有任何行时给的初始权重，与手动加词的默认同级。
const TOP_NEW_WORD_WEIGHT: i64 = 10;
/// 本模块在回放日志上用的 attach 别名；每个连接独立 attach，与 `learn` 共用同名不冲突。
const JOURNAL_ALIAS: &str = "wubi_phrase_journal";

fn prefix(connection: &Connection, table: &str, character: char, length: usize) -> Option<String> {
    character_prefix(connection, table, character, length)
}

/// 学的是哪几版：86 和 98 总是一起学；新世纪只在当前方案就是新世纪时学，日志里的 `wubixsj` 行只出自主动选了它的用户（更早的版本不认识这个种类，见 `docs/data-formats.md` §6.2）。
fn learned_kinds(profile: WubiProfileKind) -> &'static [PersonalDictionaryKind] {
    match profile {
        WubiProfileKind::Wubi86 | WubiProfileKind::Wubi98 => {
            &[PersonalDictionaryKind::Wubi, PersonalDictionaryKind::Wubi98]
        }
        WubiProfileKind::WubiXsj => &ALL_KINDS,
    }
}

/// 三版五笔；删除时都要查，因为用户可能在新世纪方案下学过词后又换回 86/98。
const ALL_KINDS: [PersonalDictionaryKind; 3] = [
    PersonalDictionaryKind::Wubi,
    PersonalDictionaryKind::Wubi98,
    PersonalDictionaryKind::WubiXsj,
];

/// 只补缺失词，不覆盖已有编码、权重或删除决定。`profile` 是会话当前的五笔版本，决定学不学新世纪（[`learned_kinds`]）；`placement` 决定初始权重档（[`MAX_INITIAL_WEIGHT`] 沉底 / [`TOP_NEW_WORD_WEIGHT`] 与同码已有行最大权重 + 1 置顶）。返回是否改变了工作词库。
pub(crate) fn learn(
    paths: &RuntimePaths,
    word: &str,
    profile: WubiProfileKind,
    placement: WubiPhrasePlacement,
) -> Result<bool> {
    if word.chars().count() < 2 || !word.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c)) {
        return Ok(false);
    }
    let mut connection = open_dictionary_for_writing(&paths.dictionary(assets::MAIN_DICTIONARY))?;
    let mut entries = Vec::new();
    for &kind in learned_kinds(profile) {
        let table = kind.wubi_table().expect("五笔表");
        let exists: bool = connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1)",
            [table],
            |row| row.get(0),
        )?;
        if !exists {
            continue;
        }
        if let Some(Ok(code)) = phrase_code(word, |c, length| prefix(&connection, table, c, length))
        {
            entries.push((kind, table, code));
        }
    }
    if entries.is_empty() {
        return Ok(false);
    }
    let journal = paths.user(assets::USER_JOURNAL);
    ensure_user_database(&journal)?;
    attach(&connection, &journal, "wubi_phrase_journal")?;
    let transaction = connection.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut changed = false;
    for (kind, table, code) in entries {
        let existing: bool = transaction.query_row(
            &format!("SELECT EXISTS(SELECT 1 FROM {table} WHERE value=?1)"),
            [word],
            |row| row.get(0),
        )?;
        let deleted: bool = transaction.query_row(
            "SELECT EXISTS(SELECT 1 FROM wubi_phrase_journal.user_dictionary_operations WHERE dictionary=?1 AND value=?2 AND operation='delete')",
            (kind.journal_name(), word),
            |row| row.get(0),
        )?;
        if existing || deleted {
            continue;
        }
        let weight = match placement {
            WubiPhrasePlacement::Bottom => {
                let minimum: Option<i64> = transaction.query_row(
                    &format!("SELECT MIN(weight) FROM {table} WHERE key=?1"),
                    [&code],
                    |row| row.get(0),
                )?;
                minimum.map_or(MAX_INITIAL_WEIGHT, |minimum| {
                    minimum.saturating_sub(1).clamp(0, MAX_INITIAL_WEIGHT)
                })
            }
            // 置顶：各表独立取同码已有行的最大权重 + 1，只管入库这一次，之后照常参与调频（不是永远浮顶）。
            WubiPhrasePlacement::Top => {
                let maximum: Option<i64> = transaction.query_row(
                    &format!("SELECT MAX(weight) FROM {table} WHERE key=?1"),
                    [&code],
                    |row| row.get(0),
                )?;
                maximum.map_or(TOP_NEW_WORD_WEIGHT, |maximum| {
                    maximum.saturating_add(1).min(MANAGED_WEIGHT_CEILING)
                })
            }
        };
        transaction.execute(
            &format!("INSERT INTO {table}(key,value,weight) VALUES(?1,?2,?3)"),
            params![code, word, weight],
        )?;
        transaction.execute(
            "INSERT INTO wubi_phrase_journal.user_dictionary_operations(dictionary,key,value,operation,weight,display,user_inserted,updated_at) VALUES(?1,?2,?3,'upsert',?4,'',1,min(max(unixepoch(),COALESCE((SELECT reset_floor FROM wubi_phrase_journal.learning_sync_clock WHERE singleton=1),0)+1),1099511627776)) ON CONFLICT(dictionary,key,value) DO UPDATE SET operation='upsert',weight=excluded.weight,user_inserted=1,updated_at=min(max(excluded.updated_at,min(updated_at,1099511627776)+1),1099511627776)",
            params![kind.journal_name(), code, word, weight],
        )?;
        changed = true;
    }
    transaction.commit()?;
    Ok(changed)
}

/// 对称删除已学的五笔词：三版（[`ALL_KINDS`]）里除 `keep` 外的版本，按各自码表独立推导四码，仅当日志里有该码的学词 upsert 行时删行并写墓碑，所以没学过新世纪的用户不会因删除多出 `wubixsj` 日志行；推导失败的版本本来也学不进，直接跳过。返回删除的行数。`profile` 保留在接口里但不决定删哪版：换过方案的用户在任何一版学过的词都要删干净。词库与日志在同一个事务里提交（与 [`learn`] 同一模式）。
pub(crate) fn delete_other_learned_kinds(
    main_db: &Path,
    user_db: &Path,
    keep: PersonalDictionaryKind,
    _profile: WubiProfileKind,
    word: &str,
) -> Result<usize> {
    let mut connection = open_dictionary_for_writing(main_db)?;
    ensure_user_database(user_db)?;
    attach(&connection, user_db, JOURNAL_ALIAS)?;
    let transaction = connection.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut removed = 0;
    for &kind in &ALL_KINDS {
        if kind == keep {
            continue;
        }
        let table = kind.wubi_table().expect("五笔表");
        let exists: bool = transaction.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1)",
            [table],
            |row| row.get(0),
        )?;
        if !exists {
            continue;
        }
        let Some(Ok(code)) = phrase_code(word, |c, length| prefix(&transaction, table, c, length))
        else {
            continue;
        };
        // 只动日志里有 `learn` 写入的 upsert 行的版本：随包的原生词即使在另一版里推导码恰好等于它的原生码，也不是学来的，不能连带删除。
        let learned: bool = transaction.query_row(
            &format!("SELECT EXISTS(SELECT 1 FROM {JOURNAL_ALIAS}.user_dictionary_operations WHERE dictionary=?1 AND key=?2 AND value=?3 AND operation='upsert' AND user_inserted=1)"),
            params![kind.journal_name(), code, word],
            |row| row.get(0),
        )?;
        if !learned {
            continue;
        }
        let deleted = transaction.execute(
            &format!("DELETE FROM {table} WHERE key=?1 AND value=?2"),
            params![code, word],
        )?;
        removed += deleted;
        transaction.execute(
            &tombstone_sql(JOURNAL_ALIAS),
            params![kind.journal_name(), code, word],
        )?;
    }
    transaction.commit()?;
    Ok(removed)
}


