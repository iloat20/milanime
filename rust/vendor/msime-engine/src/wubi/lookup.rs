//! 五笔查码：给一段汉字列出它在 86、98 和新世纪码表里的编码，供设置页的「五笔查码」使用。只读码表，不建会话、不碰用户数据；字根拆分没有授权数据，不在这里。

use std::path::Path;

use rusqlite::Connection;

use super::provider::open_read_only;
use crate::text::is_han;

/// 一次最多列出的不同汉字数。粘贴一整段文章时只看前面这些，结果里标出截断。
pub const MAX_LOOKUP_CHARACTERS: usize = 64;
/// 整段当作一个词去查的最大字数；更长的文字不会是码表里的词。
pub const MAX_LOOKUP_PHRASE_CHARACTERS: usize = 16;
/// 每个码表每项最多列出的编码数。
const MAX_CODES_PER_TABLE: i64 = 8;

/// 同一个词在码表里的全部编码：短码在前，同样长的按权重。`GROUP BY` 把同一编码的重复行并成一行。
const CODES_SQL_86: &str = "SELECT \"key\" FROM wubi86 WHERE \"value\" = ?1 GROUP BY \"key\" ORDER BY length(\"key\") ASC, max(\"weight\") DESC, \"key\" ASC LIMIT ?2";
/// 与 `CODES_SQL_86` 相同，只是读 `wubi98`。
const CODES_SQL_98: &str = "SELECT \"key\" FROM wubi98 WHERE \"value\" = ?1 GROUP BY \"key\" ORDER BY length(\"key\") ASC, max(\"weight\") DESC, \"key\" ASC LIMIT ?2";
/// 与 `CODES_SQL_86` 相同，只是读 `wubixsj`。
const CODES_SQL_XSJ: &str = "SELECT \"key\" FROM wubixsj WHERE \"value\" = ?1 GROUP BY \"key\" ORDER BY length(\"key\") ASC, max(\"weight\") DESC, \"key\" ASC LIMIT ?2";

/// 一段文字（一个字或整段词）在三个码表里的编码，各自短码在前。码表里没有这段文字（或者词库里没有这张表）时对应列表为空。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct WubiTextCodes {
    pub text: String,
    pub wubi86: Vec<String>,
    pub wubi98: Vec<String>,
    /// 新世纪五笔（`wubixsj`）。
    pub wubixsj: Vec<String>,
}

/// 查码结果。`characters` 按文字里第一次出现的顺序列出每个不同的汉字；`phrase` 是整段文字作为一个词的编码，只在整段都是汉字、不止一个字、且至少一个码表有它时给出。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct WubiCodeLookup {
    pub phrase: Option<WubiTextCodes>,
    pub characters: Vec<WubiTextCodes>,
    /// 不同的汉字超过 [`MAX_LOOKUP_CHARACTERS`]，后面的没有列出。
    pub truncated: bool,
}

/// 在 `database`（含 `wubi86`/`wubi98`/`wubixsj` 三张表的五笔码表）里查 `text` 的编码。数据库打不开时每一项都没有编码；缺哪张表只有那一列为空，旧的发布只带 `wubi86`、或者还没有 `wubixsj` 也照常可用。
pub fn lookup_codes(database: &Path, text: &str) -> WubiCodeLookup {
    let connection = open_read_only(database);
    let codes = |word: &str| WubiTextCodes {
        text: word.to_owned(),
        wubi86: table_codes(connection.as_ref(), CODES_SQL_86, word),
        wubi98: table_codes(connection.as_ref(), CODES_SQL_98, word),
        wubixsj: table_codes(connection.as_ref(), CODES_SQL_XSJ, word),
    };

    let mut seen = ['\0'; MAX_LOOKUP_CHARACTERS];
    let (seen_length, truncated) = distinct_han_characters(text, &mut seen);
    let characters = seen[..seen_length]
        .iter()
        .map(|character| codes(character.encode_utf8(&mut [0; 4])))
        .collect();

    let trimmed = text.trim();
    let length = trimmed.chars().count();
    let phrase =
        (length > 1 && length <= MAX_LOOKUP_PHRASE_CHARACTERS && trimmed.chars().all(is_han))
            .then(|| codes(trimmed))
            .filter(|phrase| {
                !phrase.wubi86.is_empty() || !phrase.wubi98.is_empty() || !phrase.wubixsj.is_empty()
            });

    WubiCodeLookup {
        phrase,
        characters,
        truncated,
    }
}

fn distinct_han_characters(text: &str, seen: &mut [char; MAX_LOOKUP_CHARACTERS]) -> (usize, bool) {
    let mut seen_length = 0;
    let mut truncated = false;
    for character in text.chars().filter(|character| is_han(*character)) {
        if seen[..seen_length].contains(&character) {
            continue;
        }
        if seen_length == MAX_LOOKUP_CHARACTERS {
            truncated = true;
            break;
        }
        seen[seen_length] = character;
        seen_length += 1;
    }
    (seen_length, truncated)
}

/// 一张表里 `word` 的编码；表不存在或查询失败时为空，与输入时反查的规则一样不把失败报给用户。
fn table_codes(connection: Option<&Connection>, sql: &str, word: &str) -> Vec<String> {
    let Some(connection) = connection else {
        return Vec::new();
    };
    let Ok(mut statement) = connection.prepare_cached(sql) else {
        return Vec::new();
    };
    statement
        .query_map((word, MAX_CODES_PER_TABLE), |row| row.get::<_, String>(0))
        .map(|rows| rows.filter_map(std::result::Result::ok).collect())
        .unwrap_or_default()
}


