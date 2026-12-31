//! `U` mode (unicode_query.cpp:39-87): an optional `+` and 1..=6 hex digits that name a scalar value; U+0000 is accepted.

use crate::types::{CandidateSource, WordItem};

const MAXIMUM_DIGITS: usize = 6;

/// One Generated row: the character, `pinyin = "U+%04X"`, weight = digit count.
pub fn query_unicode(code: &str) -> Vec<WordItem> {
    let hex = code.strip_prefix('+').unwrap_or(code);
    if hex.is_empty()
        || hex.len() > MAXIMUM_DIGITS
        || !hex.bytes().all(|byte| byte.is_ascii_hexdigit())
    {
        return Vec::new();
    }
    // Six hex digits always fit in a u32; `from_u32` rejects surrogates and values past U+10FFFF.
    let Some(character) = u32::from_str_radix(hex, 16).ok().and_then(char::from_u32) else {
        return Vec::new();
    };
    vec![WordItem::new(
        format!("U+{:04X}", u32::from(character)),
        character.to_string(),
        hex.len() as i64,
        CandidateSource::Generated,
        "",
    )]
}


