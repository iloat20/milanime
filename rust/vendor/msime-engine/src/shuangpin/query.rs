//! 查询层辅助函数（schemes-lang.md §1.5，`shuangpin_query.cpp`）。`raw_length_for_effective_prefix` 和 `apply_segmentation_cases_into` 也供全拼与会话使用。
//!
//! Raw input is ASCII (see `utils`), so offsets are byte offsets and letters are bytes.

use std::borrow::Cow;

use super::utils::{
    convert_seg_shuangpin_to_seg_complete_pinyin,
    convert_seg_shuangpin_to_seg_complete_pinyin_into, is_all_complete_pinyin, is_full_help_mode,
    pinyin_segmentation, takes_two_keys,
};
use super::ShuangpinProfile;
use crate::pinyin::fuzzy::fuzzy_initial_partners;
use crate::types::{FuzzyPinyinOptions, QueryRequest};

/// 逐音节直接模式的独立三码（两键音节加一位小写辅码）沿用末尾一码的查询与消耗规则。
pub(crate) fn standalone_direct_helpcode(request: &QueryRequest) -> bool {
    let typed = if request.raw_input_with_cases.is_empty() {
        request.raw_input.as_bytes()
    } else {
        request.raw_input_with_cases.as_bytes()
    };
    request.shuangpin_helpcode_modes.direct_helpcode
        && request.raw_input.len() == 3
        && typed.is_ascii()
        && matches!(typed, [_, _, helpcode] if helpcode.is_ascii_lowercase())
}

/// 非法两键只尝试已启用的声母伙伴，保留普通切分与用户手动边界。
pub(crate) fn fuzzy_initial_spellings(
    raw: &str,
    profile: &ShuangpinProfile,
    options: FuzzyPinyinOptions,
    limit: usize,
) -> Vec<String> {
    if options.rules == 0 || limit == 0 || !raw.is_ascii() {
        return Vec::new();
    }
    let mut paths: Vec<String> = Vec::new();
    let bytes = raw.as_bytes();
    let mut position = 0;
    while position < bytes.len() {
        let width = if bytes[position] != b'\'' && takes_two_keys(bytes, position, profile) {
            2
        } else {
            1
        };
        let mut alternatives = Vec::new();
        if width == 1
            && bytes[position].is_ascii_lowercase()
            && bytes.get(position + 1).is_some_and(u8::is_ascii_lowercase)
        {
            let initial = super::utils::initial_for_key(&raw[position..position + 1], profile);
            for partner in fuzzy_initial_partners(initial, options) {
                let key = profile
                    .initials
                    .iter()
                    .find(|(unit, _)| *unit == partner)
                    .map_or(partner, |(_, key)| *key);
                if key.len() != 1 {
                    continue;
                }
                let code = format!("{key}{}", char::from(bytes[position + 1]));
                if super::utils::is_accepted_syllable_code(&code, profile)
                    && !alternatives.contains(&code)
                {
                    alternatives.push(code);
                }
            }
        }
        if alternatives.is_empty() {
            for path in &mut paths {
                path.push_str(&raw[position..position + width]);
            }
            position += width;
        } else {
            if paths.is_empty() {
                paths.push(raw[..position].to_owned());
            }
            let mut next = Vec::new();
            'paths: for path in paths {
                for code in &alternatives {
                    let mut updated = path.clone();
                    updated.push_str(code);
                    next.push(updated);
                    if next.len() == limit {
                        break 'paths;
                    }
                }
            }
            paths = next;
            position += 2;
        }
    }
    paths
}

pub fn segment_input(raw: &str, profile: &ShuangpinProfile) -> String {
    // Empty chunks from `''` or a leading or trailing `'` contribute nothing (:20-54).
    let mut output_len = 0usize;
    let mut piece_count = 0usize;
    let mut chunk_count = 0usize;
    for chunk in raw.split('\'').filter(|chunk| !chunk.is_empty()) {
        chunk_count += 1;
        output_len += chunk.len();
        let bytes = chunk.as_bytes();
        let mut position = 0;
        while position < bytes.len() {
            position += if takes_two_keys(bytes, position, profile) {
                2
            } else {
                1
            };
            piece_count += 1;
        }
    }
    // Segmentation keeps one delimiter between every pair of pieces, including chunks that
    // were separated manually; empty chunks contribute neither letters nor delimiters.
    output_len += piece_count.saturating_sub(1) + chunk_count.saturating_sub(1);
    let mut result = String::with_capacity(output_len);
    for chunk in raw.split('\'').filter(|chunk| !chunk.is_empty()) {
        if !result.is_empty() {
            result.push('\'');
        }
        result.push_str(&pinyin_segmentation(chunk, profile));
    }
    result
}

/// Raw byte offsets of unit starts, always including 0 and the length (:56-102).
pub fn segment_raw_boundaries(raw: &str, profile: &ShuangpinProfile) -> Vec<usize> {
    let bytes = raw.as_bytes();
    let mut boundaries = Vec::with_capacity(raw.len() + 1);
    if bytes.is_empty() {
        return boundaries;
    }
    boundaries.push(0);
    let mut chunk_start = 0;
    loop {
        let separator = bytes[chunk_start..]
            .iter()
            .position(|&byte| byte == b'\'')
            .map(|offset| chunk_start + offset);
        let chunk_end = separator.unwrap_or(bytes.len());
        let mut position = chunk_start;
        while position < chunk_end {
            // The same forward-greedy rule as `pinyin_segmentation`, bounded by the chunk.
            position += if takes_two_keys(&bytes[..chunk_end], position, profile) {
                2
            } else {
                1
            };
            boundaries.push(position);
        }
        let Some(separator) = separator else {
            break;
        };
        chunk_start = separator + 1;
        if chunk_start < bytes.len() {
            boundaries.push(chunk_start);
        }
    }
    // A trailing delimiter starts no unit, but the end of the spelling always belongs to the last unit.
    if boundaries.last() != Some(&bytes.len()) {
        boundaries.push(bytes.len());
    }
    boundaries.dedup();
    boundaries
}

pub fn to_quanpin_segmentation(segmentation: &str, profile: &ShuangpinProfile) -> String {
    convert_seg_shuangpin_to_seg_complete_pinyin(segmentation, profile)
}

pub(crate) fn to_quanpin_segmentation_into(
    segmentation: &str,
    profile: &ShuangpinProfile,
    output: &mut String,
) {
    convert_seg_shuangpin_to_seg_complete_pinyin_into(segmentation, profile, output);
}

pub fn normalize_input_with_delimiters(raw: &str, profile: &ShuangpinProfile) -> String {
    to_quanpin_segmentation(&segment_input(raw, profile), profile)
}

pub fn normalize_input(raw: &str, profile: &ShuangpinProfile) -> String {
    remove_manual_delimiters(&normalize_input_with_delimiters(raw, profile))
}

pub fn remove_manual_delimiters(raw: &str) -> String {
    let capacity = raw.bytes().filter(|&byte| byte != b'\'').count();
    let mut compact = String::with_capacity(capacity);
    for part in raw.split('\'') {
        compact.push_str(part);
    }
    compact
}

pub fn effective_input_length(raw: &str) -> usize {
    raw.bytes().filter(|&byte| byte != b'\'').count()
}

/// The raw byte count covering `length` non-`'` characters (:129-142).
pub fn raw_length_for_effective_prefix(raw: &str, length: usize) -> usize {
    let mut raw_length = 0;
    let mut effective = 0;
    for &byte in raw.as_bytes() {
        if effective >= length {
            break;
        }
        if byte != b'\'' {
            effective += 1;
        }
        raw_length += 1;
    }
    raw_length
}

/// Drop the last `count` letters, keeping the `'` before them; "" with fewer letters (:144-169).
pub fn trim_trailing_letters_preserve_delimiters(raw: &str, count: usize) -> String {
    if count == 0 || raw.is_empty() {
        return raw.to_string();
    }
    let mut remaining = count;
    for (position, &byte) in raw.as_bytes().iter().enumerate().rev() {
        if byte == b'\'' {
            continue;
        }
        remaining -= 1;
        if remaining == 0 {
            return raw[..position].to_string();
        }
    }
    String::new()
}

/// 2 for a double helpcode after a complete base not followed by `'`, else 0 (:171-190).
pub fn detect_active_double_helpcode_length(
    raw: &str,
    raw_with_cases: &str,
    profile: &ShuangpinProfile,
) -> usize {
    let cased = if raw_with_cases.is_empty() {
        raw
    } else {
        raw_with_cases
    };
    let effective_with_cases = if cased.contains('\'') {
        Cow::Owned(remove_manual_delimiters(cased))
    } else {
        Cow::Borrowed(cased)
    };
    if !is_full_help_mode(&effective_with_cases, profile) {
        return 0;
    }
    let raw_base_length =
        raw_length_for_effective_prefix(raw, effective_input_length(raw).saturating_sub(2));
    if raw.as_bytes().get(raw_base_length) == Some(&b'\'') {
        return 0;
    }
    if is_complete_input(&raw[..raw_base_length], profile) {
        2
    } else {
        0
    }
}

/// :192-219.
pub fn is_complete_input(raw: &str, profile: &ShuangpinProfile) -> bool {
    if raw.is_empty() || raw.starts_with('\'') || raw.ends_with('\'') || raw.contains("''") {
        return false;
    }
    raw.split('\'').all(|chunk| {
        if chunk.is_empty() {
            return false;
        }
        if !chunk.is_ascii() {
            return is_all_complete_pinyin(chunk, &pinyin_segmentation(chunk, profile));
        }
        let bytes = chunk.as_bytes();
        bytes.len().is_multiple_of(2)
            && bytes
                .chunks_exact(2)
                .enumerate()
                .all(|(index, _)| takes_two_keys(bytes, index * 2, profile))
    })
}

/// 按原始输入还原大小写，两侧均跳过 `'`；编码不匹配时保留原切分（:221-282）。
/// 直接写入已有输出，复用请求字段的容量；空输入和回退也覆盖旧内容。
pub(crate) fn apply_segmentation_cases_into(
    segmentation: &str,
    raw_with_cases: &str,
    result: &mut String,
) {
    result.clear();
    if segmentation.is_empty() || raw_with_cases.is_empty() {
        return;
    }
    let letters = segmentation.bytes().filter(|&byte| byte != b'\'');
    let typed_letters = raw_with_cases
        .bytes()
        .filter(|&byte| byte != b'\'')
        .map(|byte| byte.to_ascii_lowercase());
    if !letters.eq(typed_letters) {
        result.push_str(segmentation);
        return;
    }
    let cased = raw_with_cases.as_bytes();
    result.reserve_exact(segmentation.len());
    let mut index = 0;
    for &byte in segmentation.as_bytes() {
        if byte == b'\'' {
            result.push('\'');
            continue;
        }
        while index < cased.len() && cased[index] == b'\'' {
            index += 1;
        }
        let Some(&typed) = cased.get(index) else {
            result.clear();
            result.push_str(segmentation);
            return;
        };
        // 参考实现比较 `ch == cased + ('a' - 'A')`，即小写编码对应的原始大写字母。
        if byte == typed || u16::from(byte) == u16::from(typed) + 32 {
            result.push(char::from(typed));
        } else {
            result.push(char::from(byte));
        }
        index += 1;
    }
}


