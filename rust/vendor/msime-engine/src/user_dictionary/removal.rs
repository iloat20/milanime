//! Deletion and the other single-row writers (user-dictionary.md §9): each attaches the journal to the dictionary connection and commits both in one transaction.

use std::path::Path;

use rusqlite::{params, Connection, TransactionBehavior};

use super::journal::{
    ensure_user_database, open_dictionary_for_writing, record_user_insert, tombstone_sql,
    MISSING_ROW, UNSTORABLE_ENTRY,
};
use super::ngram_store::{delete_personal_ngram_word, flush_journal, forget_journal_rows};
use super::replay::attach;
use crate::dictionary::english::ensure_english_schema;
use crate::error::{EngineError, Result};
use crate::types::PersonalDictionaryKind;

const JOURNAL_ALIAS: &str = "candidate_journal";
const MAX_LEARNED_ENGLISH_WORD_LENGTH: usize = 64;

/// The dictionary connection with the journal attached as `candidate_journal`, the journal's schema already applied by `ensure_user_database`.
///
/// 日志是 WAL 时（iOS 以外）同一个事务只在每个文件内原子：崩溃可能留下日志里有墓碑、词库里的行还在，下一次回放才删掉，不会反过来，见 `journal::prefer_write_ahead_log`。
fn open_with_journal(dictionary: &Path, user_db: &Path) -> Result<Connection> {
    let connection = open_dictionary_for_writing(dictionary)?;
    if user_db.to_str().is_none() {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    attach(&connection, user_db, JOURNAL_ALIAS)?;
    Ok(connection)
}

/// Delete the row and journal a tombstone; pinyin also unpins the word everywhere and drops it from the personal n-gram tables (J:1103-1174). Deleting a row that is not in the working dictionary fails and writes nothing.
pub fn delete_dictionary_candidate(
    main_db: &Path,
    user_db: &Path,
    kind: PersonalDictionaryKind,
    key: &str,
    value: &str,
) -> Result<()> {
    if key.is_empty() || value.is_empty() {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    let table = match kind {
        PersonalDictionaryKind::Pinyin => super::journal::pinyin_table(key),
        PersonalDictionaryKind::Wubi
        | PersonalDictionaryKind::Wubi98
        | PersonalDictionaryKind::WubiXsj => kind.wubi_table().map(str::to_owned),
        PersonalDictionaryKind::English => Some("english_words".to_owned()),
        // 粤语词没有工作表；候选窗不对粤语行开放删除（`is_editable_source`）。
        PersonalDictionaryKind::QuickPhrase | PersonalDictionaryKind::Cantonese => None,
    }
    .ok_or_else(|| EngineError::invalid(UNSTORABLE_ENTRY))?;
    let pinyin = kind == PersonalDictionaryKind::Pinyin;
    // Initialize the journal before attaching it; every operation owns its connections.
    ensure_user_database(user_db)?;
    // The deletion below has to see the personal context still queued in memory, or it would be written back later.
    if pinyin {
        flush_journal(user_db)?;
    }
    let mut connection = open_with_journal(main_db, user_db)?;
    let transaction = connection.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let columns = if kind == PersonalDictionaryKind::English {
        "word=?1 AND display=?2"
    } else {
        "key=?1 AND value=?2"
    };
    let deleted = transaction.execute(
        &format!("DELETE FROM main.\"{table}\" WHERE {columns}"),
        params![key, value],
    )?;
    if deleted == 0 {
        return Err(EngineError::failed(MISSING_ROW));
    }
    transaction.execute(
        &tombstone_sql(JOURNAL_ALIAS),
        params![kind.journal_name(), key, value],
    )?;
    let mut removed_context = Vec::new();
    if pinyin {
        // A removed word is no longer pinned anywhere.
        transaction.execute(
            &format!("DELETE FROM {JOURNAL_ALIAS}.pinned_candidates WHERE value=?1"),
            params![value],
        )?;
        // A removed word should not keep steering sentences through the context it was typed in.
        removed_context = delete_personal_ngram_word(&transaction, JOURNAL_ALIAS, value)?;
    }
    transaction.commit()?;
    if pinyin {
        forget_journal_rows(user_db, &removed_context);
    }
    Ok(())
}

/// 把回车原样上屏的英文词（1 到 64 个 ASCII 字母）按 `weight` 学进英文词库，并在日志里记一条用户插入；已经认识的词什么也不做、照样算成功（J:1212-1246）。全小写的输入在词库已有这个词的另一种大小写写法（ETF、USB、Figma）时也算认识：小写多半只是没按 Shift，另学一份小写会让候选里同时出现 `ETF` 和 `etf`。
pub fn learn_entered_english_word(
    english_db: &Path,
    user_db: &Path,
    display: &str,
    weight: i64,
) -> Result<()> {
    if display.is_empty()
        || display.len() > MAX_LEARNED_ENGLISH_WORD_LENGTH
        || !display.bytes().all(|byte| byte.is_ascii_alphabetic())
    {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    let word = display.to_ascii_lowercase();
    let weight = weight.max(0);
    ensure_english_schema(english_db)?;
    let connection = open_dictionary_for_writing(english_db)?;
    if display == word {
        let cased: bool = connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM english_words WHERE word=?1 AND display<>?1)",
            params![word],
            |row| row.get(0),
        )?;
        if cased {
            return Ok(());
        }
    }
    let inserted = connection.execute(
        "INSERT OR IGNORE INTO english_words(word,display,weight) VALUES(?1,?2,?3)",
        params![word, display, weight],
    )?;
    if inserted == 0 {
        return Ok(());
    }
    if let Err(error) = record_user_insert(
        user_db,
        PersonalDictionaryKind::English,
        &word,
        display,
        weight,
        display,
    ) {
        // Do not leave an entry that cannot survive a dictionary upgrade. The journal error is what the caller reports; a failed clean-up leaves the word usable until the next upgrade drops it.
        let _ = connection.execute(
            "DELETE FROM english_words WHERE word=?1 AND display=?2",
            params![word, display],
        );
        return Err(error);
    }
    Ok(())
}


