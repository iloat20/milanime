//! Quanpin helpcode detection (quanpin.md §8, QU:471-508): trailing uppercase letters after complete pinyin filter or reorder the candidates.

use super::segment::is_complete_pinyin_input;
use crate::helpcode::{is_quanpin_double_help_mode, is_quanpin_single_help_mode};

/// Whether `raw_input` minus its last `strip` letters is complete pinyin.
fn has_complete_base(raw_input: &str, strip: usize) -> bool {
    raw_input.len() >= strip
        && raw_input
            .get(..raw_input.len() - strip)
            .is_some_and(is_complete_pinyin_input)
}

/// 2 for double help mode over a complete prefix, 1 for single, else 0.
pub fn detect_active_helpcode_length(raw_input: &str, raw_input_with_cases: &str) -> usize {
    let cased = if raw_input_with_cases.is_empty() {
        raw_input
    } else {
        raw_input_with_cases
    };
    if is_quanpin_double_help_mode(cased) && has_complete_base(raw_input, 2) {
        2
    } else if is_quanpin_single_help_mode(cased) && has_complete_base(raw_input, 1) {
        1
    } else {
        0
    }
}

/// Drops the last `length` bytes, or returns `text` whole when it is shorter (QU:489-508). A non-zero length was detected on ASCII capitals over a base that sliced cleanly, so the cut falls on a character boundary.
fn without_tail(text: &str, length: usize) -> String {
    if length == 0 || text.len() < length {
        return text.to_owned();
    }
    text[..text.len() - length].to_owned()
}

/// `raw_input` without the active helpcode letters.
pub fn strip_active_helpcodes(raw_input: &str, raw_input_with_cases: &str) -> String {
    without_tail(
        raw_input,
        detect_active_helpcode_length(raw_input, raw_input_with_cases),
    )
}

/// `raw_input_with_cases` without the active helpcode letters.
pub fn strip_active_helpcodes_with_cases(raw_input: &str, raw_input_with_cases: &str) -> String {
    let cased = if raw_input_with_cases.is_empty() {
        raw_input
    } else {
        raw_input_with_cases
    };
    without_tail(
        cased,
        detect_active_helpcode_length(raw_input, raw_input_with_cases),
    )
}


