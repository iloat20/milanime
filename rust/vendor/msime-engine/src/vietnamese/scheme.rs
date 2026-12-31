//! Vietnamese key handling: the composition is the raw keystrokes of one word, and the display is those keystrokes run through the `vi` crate's Telex or VNI transform. Backspace removes one keystroke, never one displayed letter, so marks come off the way they went on. The first Esc locks the display to the raw keys (for English words the transform would mangle); the session cancels on the second.

use super::{InputMethod, ToneStyle};
use crate::types::{QueryRequest, SchemeKey, SchemeType};
use vi::processor::AccentStyle;

/// VNI's mark keys; they only spell while a word is composing, so an idle digit still types the digit.
const VNI_DIGITS: &str = "0123456789";

#[derive(Debug, Clone, Default)]
pub struct VietnameseScheme {
    method: InputMethod,
    style: ToneStyle,
    /// Keystrokes of the composing word, case kept.
    raw: String,
    /// Esc asked for the raw keys: the display is `raw` verbatim and later keys append verbatim.
    raw_locked: bool,
}

impl VietnameseScheme {
    pub fn new(method: InputMethod, style: ToneStyle) -> Self {
        Self {
            method,
            style,
            ..Self::default()
        }
    }

    pub fn reset(&mut self) {
        self.raw.clear();
        self.raw_locked = false;
    }

    pub fn is_composing(&self) -> bool {
        !self.raw.is_empty()
    }

    /// The keystrokes as typed, case kept.
    pub fn raw(&self) -> &str {
        &self.raw
    }

    pub fn raw_locked(&self) -> bool {
        self.raw_locked
    }

    /// Letters always spell; VNI digits spell only while composing; Backspace removes the last keystroke. Every other key is ignored, which leaves it to the session to finish the word.
    pub fn handle_key(&mut self, key: SchemeKey) -> bool {
        match key {
            SchemeKey::Letter(letter) if letter.is_ascii_alphabetic() => {
                self.raw.push(char::from(letter));
                true
            }
            SchemeKey::Symbol(digit) if self.claims_digit(digit) => {
                self.raw.push(char::from(digit));
                true
            }
            SchemeKey::Backspace => {
                let changed = self.raw.pop().is_some();
                if self.raw.is_empty() {
                    self.raw_locked = false;
                }
                changed
            }
            SchemeKey::Letter(_)
            | SchemeKey::Symbol(_)
            | SchemeKey::Apostrophe
            | SchemeKey::Semicolon
            | SchemeKey::Minus
            | SchemeKey::Requery => false,
        }
    }

    /// Esc: the first one switches the display to the raw keys and returns true; with nothing composing or the raw keys already showing it returns false, and the session cancels.
    pub fn restore_raw(&mut self) -> bool {
        if self.raw.is_empty() || self.raw_locked {
            return false;
        }
        self.raw_locked = true;
        true
    }

    /// The non-letter keys `handle_key` takes in this state (`SessionSnapshot::spelling_symbols`): VNI's digits while a word is composing, nothing otherwise, so the runtime never selects with a digit that should spell a mark.
    pub fn spelling_symbols(&self) -> &'static str {
        if self.method == InputMethod::Vni && self.is_composing() {
            VNI_DIGITS
        } else {
            ""
        }
    }

    /// The text the word commits as: the transformed keystrokes, or the keystrokes themselves once Esc locked them.
    pub fn preedit(&self) -> String {
        let mut display = String::new();
        self.preedit_into(&mut display);
        display
    }

    pub fn preedit_into(&self, display: &mut String) {
        display.clear();
        if self.raw_locked {
            display.push_str(&self.raw);
            return;
        }
        if self.raw.bytes().all(|byte| !byte.is_ascii_uppercase()) {
            self.transform_into(&self.raw, display);
            return;
        }
        let lower = self.transform(&self.raw.to_lowercase());
        let cased = self.transform(&self.raw);
        // vi 0.8.0 places tones wrongly on uppercase input, so the letters come from the lowercase run and only the case per position from the cased one. When the two runs disagree on length the positions cannot be matched, and the cased run is the only one that kept the case.
        if lower.chars().count() != cased.chars().count() {
            display.push_str(&cased);
            return;
        }
        display.reserve(lower.len());
        for (letter, case) in lower.chars().zip(cased.chars()) {
            if case.is_uppercase() {
                display.extend(letter.to_uppercase());
            } else {
                display.push(letter);
            }
        }
    }

    /// The keystrokes as the raw input (case kept in `raw_input_with_cases`, so host editing and scratch schemes rebuild the same word) and the display as the segmentation. Valid while a word is composing; no provider answers it.
    pub fn build_request(&self) -> QueryRequest {
        let mut request = QueryRequest::default();
        self.build_request_into(&mut request);
        request
    }

    pub fn build_request_into(&self, request: &mut QueryRequest) {
        request.scheme = SchemeType::Vietnamese;
        request.raw_input.clear();
        request.raw_input.extend(
            self.raw
                .bytes()
                .map(|byte| char::from(byte.to_ascii_lowercase())),
        );
        request.raw_input_with_cases.clone_from(&self.raw);
        request.normalized_input.clone_from(&request.raw_input);
        request.raw_segmentation.clone_from(&self.raw);
        self.preedit_into(&mut request.normalized_segmentation);
        request
            .segmentation
            .clone_from(&request.normalized_segmentation);
        request.valid = self.is_composing();
    }

    /// Keeps the keys `handle_key` would take, preferring the cased spelling when the host sent one; the raw lock is dropped because the keys changed.
    pub fn set_raw_input(&mut self, raw: &str, raw_with_cases: &str) {
        let source = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        self.reset();
        self.raw.reserve(source.len());
        for key in source.bytes() {
            if key.is_ascii_alphabetic() || self.claims_digit(key) {
                self.raw.push(char::from(key));
            }
        }
    }

    fn claims_digit(&self, key: u8) -> bool {
        self.method == InputMethod::Vni && key.is_ascii_digit() && self.is_composing()
    }

    fn transform(&self, keys: &str) -> String {
        let mut output = String::new();
        self.transform_into(keys, &mut output);
        output
    }

    fn transform_into(&self, keys: &str, output: &mut String) {
        let definition = match self.method {
            InputMethod::Telex => &vi::TELEX,
            InputMethod::Vni => &vi::VNI,
        };
        let style = match self.style {
            ToneStyle::Modern => AccentStyle::New,
            ToneStyle::Classic => AccentStyle::Old,
        };
        vi::transform_buffer_with_style(definition, style, keys.chars(), output);
    }
}


