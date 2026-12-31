//! Japanese romaji key handling (schemes-lang.md §5.4).

use super::romaji::{convert_romaji, hiragana_to_romaji, next_kana_variant, romaji_reading_into};
use crate::types::{QueryRequest, SchemeKey, SchemeType};

#[derive(Debug, Clone, Default)]
pub struct JapaneseRomajiScheme {
    raw: String,
}

impl JapaneseRomajiScheme {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn reset(&mut self) {
        self.raw.clear();
    }

    pub fn handle_key(&mut self, key: SchemeKey) -> bool {
        match key {
            SchemeKey::Backspace => self.raw.pop().is_some(),
            SchemeKey::Apostrophe => {
                self.raw.push('\'');
                true
            }
            // The physical minus key spells the long-vowel mark, so it is input here rather than a symbol.
            SchemeKey::Minus => {
                self.raw.push('-');
                true
            }
            // Case is kept for `raw_input_with_cases`; conversion lowercases.
            SchemeKey::Letter(letter) if letter.is_ascii_alphabetic() => {
                self.raw.push(char::from(letter));
                true
            }
            SchemeKey::Letter(_)
            | SchemeKey::Semicolon
            | SchemeKey::Symbol(_)
            | SchemeKey::Requery => false,
        }
    }

    /// `normalized_segmentation` is the hiragana plus pending letters.
    pub fn build_request(&self) -> QueryRequest {
        let mut request = QueryRequest::default();
        self.build_request_into(&mut request);
        request
    }

    /// 将日文请求写入已有存储，避免逐键刷新重复构建罗马字和假名字符串。
    pub fn build_request_into(&self, request: &mut QueryRequest) {
        request.scheme = SchemeType::JapaneseRomaji;
        request.raw_input.clear();
        request.raw_input.extend(
            self.raw
                .bytes()
                .map(|byte| char::from(byte.to_ascii_lowercase())),
        );
        request.normalized_input.clone_from(&request.raw_input);
        request.raw_input_with_cases.clone_from(&self.raw);
        request.raw_segmentation.clone_from(&self.raw);
        romaji_reading_into(&request.raw_input, &mut request.normalized_segmentation);
        request
            .segmentation
            .clone_from(&request.normalized_segmentation);
        request.valid = !self.raw.is_empty();
    }

    pub fn preedit(&self) -> String {
        self.raw.clone()
    }

    /// Keeps letters, `'` and `-`. The cased spelling wins when the host sent one.
    pub fn set_raw_input(&mut self, raw: &str, raw_with_cases: &str) {
        let source = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        self.raw.clear();
        self.raw.reserve(source.len());
        self.raw.extend(source.chars().filter(|&character| {
            character.is_ascii_alphabetic() || character == '\'' || character == '-'
        }));
    }

    /// Replace the last kana with its next variant and re-romanise; false when nothing changed. A half-typed romaji tail is not a kana yet, so there is nothing to modify.
    pub fn cycle_last_kana_variant(&mut self) -> bool {
        let conversion = convert_romaji(&self.raw);
        if !conversion.pending.is_empty() {
            return false;
        }
        let Some((start, _)) = conversion.hiragana.char_indices().next_back() else {
            return false;
        };
        let last = &conversion.hiragana[start..];
        let next = next_kana_variant(last);
        if next == last {
            return false;
        }
        let romaji = hiragana_to_romaji(&format!("{}{next}", &conversion.hiragana[..start]));
        if romaji.is_empty() {
            return false;
        }
        self.raw = romaji;
        true
    }
}


