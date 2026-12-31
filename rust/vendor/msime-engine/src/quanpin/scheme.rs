//! Quanpin key handling and request building (`R/schemes/quanpin_scheme.cpp`, quanpin.md §3.5).

use crate::pinyin::active_helpcode::{detect_active_helpcode_length, strip_active_helpcodes};
use crate::pinyin::segment::{cut_pinyin_by_mode, join_segments, CutMode};
use crate::shuangpin::query::{apply_segmentation_cases_into, remove_manual_delimiters};
use crate::types::{QueryRequest, SchemeKey, SchemeType};

fn replace_string(target: &mut String, source: String) {
    if target.capacity() == 0 {
        *target = source;
    } else {
        target.clone_from(&source);
    }
}

/// 全拼部件辅助段的引导键，记进输入串（#11804）。
pub(crate) const COMPONENT_FILTER_MARKER: u8 = b'`';

/// 把输入串在第一个反引号处分成拼音和部件辅助段（不含反引号）；没有反引号时为 `None`。
pub(crate) fn split_component_filter(raw: &str) -> Option<(&str, &str)> {
    raw.split_once(char::from(COMPONENT_FILTER_MARKER))
}

#[derive(Debug, Clone, Default)]
pub struct QuanpinScheme {
    raw: String,
}

impl QuanpinScheme {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn reset(&mut self) {
        self.raw.clear();
    }

    /// Letters keep their case; `'` is appended unless the last character already is one; Backspace pops; Escape and Return reset.
    pub fn handle_key(&mut self, key: SchemeKey) -> bool {
        match key {
            SchemeKey::Letter(letter) if letter.is_ascii_alphabetic() => {
                self.raw.push(char::from(letter));
                true
            }
            SchemeKey::Apostrophe => {
                if !self.raw.ends_with('\'') {
                    self.raw.push('\'');
                    true
                } else {
                    false
                }
            }
            SchemeKey::Backspace => self.raw.pop().is_some(),
            // 部件辅助段的反引号：会话只在全拼完整、光标在末尾、选项打开时送来（`InputSession::component_filter_backtick_ready`）；一段组字里只有一个。
            SchemeKey::Symbol(COMPONENT_FILTER_MARKER)
                if !self.raw.is_empty()
                    && !self.raw.contains(char::from(COMPONENT_FILTER_MARKER)) =>
            {
                self.raw.push(char::from(COMPONENT_FILTER_MARKER));
                true
            }
            SchemeKey::Letter(_)
            | SchemeKey::Semicolon
            | SchemeKey::Minus
            | SchemeKey::Symbol(_)
            | SchemeKey::Requery => false,
        }
    }

    /// The correction-mode request (QS:142-155).
    pub fn build_request(&self) -> QueryRequest {
        let mut request = QueryRequest::default();
        self.build_request_into(&mut request);
        request
    }

    /// 将全拼请求写入已有存储，避免逐键刷新重复分配按键和切分字符串。
    pub fn build_request_into(&self, request: &mut QueryRequest) {
        self.build_request_into_with_mode(request, CutMode::Correction);
    }

    /// 按指定切分模式写入全拼请求；关闭全部纠错时直接使用字面切分，避免先按纠错别名切分再重切。
    pub fn build_request_into_with_mode(&self, request: &mut QueryRequest, mode: CutMode) {
        Self::build_request_from_raw_into_with_mode(&self.raw, &self.raw, mode, request);
    }

    /// 从原文直接写入查询请求，光标前缀查询不必创建临时方案。
    #[cfg(test)]
    pub fn build_request_from_raw_into(
        raw: &str,
        raw_with_cases: &str,
        request: &mut QueryRequest,
    ) {
        Self::build_request_from_raw_into_with_mode(
            raw,
            raw_with_cases,
            CutMode::Correction,
            request,
        );
    }

    /// 从原文直接按指定切分模式写入查询请求。
    pub fn build_request_from_raw_into_with_mode(
        raw: &str,
        raw_with_cases: &str,
        mode: CutMode,
        request: &mut QueryRequest,
    ) {
        request.scheme = SchemeType::Quanpin;
        let raw_with_cases = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        // 部件辅助段从反引号起到末尾：查询、切分、学词和云候选只看反引号前的拼音，原串留给预编辑和编辑光标。
        let (pinyin, pinyin_with_cases) = match split_component_filter(raw_with_cases) {
            Some((pinyin_with_cases, parts)) => {
                request.raw_input_with_helpcode_marks.clear();
                request
                    .raw_input_with_helpcode_marks
                    .push_str(raw_with_cases);
                request.component_filter_parts.clear();
                request.component_filter_parts.extend(
                    parts
                        .bytes()
                        .map(|byte| char::from(byte.to_ascii_lowercase())),
                );
                (
                    split_component_filter(raw).map_or(raw, |(pinyin, _)| pinyin),
                    pinyin_with_cases,
                )
            }
            None => {
                request.raw_input_with_helpcode_marks.clear();
                request.component_filter_parts.clear();
                (raw, raw_with_cases)
            }
        };
        request.raw_input.clear();
        request.raw_input.extend(
            pinyin
                .bytes()
                .map(|byte| char::from(byte.to_ascii_lowercase())),
        );
        request.raw_input_with_cases.clear();
        request.raw_input_with_cases.push_str(pinyin_with_cases);
        Self::apply_segmentation(request, mode);
    }

    /// The raw letters, case kept.
    pub fn preedit(&self) -> String {
        self.raw.clone()
    }

    /// Host editing replaces the composition; `raw_with_cases` wins when non-empty.
    pub fn set_raw_input(&mut self, raw: &str, raw_with_cases: &str) {
        let source = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        self.raw.clear();
        self.raw.reserve(source.len());
        self.raw.push_str(source);
    }

    /// Fill a request's segmentation fields from its raw input with the given cut (QS:82-139): active helpcodes stripped, cases re-applied, trailing `'` and helpcode letters re-appended.
    pub fn apply_segmentation(request: &mut QueryRequest, mode: CutMode) {
        // 关闭辅助码时，大写字母仍属于拼音原文，不能从切分中剥离。
        let helpcode_length = if request.enable_quanpin_helpcode {
            detect_active_helpcode_length(&request.raw_input, &request.raw_input_with_cases)
        } else {
            0
        };
        let normalized_source = if helpcode_length > 0 {
            strip_active_helpcodes(&request.raw_input, &request.raw_input_with_cases)
        } else {
            request.raw_input.clone()
        };

        let normalized_input = remove_manual_delimiters(&normalized_source);
        let normalized_input_is_empty = normalized_input.is_empty();
        replace_string(&mut request.normalized_input, normalized_input);
        let normalized_segmentation = if normalized_input_is_empty {
            String::new()
        } else {
            cut_pinyin_by_mode(&normalized_source, mode)
                .first()
                .map(|segments| join_segments(segments))
                .unwrap_or_default()
        };
        if normalized_segmentation.is_empty() {
            replace_string(&mut request.normalized_segmentation, normalized_source);
        } else {
            replace_string(
                &mut request.normalized_segmentation,
                normalized_segmentation,
            );
        }

        let cased = &request.raw_input_with_cases;
        let cased_source = if helpcode_length > 0 && cased.len() >= helpcode_length {
            &cased[..cased.len() - helpcode_length]
        } else {
            cased.as_str()
        };
        apply_segmentation_cases_into(
            &request.normalized_segmentation,
            cased_source,
            &mut request.raw_segmentation,
        );
        let raw_segmentation = &mut request.raw_segmentation;
        if cased_source.ends_with('\'') && !raw_segmentation.ends_with('\'') {
            raw_segmentation.push('\'');
        }
        if helpcode_length > 0 {
            raw_segmentation.push('\'');
            raw_segmentation.push_str(&cased[cased.len() - helpcode_length..]);
        }
        // 部件辅助段原样接在切分后面显示，和大写辅助码一样不参与切分。
        if let Some((_, parts)) = split_component_filter(&request.raw_input_with_helpcode_marks) {
            raw_segmentation.push(char::from(COMPONENT_FILTER_MARKER));
            raw_segmentation.push_str(parts);
        }
        request
            .segmentation
            .clone_from(&request.normalized_segmentation);
        request.valid = !normalized_input_is_empty;
    }

    /// Re-cut literally (greedy); what autocorrect suppression does to a request.
    pub fn apply_literal_segmentation(request: &mut QueryRequest) {
        Self::apply_segmentation(request, CutMode::Greedy)
    }
}


