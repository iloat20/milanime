//! `@` mode: the names and places of the host's mention list, filtered by the letters after `@`. The list is the user's own and stays on the device; the engine neither reads contacts nor asks any service where a place is.
//!
//! With the places switch on, the Chinese administrative divisions of the embedded table in [`super::places`] (a static WTFPL dataset, modood/Administrative-divisions-of-China, divisions as of 2025-12-27) follow the user's rows once at least one letter is typed. They share `RESULT_LIMIT` with the user's rows and never displace them, and a place the user already listed appears once, as the user's row.

use super::command::TEXT_UTF16_LIMIT;
use super::places::{places, Places};
use crate::types::{CandidateSource, MentionEntry, WordItem};
use std::collections::HashSet;

/// Two pages of the nine-row Windows candidate window; typing more of a key narrows the list.
pub const RESULT_LIMIT: usize = 18;
/// 地点匹配去重表最多记录 exact 和 prefix 两组候选。
const PLACE_MATCH_CAPACITY: usize = RESULT_LIMIT * 2;
/// Entries kept from a host list, as many as one dictionary import takes; the rest are ignored.
pub const LIST_LIMIT: usize = 1000;
pub const KEY_LIMIT: usize = 64;
// 常见的主机列表很短时直接扫描此前有效文本，避免创建临时哈希表。
const SMALL_MENTION_TABLE: usize = 64;

fn collect_place_matches(
    table: &Places,
    code: &str,
    existing_names: &[&str],
    limit: usize,
) -> ([(&'static str, &'static str); RESULT_LIMIT], usize) {
    let limit = limit.min(RESULT_LIMIT);
    let mut exact = [("", ""); RESULT_LIMIT];
    if limit == 0 {
        return (exact, 0);
    }
    // 仅剩一行时，源表首行的精确命中沿用立即返回，避免先构建前缀位图。
    if limit == 1 {
        if let Some((place, spellings)) = table.places.first().zip(table.spellings.first()) {
            if spelling_match(spellings, code) == Some(true)
                && !existing_names.contains(&place.name)
            {
                exact[0] = (place.key, place.name);
                return (exact, 1);
            }
        }
    }
    let mut exact_len = 0;
    let mut prefix = [("", ""); RESULT_LIMIT];
    let mut prefix_len = 0;
    let mut matched_names = [None; PLACE_MATCH_CAPACITY];
    let mut matched_names_len = 0;
    for (place, spellings) in table.matching_entries(code) {
        let Some(is_exact) = spelling_match(spellings, code) else {
            continue;
        };
        if existing_names.contains(&place.name)
            || matched_names[..matched_names_len]
                .iter()
                .flatten()
                .any(|name| *name == place.name)
        {
            continue;
        }
        if is_exact {
            if exact_len == limit {
                continue;
            }
            exact[exact_len] = (place.key, place.name);
            exact_len += 1;
        } else if prefix_len < limit {
            prefix[prefix_len] = (place.key, place.name);
            prefix_len += 1;
        } else {
            continue;
        }
        matched_names[matched_names_len] = Some(place.name);
        matched_names_len += 1;
        if exact_len == limit {
            break;
        }
    }
    let prefix_len = prefix_len.min(limit.saturating_sub(exact_len));
    exact[exact_len..exact_len + prefix_len].copy_from_slice(&prefix[..prefix_len]);
    (exact, exact_len + prefix_len)
}

/// The entries that are usable of a host list: non-empty text within the candidate text bound, a key of lowercase letters and single apostrophes between them, the first entry of a text, at most `LIST_LIMIT`.
pub fn usable_mentions(entries: &[MentionEntry]) -> Vec<MentionEntry> {
    let mut usable = Vec::new();
    if entries.len() <= SMALL_MENTION_TABLE {
        for (index, entry) in entries.iter().enumerate() {
            if usable.len() == LIST_LIMIT {
                break;
            }
            if valid_mention(entry) && mention_text_is_new(entries, index, &entry.text) {
                if usable.capacity() == 0 {
                    usable.reserve_exact(LIST_LIMIT.min(entries.len()));
                }
                usable.push(entry.clone());
            }
        }
        return usable;
    }
    let mut texts = HashSet::new();
    for entry in entries {
        if usable.len() == LIST_LIMIT {
            break;
        }
        if valid_mention(entry) {
            if usable.capacity() == 0 {
                usable.reserve_exact(LIST_LIMIT.min(entries.len()));
                texts.reserve(LIST_LIMIT.min(entries.len()));
            }
            if texts.insert(entry.text.as_str()) {
                usable.push(entry.clone());
            }
        }
    }
    usable
}

fn valid_mention(entry: &MentionEntry) -> bool {
    let text_valid =
        !entry.text.trim().is_empty() && entry.text.encode_utf16().count() <= TEXT_UTF16_LIMIT;
    let key_valid = entry.key.len() <= KEY_LIMIT
        && entry
            .key
            .bytes()
            .all(|byte| byte.is_ascii_lowercase() || byte == b'\'')
        && (entry.key.is_empty() || entry.key.split('\'').all(|syllable| !syllable.is_empty()));
    text_valid && key_valid
}

fn mention_text_is_new(entries: &[MentionEntry], index: usize, text: &str) -> bool {
    entries[..index]
        .iter()
        .all(|entry| !valid_mention(entry) || entry.text != text)
}

/// Whether a spelling answers the input, returning exactness while checking all alternatives once.
/// Exact matches win when one spelling is exact and another only has the input as a prefix.
fn spelling_match(spellings: &[String; 2], code: &str) -> Option<bool> {
    let mut prefix = false;
    for spelling in spellings {
        if spelling.is_empty() || !spelling.starts_with(code) {
            continue;
        }
        if spelling == code {
            return Some(true);
        }
        prefix = true;
    }
    prefix.then_some(false)
}

fn matches_bytes<I>(bytes: I, code: &[u8], exact: bool) -> bool
where
    I: IntoIterator<Item = u8>,
{
    if code.is_empty() {
        return !exact && bytes.into_iter().next().is_some();
    }
    let mut matched = 0;
    for byte in bytes {
        if matched == code.len() {
            return !exact;
        }
        if byte.to_ascii_lowercase() != code[matched] {
            return false;
        }
        matched += 1;
    }
    matched == code.len() && exact
}

/// Matches a host entry without allocating the two normalized spellings that a query only needs
/// temporarily. Keys are validated as lowercase ASCII by `usable_mentions`; lowercasing the text
/// bytes preserves the old ASCII-insensitive behavior while leaving non-ASCII UTF-8 untouched.
fn spelled_entry(entry: &MentionEntry, code: &str, exact: bool) -> bool {
    let code = code.as_bytes();
    if entry.key.is_empty() {
        return matches_bytes(
            entry.text.bytes().map(|byte| byte.to_ascii_lowercase()),
            code,
            exact,
        );
    }
    matches_bytes(entry.key.bytes().filter(|&byte| byte != b'\''), code, exact)
        || matches_bytes(
            entry
                .key
                .split('\'')
                .filter_map(|syllable| syllable.as_bytes().first().copied()),
            code,
            exact,
        )
}

fn collect_mention_rows<'a>(
    code: &str,
    entries: &'a [MentionEntry],
) -> (
    [Option<&'a MentionEntry>; RESULT_LIMIT],
    usize,
    [Option<&'a MentionEntry>; RESULT_LIMIT],
    usize,
) {
    let mut exact = [None; RESULT_LIMIT];
    let mut exact_len = 0;
    let mut prefix = [None; RESULT_LIMIT];
    let mut prefix_len = 0;
    for entry in entries {
        if spelled_entry(entry, code, true) {
            exact[exact_len] = Some(entry);
            exact_len += 1;
            if exact_len == RESULT_LIMIT {
                break;
            }
        } else if prefix_len < RESULT_LIMIT && spelled_entry(entry, code, false) {
            prefix[prefix_len] = Some(entry);
            prefix_len += 1;
        }
    }
    (exact, exact_len, prefix, prefix_len)
}

/// `@` 后的字母生成至多 `RESULT_LIMIT` 行，权重为 `count - index`：精确匹配在前，前缀匹配在后，每组保持列表顺序。键按完整字母（`zhangsan`）或首字母（`zs`）匹配；无键条目按 ASCII 小写文本匹配。`pinyin` 保存键，`entries` 必须已经过 `usable_mentions`。
///
/// `with_places` 开启且 `code` 非空时，内置地点按同一规则和表中顺序填充列表剩余位置，跳过列表已提供的同名地点。
pub fn query_mentions(code: &str, entries: &[MentionEntry], with_places: bool) -> Vec<WordItem> {
    let (exact, exact_len, prefix, prefix_len) = collect_mention_rows(code, entries);
    let prefix_len = prefix_len.min(RESULT_LIMIT - exact_len);
    let mut matches = [("", ""); RESULT_LIMIT];
    let mut count = exact_len + prefix_len;
    for (slot, entry) in matches[..count]
        .iter_mut()
        .zip(exact[..exact_len].iter().chain(prefix[..prefix_len].iter()))
    {
        let entry = entry.expect("mention row slot is filled");
        *slot = (entry.key.as_str(), entry.text.as_str());
    }
    if with_places && !code.is_empty() {
        let table = places();
        let mut existing_names = [""; RESULT_LIMIT];
        for (index, (_, text)) in matches[..count].iter().enumerate() {
            existing_names[index] = text;
        }
        let (place_matches, place_count) =
            collect_place_matches(table, code, &existing_names[..count], RESULT_LIMIT - count);
        matches[count..count + place_count].copy_from_slice(&place_matches[..place_count]);
        count += place_count;
    }
    matches[..count]
        .iter()
        .enumerate()
        .map(|(index, &(key, text))| {
            WordItem::new(
                key,
                text,
                (count - index) as i64,
                CandidateSource::Generated,
                "",
            )
        })
        .collect()
}



/// The annotation of an `@` row: a place's parent division, empty for the user's own entries (which may name a place too) and for a province.
pub fn mention_annotation(text: &str, key: &str, entries: &[MentionEntry]) -> &'static str {
    if entries
        .iter()
        .any(|entry| entry.text == text && entry.key == key)
    {
        return "";
    }
    places().parent(text).unwrap_or_default()
}



#[cfg(test)]
#[path = "mention/match_output_tests.rs"]
mod match_output_tests;

#[cfg(test)]
#[path = "mention/place_index_tests.rs"]
mod place_index_tests;
