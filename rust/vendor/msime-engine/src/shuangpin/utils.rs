//! Code conversion (schemes-lang.md §1.4, `shuangpin_utils.cpp`).
//!
//! Every input here is ASCII: the scheme only appends letters, `'` and the Microsoft `;`, and the host facade rejects non-ASCII characters before they reach a scheme. The functions index bytes accordingly.

use super::profile::accepted_syllables;
use super::ShuangpinProfile;

/// The first source whose key equals `code` (shuangpin_utils.cpp:24-34).
fn source_by_code(mapping: &[(&'static str, &'static str)], code: &str) -> Option<&'static str> {
    mapping
        .iter()
        .find(|(_, mapped)| *mapped == code)
        .map(|(source, _)| *source)
}

/// 将已规范化、用撇号分隔的全拼转为两键分段；任何音节不可编码时整次失败。
pub(crate) fn encode_pinyin(pinyin: &str, profile: &ShuangpinProfile) -> Option<String> {
    let mut codes = Vec::new();
    for syllable in pinyin.split('\'') {
        if !accepted_syllables().contains(syllable) {
            return None;
        }
        let code = if let Some((_, code)) = profile
            .zero_initials
            .iter()
            .find(|(unit, _)| *unit == syllable)
        {
            code.to_string()
        } else {
            let initial_len = if ["zh", "ch", "sh"]
                .iter()
                .any(|initial| syllable.starts_with(initial))
            {
                2
            } else {
                1
            };
            let (initial, final_unit) = syllable.split_at(initial_len);
            let initial_key = profile
                .initials
                .iter()
                .find(|(unit, _)| *unit == initial)
                .map_or(initial, |(_, key)| *key);
            let final_key = profile
                .finals
                .iter()
                .find(|(unit, _)| *unit == final_unit)?
                .1;
            format!("{initial_key}{final_key}")
        };
        // 必须能按同一方案解回原读音，不能将方案里的歧义或缺口当成成功。
        if cvt_single_sp_to_pinyin(&code, profile) != syllable {
            return None;
        }
        codes.push(code);
    }
    Some(codes.join("'"))
}

/// A one-key piece read as an initial: `u` is `sh` in xiaohe, any other letter is itself.
pub(crate) fn initial_for_key<'a>(key: &'a str, profile: &ShuangpinProfile) -> &'a str {
    source_by_code(profile.initials, key).unwrap_or(key)
}

/// One two-key code (or a zero-initial code) to its syllable, "" when it is not accepted (:64-105).
pub fn cvt_single_sp_to_pinyin(code: &str, profile: &ShuangpinProfile) -> String {
    if let Some(decoded) = decode_single_sp_to_pinyin(code, profile) {
        let mut result = String::with_capacity(decoded.len());
        append_decoded_syllable(&mut result, decoded);
        result
    } else {
        String::new()
    }
}

enum DecodedSyllable<'a> {
    Whole(&'static str),
    Parts(&'a str, &'static str),
}

impl DecodedSyllable<'_> {
    fn len(&self) -> usize {
        match self {
            Self::Whole(syllable) => syllable.len(),
            Self::Parts(initial, final_unit) => initial.len() + final_unit.len(),
        }
    }
}

fn decode_single_sp_to_pinyin<'a>(
    code: &'a str,
    profile: &ShuangpinProfile,
) -> Option<DecodedSyllable<'a>> {
    // The zero-initial table is consulted before the length check, as the reference does.
    if let Some(syllable) = source_by_code(profile.zero_initials, code) {
        return Some(DecodedSyllable::Whole(syllable));
    }
    if code.len() != 2 || !code.is_char_boundary(1) {
        return None;
    }
    let initial = initial_for_key(&code[..1], profile);
    let final_key = &code[1..];
    let accepted = accepted_syllables();
    // No two-key code decodes to two accepted syllables in any profile (schemes-lang.md §1.3), so the last match the reference kept is the only match.
    let mut decoded = None;
    for (final_unit, _) in profile.finals.iter().filter(|(_, key)| *key == final_key) {
        let normalized = if *final_unit == "v" && matches!(initial, "j" | "q" | "x" | "y") {
            "u"
        } else {
            final_unit
        };
        let mut syllable = [0; 6];
        let length = initial.len() + normalized.len();
        syllable[..initial.len()].copy_from_slice(initial.as_bytes());
        syllable[initial.len()..length].copy_from_slice(normalized.as_bytes());
        if std::str::from_utf8(&syllable[..length])
            .is_ok_and(|syllable| accepted.contains(syllable))
        {
            decoded = Some(DecodedSyllable::Parts(initial, normalized));
        }
    }
    decoded
}

fn append_decoded_syllable(result: &mut String, decoded: DecodedSyllable<'_>) {
    match decoded {
        DecodedSyllable::Whole(syllable) => result.push_str(syllable),
        DecodedSyllable::Parts(initial, final_unit) => {
            result.push_str(initial);
            result.push_str(final_unit);
        }
    }
}

pub fn is_accepted_syllable_code(code: &str, profile: &ShuangpinProfile) -> bool {
    let accepted = accepted_syllables();
    if let Some((syllable, _)) = profile
        .zero_initials
        .iter()
        .find(|(_, mapped)| *mapped == code)
    {
        return accepted.contains(syllable);
    }
    if code.len() != 2 || !code.is_char_boundary(1) {
        return false;
    }
    let initial = initial_for_key(&code[..1], profile).as_bytes();
    let final_key = &code[1..];
    profile
        .finals
        .iter()
        .filter(|(_, mapped)| *mapped == final_key)
        .any(|(final_unit, _)| {
            let final_unit = *final_unit;
            let normalized =
                if final_unit == "v" && matches!(initial, [b'j'] | [b'q'] | [b'x'] | [b'y']) {
                    "u"
                } else {
                    final_unit
                };
            let normalized = normalized.as_bytes();
            let length = initial.len() + normalized.len();
            if length > 6 {
                return false;
            }
            let mut syllable = [0; 6];
            syllable[..initial.len()].copy_from_slice(initial);
            syllable[initial.len()..length].copy_from_slice(normalized);
            // 两张表都只含 ASCII 拼写，限定长度复制后转换不会失败。
            std::str::from_utf8(&syllable[..length])
                .is_ok_and(|syllable| accepted.contains(syllable))
        })
}

/// Whether the two keys at `position` form an accepted syllable, case-insensitively.
pub(crate) fn takes_two_keys(input: &[u8], position: usize, profile: &ShuangpinProfile) -> bool {
    input.len() >= position + 2 && {
        let pair = lowercase_pair(input, position);
        std::str::from_utf8(&pair).is_ok_and(|pair| is_accepted_syllable_code(pair, profile))
    }
}

fn lowercase_pair(input: &[u8], position: usize) -> [u8; 2] {
    [
        input[position].to_ascii_lowercase(),
        input[position + 1].to_ascii_lowercase(),
    ]
}

/// Forward-greedy two-then-one split, case kept (:118-158).
pub fn pinyin_segmentation(input: &str, profile: &ShuangpinProfile) -> String {
    if input.len() == 1 {
        return input.to_string();
    }
    let bytes = input.as_bytes();
    let width_at = |position: usize| {
        if takes_two_keys(bytes, position, profile) {
            2
        } else {
            1
        }
    };
    let mut piece_count = 0usize;
    let mut position = 0;
    while position < bytes.len() {
        let width = width_at(position);
        piece_count += 1;
        position += width;
    }
    let leading_apostrophes = bytes.iter().take_while(|&&byte| byte == b'\'').count();
    let copied_bytes = bytes.len() - leading_apostrophes;
    let separators = piece_count.saturating_sub(leading_apostrophes + 1);
    let mut result = String::with_capacity(copied_bytes + separators);
    position = 0;
    while position < bytes.len() {
        let width = width_at(position);
        if !result.is_empty() {
            result.push('\'');
        }
        for &byte in &bytes[position..position + width] {
            if !result.is_empty() || byte != b'\'' {
                result.push(char::from(byte));
            }
        }
        position += width;
    }
    // A chunk containing `'` can be reread for single-helpcode matching. Its leading delimiters are stripped, while delimiters after the first key stay in the output.
    result
}

/// Even length and every chunk exactly two keys (:221-234).
pub fn is_all_complete_pinyin(pure: &str, segmentation: &str) -> bool {
    if !pure.len().is_multiple_of(2) {
        return false;
    }
    let bytes = segmentation.as_bytes();
    let mut index = 0;
    while index < bytes.len() {
        // The reference read `seg[i + 1]` up to the terminating NUL, which is never `'`.
        if bytes[index] == b'\'' || bytes.get(index + 1) == Some(&b'\'') {
            return false;
        }
        index += 3;
    }
    true
}

/// Shuangpin segmentation to quanpin segmentation (:242-260).
pub fn convert_seg_shuangpin_to_seg_complete_pinyin(
    segmentation: &str,
    profile: &ShuangpinProfile,
) -> String {
    let mut result = String::new();
    convert_seg_shuangpin_to_seg_complete_pinyin_into(segmentation, profile, &mut result);
    result
}

/// 将双拼切分直接写入调用方缓冲，避免先构造再复制规范切分。
pub(crate) fn convert_seg_shuangpin_to_seg_complete_pinyin_into(
    segmentation: &str,
    profile: &ShuangpinProfile,
    result: &mut String,
) {
    result.clear();
    result.reserve(segmentation.len() * 2);
    for piece in segmentation.split('\'') {
        match piece.len() {
            1 => {
                result.push_str(initial_for_key(piece, profile));
                result.push('\'');
            }
            // An unaccepted pair leaves an empty syllable between two `'`, as the reference did.
            2 => {
                if let Some(decoded) = decode_single_sp_to_pinyin(piece, profile) {
                    append_decoded_syllable(result, decoded);
                }
                result.push('\'');
            }
            _ => {}
        }
    }
    result.pop();
}

/// Double helpcode after a complete even-length prefix (:269-287).
pub fn is_full_help_mode(pinyin_with_cases: &str, profile: &ShuangpinProfile) -> bool {
    let bytes = pinyin_with_cases.as_bytes();
    let length = bytes.len();
    if length <= 2 || !length.is_multiple_of(2) {
        return false;
    }
    if !(bytes[length - 2].is_ascii_uppercase() || bytes[length - 1].is_ascii_uppercase()) {
        return false;
    }
    let base = &pinyin_with_cases[..length - 2];
    is_all_complete_pinyin(base, &pinyin_segmentation(base, profile))
}

/// The last two letters lowercased, swapped when the first was uppercase (:289-305).
pub fn get_full_help_codes(pinyin_with_cases: &str) -> String {
    let bytes = pinyin_with_cases.as_bytes();
    if bytes.len() < 2 {
        return String::new();
    }
    let first = bytes[bytes.len() - 2];
    let second = bytes[bytes.len() - 1];
    let (first, second) = if first.is_ascii_uppercase() {
        (second, first)
    } else {
        (first, second)
    };
    let mut result = String::with_capacity(2);
    result.push(char::from(first.to_ascii_lowercase()));
    result.push(char::from(second.to_ascii_lowercase()));
    result
}


