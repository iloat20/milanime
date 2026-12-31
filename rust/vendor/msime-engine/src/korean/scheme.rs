//! 韩语布局保留未提交的原始按键，只把不再受后续按键影响的前缀交给宿主。

use super::{dubeolsik, romaja, KoreanLayout};
use crate::types::{QueryRequest, SchemeKey, SchemeType};

#[derive(Debug, Clone, Default)]
pub struct KoreanScheme {
    layout: KoreanLayout,
    /// 尚未提交的原始按键，保留布局解释紧音所需的大小写。
    raw: String,
    /// Syllables the last key finished, waiting for the session to commit them.
    committed: String,
    /// The Hanja list of the composing syllable is open.
    hanja: bool,
}

impl KoreanScheme {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_layout(layout: KoreanLayout) -> Self {
        Self {
            layout,
            ..Self::new()
        }
    }

    pub fn reset(&mut self) {
        self.raw.clear();
        self.committed.clear();
        self.hanja = false;
    }

    /// 字母推进组字；退格删除一个未提交的原始按键。编辑会关闭原音节的汉字候选。
    pub fn handle_key(&mut self, key: SchemeKey) -> bool {
        match key {
            SchemeKey::Backspace => {
                let changed = self.hanja || self.raw.pop().is_some();
                self.hanja = false;
                changed
            }
            SchemeKey::Letter(letter) if letter.is_ascii_alphabetic() => {
                self.hanja = false;
                self.raw.push(char::from(letter));
                let open = match self.layout {
                    KoreanLayout::Dubeolsik => {
                        dubeolsik::split_finished_into(&self.raw, &mut self.committed)
                    }
                    KoreanLayout::Romaja => {
                        romaja::split_finished_into(&self.raw, &mut self.committed)
                    }
                };
                let open_start = self.raw.len() - open.len();
                if open_start > 0 {
                    self.raw.drain(..open_start);
                }
                true
            }
            SchemeKey::Letter(_)
            | SchemeKey::Apostrophe
            | SchemeKey::Semicolon
            | SchemeKey::Minus
            | SchemeKey::Symbol(_)
            | SchemeKey::Requery => false,
        }
    }

    /// Only the composing text is described: `normalized_segmentation` carries the Hangul the way the Japanese scheme carries its kana reading, and is the syllable the Hanja table is read with while the list is open.
    pub fn build_request(&self) -> QueryRequest {
        let mut request = QueryRequest::default();
        self.build_request_into(&mut request);
        request
    }

    /// 将韩文请求写入已有存储，避免逐键刷新重复分配相同的按键字符串。
    pub fn build_request_into(&self, request: &mut QueryRequest) {
        request.scheme = SchemeType::Korean;
        request.raw_input.clear();
        request.raw_input.extend(
            self.raw
                .bytes()
                .map(|byte| char::from(byte.to_ascii_lowercase())),
        );
        request.raw_input_with_cases.clone_from(&self.raw);
        request.normalized_input.clone_from(&request.raw_input);
        request.raw_segmentation.clone_from(&self.raw);
        self.compose_into(&mut request.normalized_segmentation);
        request
            .segmentation
            .clone_from(&request.normalized_segmentation);
        request.korean_hanja = self.hanja;
        request.valid = !self.raw.is_empty();
    }

    /// The composed Hangul, never the key letters.
    pub fn preedit(&self) -> String {
        if self.layout == KoreanLayout::Dubeolsik {
            return dubeolsik::compose(&self.raw);
        }
        let mut text = String::new();
        self.compose_into(&mut text);
        text
    }

    fn compose_into(&self, output: &mut String) {
        match self.layout {
            KoreanLayout::Dubeolsik => dubeolsik::compose_into(&self.raw, output),
            KoreanLayout::Romaja => romaja::compose_into(&self.raw, output),
        }
    }

    /// Keeps letters only; nothing is committed, so a host edit that spells several syllables keeps them all composing. The cased spelling wins when the host sent one, because case selects jamo here.
    pub fn set_raw_input(&mut self, raw: &str, raw_with_cases: &str) {
        let source = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        self.raw.clear();
        self.raw.reserve(source.len());
        self.raw
            .extend(source.chars().filter(char::is_ascii_alphabetic));
        self.committed.clear();
        self.hanja = false;
    }

    /// Asks for the Hanja of the composing text; the session keeps the list open only if the table has some.
    pub fn open_hanja(&mut self) {
        self.hanja = !self.raw.is_empty();
    }

    pub fn close_hanja(&mut self) {
        self.hanja = false;
    }

    pub fn hanja_open(&self) -> bool {
        self.hanja
    }

    /// The syllables the last key finished; empty when it finished none.
    pub fn take_committed(&mut self) -> String {
        std::mem::take(&mut self.committed)
    }
}


