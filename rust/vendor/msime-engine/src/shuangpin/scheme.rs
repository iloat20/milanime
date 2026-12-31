//! 双拼的按键处理（`R/schemes/shuangpin_scheme.cpp`，schemes-lang.md §1.8）。方案用得到 `;` 键时（微软双拼把 ing 放在 `;` 上，自定义方案可以把韵母或零声母编码的第二个键放在 `;` 上，见 `ShuangpinProfile::uses_semicolon_key`），自上一个 `'` 以来的片段长度为奇数时把 `;` 当作按键接受。

use super::mid_sentence::{
    accepts_semicolon_final_at, has_mid_sentence_helpcode, parse_mid_sentence_helpcodes,
    UppercaseTriggers, DIRECT_HELPCODE_SLASH, END_HELPCODE_MARKER, MID_SENTENCE_MARKER,
};
use super::query::{
    apply_segmentation_cases_into, effective_input_length, segment_input,
    to_quanpin_segmentation_into,
};
use super::ShuangpinProfile;
use crate::touch::{KeyGeometry, KeyTouch};
use crate::types::{QueryRequest, SchemeKey, SchemeType};
use std::sync::Arc;

pub struct ShuangpinScheme {
    profile: &'static ShuangpinProfile,
    raw: String,
    /// 大写字母开哪种辅助码段（句中或末尾），由会话按触发方式开关设置；`'` 与 `|` 段不受它影响。
    helpcode_uppercase_triggers: UppercaseTriggers,
    /// 与 `raw` 逐字节对齐的触点：小写字母和 `;` 带上按下时的触点，`'`、大写字母和辅助码标记是 `None`。一个触点都没有时保持为空，不为全 `None` 占位，所以桌面的每次按键不多一次分配。
    touches: Vec<Option<KeyTouch>>,
    /// 下一个入串的按键的触点，由会话在 `handle_key` 之前交来，`handle_key` 用掉或丢掉。
    pending_touch: Option<KeyTouch>,
    /// 触点所在的几何，没有注册几何时为 `None`，请求就不带触点。
    key_geometry: Option<Arc<KeyGeometry>>,
}

impl ShuangpinScheme {
    pub fn new(profile: &'static ShuangpinProfile) -> Self {
        Self {
            profile,
            raw: String::new(),
            helpcode_uppercase_triggers: UppercaseTriggers::default(),
            touches: Vec::new(),
            pending_touch: None,
            key_geometry: None,
        }
    }

    /// 宿主注册或清除的键位几何（会话转交）；布局或代次变化后旧触点失效，原按键串保留。
    pub fn set_key_geometry(&mut self, geometry: Option<Arc<KeyGeometry>>) {
        if self.key_geometry != geometry {
            self.touches.clear();
            self.pending_touch = None;
        }
        self.key_geometry = geometry;
    }

    /// 下一个按键的触点，只对紧接着的那一次 `handle_key` 有效。
    pub fn set_pending_touch(&mut self, touch: Option<KeyTouch>) {
        self.pending_touch = touch;
    }

    /// 记下刚入串的那个字节的触点，保持与 `raw` 对齐。
    fn push_touch(&mut self, touch: Option<KeyTouch>) {
        if self.touches.is_empty() {
            if touch.is_none() {
                return;
            }
            self.touches.resize(self.raw.len() - 1, None);
        }
        self.touches.push(touch);
        debug_assert_eq!(self.touches.len(), self.raw.len());
    }

    /// `ImeSession::configure_shuangpin_scheme` 的对应物：开关层算好归句中还是末尾后下发。
    pub fn set_helpcode_uppercase_triggers(&mut self, triggers: UppercaseTriggers) {
        self.helpcode_uppercase_triggers = triggers;
    }

    pub fn reset(&mut self) {
        self.raw.clear();
        self.touches.clear();
        self.pending_touch = None;
    }

    pub fn handle_key(&mut self, key: SchemeKey) -> bool {
        // 待用触点只属于这一次按键：没入串（被拒的 `;`、第二个 `'`）也丢掉。
        let touch = self.pending_touch.take();
        let pushed = match key {
            SchemeKey::Backspace => {
                if self.raw.pop().is_none() {
                    return false;
                }
                self.touches.truncate(self.raw.len());
                return true;
            }
            // A second consecutive `'` is refused, so `''` never forms from keys; a leading one is kept (:66-74).
            SchemeKey::Apostrophe => {
                if !self.raw.ends_with('\'') {
                    self.raw.push('\'');
                    None
                } else {
                    return false;
                }
            }
            SchemeKey::Semicolon => {
                if self.accepts_ing_key() {
                    self.raw.push(';');
                    touch
                } else {
                    return false;
                }
            }
            // 辅助码段标记：收不收由调用方按触发规则判断，这里只负责记下（scheme.cpp:72-92）。
            SchemeKey::Symbol(MID_SENTENCE_MARKER) => {
                self.raw.push(MID_SENTENCE_MARKER as char);
                None
            }
            SchemeKey::Symbol(END_HELPCODE_MARKER) => {
                self.raw.push(END_HELPCODE_MARKER as char);
                None
            }
            SchemeKey::Symbol(DIRECT_HELPCODE_SLASH) => {
                self.raw.push(DIRECT_HELPCODE_SLASH as char);
                None
            }
            // 大写字母是辅助码，不是音节里的键，不带触点。
            SchemeKey::Letter(letter) if letter.is_ascii_alphabetic() => {
                self.raw.push(char::from(letter));
                touch.filter(|_| letter.is_ascii_lowercase())
            }
            SchemeKey::Letter(_) | SchemeKey::Minus | SchemeKey::Symbol(_) | SchemeKey::Requery => {
                return false;
            }
        };
        self.push_touch(pushed);
        true
    }

    /// `;` 只能是一个音节的第二个键，即接在奇数长度的片段之后；大写段与末尾段不算这一节的键，
    /// 与 `contracts/mid_sentence_helpcode.h` 的 `AcceptsSemicolonFinalAt` 同一条规则。
    fn accepts_ing_key(&self) -> bool {
        if !self.profile.uses_semicolon_key() {
            return false;
        }
        accepts_semicolon_final_at(
            self.raw.as_bytes(),
            self.raw.len(),
            self.helpcode_uppercase_triggers,
        )
    }

    /// :97-121.
    pub fn build_request(&self) -> QueryRequest {
        let mut request = QueryRequest::default();
        self.build_request_into(&mut request);
        request
    }

    /// 将双拼请求写入已有存储，避免逐键刷新重复构建按键和切分字符串。
    pub fn build_request_into(&self, request: &mut QueryRequest) {
        Self::build_request_from_raw_into(
            self.profile,
            &self.raw,
            &self.raw,
            self.helpcode_uppercase_triggers,
            request,
        );
        // 只有整串都能按位置对上时才带触点：手打的 `'` 让纠错整句不纠，句中辅助码把输入串改写成去段串。其余情况一律是空 Vec，桌面请求逐字节不变。
        request.key_touches.clear();
        request.key_geometry = None;
        let Some(geometry) = &self.key_geometry else {
            return;
        };
        if request.valid
            && self.touches.iter().any(Option::is_some)
            && request.raw_input_with_helpcode_marks.is_empty()
            && request.raw_input.len() == self.touches.len()
            && !self.raw.contains('\'')
        {
            request.key_touches.extend_from_slice(&self.touches);
            request.key_geometry = Some(Arc::clone(geometry));
        }
    }

    /// 从原文直接写入查询请求，光标前缀查询不必创建临时方案。`triggers` 与敲键时的设置一致，
    /// 否则前缀查询与正式查询切出来的大写段不一样。
    pub fn build_request_from_raw_into(
        profile: &'static ShuangpinProfile,
        raw: &str,
        raw_with_cases: &str,
        triggers: UppercaseTriggers,
        request: &mut QueryRequest,
    ) {
        request.scheme = SchemeType::Shuangpin;
        let raw_with_cases = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        // 下游只认 `'` 分隔的双拼：每段（反引号、末尾或大写段）换成分隔符，约束与装饰单独带着，
        // 原串留在 `raw_input_with_helpcode_marks` 给宿主回读和显示（scheme.cpp:124-144）。
        let parse = has_mid_sentence_helpcode(raw_with_cases.as_bytes(), triggers)
            .then(|| parse_mid_sentence_helpcodes(raw_with_cases, profile, triggers));
        let input = parse
            .as_ref()
            .map_or(raw_with_cases, |parsed| parsed.input.as_str());
        request.raw_input.clear();
        request.raw_input.extend(
            input
                .bytes()
                .map(|byte| char::from(byte.to_ascii_lowercase())),
        );
        request.raw_input_with_cases.clear();
        request.raw_input_with_cases.push_str(input);
        match parse {
            Some(parsed) => {
                request.raw_input_with_helpcode_marks.clear();
                request
                    .raw_input_with_helpcode_marks
                    .push_str(raw_with_cases);
                request.syllable_helpcodes = parsed.helpcodes;
                request.end_helpcodes = parsed.end_helpcodes;
                request.helpcode_source_index = parsed.source_index;
                request.helpcode_decorations = parsed.decorations;
            }
            None => {
                request.raw_input_with_helpcode_marks.clear();
                request.syllable_helpcodes.clear();
                request.end_helpcodes.clear();
                request.helpcode_source_index.clear();
                request.helpcode_decorations.clear();
            }
        }
        request.valid = effective_input_length(&request.raw_input) > 0;
        if request.valid {
            let segmentation = segment_input(&request.raw_input, profile);
            apply_segmentation_cases_into(
                &segmentation,
                &request.raw_input_with_cases,
                &mut request.raw_segmentation,
            );
            to_quanpin_segmentation_into(
                &segmentation,
                profile,
                &mut request.normalized_segmentation,
            );
            request
                .segmentation
                .clone_from(&request.normalized_segmentation);
            // 查询键直接使用本轮已经转换的切分，避免再次切分和转全拼。
            request.normalized_input.clear();
            request
                .normalized_input
                .reserve(effective_input_length(&request.normalized_segmentation));
            for part in request.normalized_segmentation.split('\'') {
                request.normalized_input.push_str(part);
            }
        } else {
            request.raw_segmentation.clear();
            request.normalized_segmentation.clear();
            request.segmentation.clear();
            request.normalized_input.clear();
        }
    }

    pub fn preedit(&self) -> String {
        self.raw.clone()
    }

    pub fn set_raw_input(&mut self, raw: &str, raw_with_cases: &str) {
        let source = if raw_with_cases.is_empty() {
            raw
        } else {
            raw_with_cases
        };
        realign_touches(&mut self.touches, self.raw.as_bytes(), source.as_bytes());
        self.raw.clear();
        self.raw.reserve(source.len());
        self.raw.push_str(source);
    }

    /// 与 `preedit` 逐字节对齐的触点；一个都没有时为空。
    #[cfg(test)]
    pub(crate) fn touches(&self) -> &[Option<KeyTouch>] {
        &self.touches
    }
}

/// 宿主改写了输入串（光标处插入或删除、部分选词吃掉前缀、交出光标前的部分、撤销时补回前缀）：新旧串的公共后缀和公共前缀保留原来的触点，中间新出现的字节没有触点。先认后缀再在剩下的部分里认前缀：吃掉或补回前缀是确定的改动，`xpxp`（谢谢）选走第一个字剩下的 `xp` 必须对上后两键的触点，先认前缀会错拿刚选走那两键的。`hh` 这类相同的相邻字母在光标处删改时分不清是哪一个，触点可能互换，影响很小。
fn realign_touches(touches: &mut Vec<Option<KeyTouch>>, old: &[u8], new: &[u8]) {
    if touches.is_empty() {
        return;
    }
    debug_assert_eq!(touches.len(), old.len());
    let suffix = old
        .iter()
        .rev()
        .zip(new.iter().rev())
        .take_while(|(left, right)| left == right)
        .count();
    let prefix = old[..old.len() - suffix]
        .iter()
        .zip(&new[..new.len() - suffix])
        .take_while(|(left, right)| left == right)
        .count();
    touches.splice(
        prefix..old.len() - suffix,
        std::iter::repeat_n(None, new.len() - prefix - suffix),
    );
    if touches.iter().all(Option::is_none) {
        touches.clear();
    }
}


