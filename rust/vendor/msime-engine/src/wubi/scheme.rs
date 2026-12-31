//! 五笔按键处理（`R/schemes/wubi_scheme.*`）：字母 `a..=y`，`z` 在允许混输拼音或打开通配时收；最多四个字母，混输的拼音回退正在延长组字时最多 32 个。混输关闭且通配关掉时，组字开头的 `z` 打开临时拼音反查：之后的字母都是拼音，最多 32 个。

use crate::types::{QueryRequest, SchemeKey, SchemeType};

pub const MAX_CODE_LENGTH: usize = 4;
/// Long enough for any pinyin spelling, short enough to stay a composition rather than a paragraph.
pub const MAX_MIXED_CODE_LENGTH: usize = 32;

#[derive(Debug, Clone, Default)]
pub struct WubiScheme {
    raw: String,
    /// No wubi code uses `z`, but mixed input has to accept it: dropping it would not refuse a pinyin spelling, it would silently turn `zhongguo` into `hongguo`. It follows the setting rather than the last query because the letter can open a composition.
    mixed_pinyin_allowed: bool,
    /// A fifth letter is refused unless mixed input found that the table cannot answer the code in hand, so `nihao` can be finished while a fluent wubi typist sees no change.
    extended_length_allowed: bool,
    /// 混输关闭时由会话打开：组字以 `z` 开头就是临时拼音反查。五笔码不用 `z`，混输关闭时这个键原本被拒绝、交回宿主，所以占用它不会挡住任何五笔码。混输打开时 `z` 已经是拼音字母，会话会把这里关掉。
    pinyin_lookup_allowed: bool,
    /// `z` 通配：`z` 是未知码位，匹配码表该位置的任意一个字母。与混输无关，两条路都能让 `z` 进码；打开通配时会话关掉临时拼音反查，两条路不能同时占用这个键。
    z_wildcard: bool,
    /// 这次组字是 14 键打的：`raw` 里每一位是一组字母的代表字母（[`super::grid`]），不是确定的字母。由第一个键决定，组字清空时复位；14 键组字中不收确定的字母，26 键组字中也不收 14 键的组码，两种码不混在一串里。
    grid: bool,
}

/// 临时拼音反查的引导键。
pub const PINYIN_LOOKUP_PREFIX: u8 = b'z';

fn is_wubi_letter(lower: u8, mixed_pinyin_allowed: bool, z_wildcard: bool) -> bool {
    (b'a'..=b'y').contains(&lower) || (lower == b'z' && (mixed_pinyin_allowed || z_wildcard))
}

impl WubiScheme {
    pub fn new() -> Self {
        Self::default()
    }

    /// Clears the code and the extended-length allowance.
    pub fn reset(&mut self) {
        self.raw.clear();
        self.extended_length_allowed = false;
        self.grid = false;
    }

    /// 14 键的一键：`representative` 是这一组的代表字母（[`super::grid::representative`] 的结果）。26 键组字中、码已满四位或不是代表字母时不收。14 键组码不进混输拼音，也不开临时拼音反查，所以上限永远是四位。
    pub fn handle_grid_key(&mut self, representative: u8) -> bool {
        if super::grid::letters(representative).is_empty()
            || (!self.raw.is_empty() && !self.grid)
            || self.raw.len() >= MAX_CODE_LENGTH
        {
            return false;
        }
        self.grid = true;
        self.extended_length_allowed = false;
        self.raw.push(char::from(representative));
        true
    }

    /// 当前组字是 14 键打的组码。
    pub fn grid_composing(&self) -> bool {
        self.grid && !self.raw.is_empty()
    }

    /// Keys beyond the length limit or outside the alphabet are ignored, which the session reports as unhandled.
    pub fn handle_key(&mut self, key: SchemeKey) -> bool {
        match key {
            SchemeKey::Backspace => {
                let removed = self.raw.pop().is_some();
                if self.raw.is_empty() {
                    self.grid = false;
                }
                removed
            }
            // 14 键组字中硬件键盘的字母不并进组码：组码的每一位是一组，字母是确定的一个。
            SchemeKey::Letter(_) if self.grid_composing() => false,
            SchemeKey::Letter(letter) if letter.is_ascii_alphabetic() => {
                let lower = letter.to_ascii_lowercase();
                let opens_lookup = self.pinyin_lookup_allowed
                    && self.raw.is_empty()
                    && lower == PINYIN_LOOKUP_PREFIX;
                // 反查里的字母是拼音，`z` 和其余字母一样收下。
                let accepted = opens_lookup
                    || self.in_pinyin_lookup()
                    || is_wubi_letter(lower, self.mixed_pinyin_allowed, self.z_wildcard);
                if accepted && self.raw.len() < self.max_code_length() {
                    self.raw.push(char::from(lower));
                    true
                } else {
                    false
                }
            }
            SchemeKey::Letter(_)
            | SchemeKey::Apostrophe
            | SchemeKey::Semicolon
            | SchemeKey::Minus
            | SchemeKey::Symbol(_)
            | SchemeKey::Requery => false,
        }
    }

    /// Every string field is the raw code; valid when non-empty.
    pub fn build_request(&self) -> QueryRequest {
        let mut request = QueryRequest::default();
        self.build_request_into(&mut request);
        request
    }

    /// 将五笔请求写入已有存储，避免逐键刷新重复克隆同一码字符串。
    pub fn build_request_into(&self, request: &mut QueryRequest) {
        request.scheme = SchemeType::Wubi;
        request.raw_input.clone_from(&self.raw);
        request.raw_input_with_cases.clone_from(&self.raw);
        request.normalized_input.clone_from(&self.raw);
        request.raw_segmentation.clone_from(&self.raw);
        request.normalized_segmentation.clone_from(&self.raw);
        request.segmentation.clone_from(&self.raw);
        // 通配只在码里真有 `z` 时改走模式匹配；混输单独打开时永远走前缀范围扫描。14 键组码不含 `z`。
        request.wubi_z_wildcard = self.wildcard_query();
        request.wubi_grid = self.grid_composing();
        request.valid = !self.raw.is_empty();
    }

    pub fn preedit(&self) -> String {
        self.raw.clone()
    }

    /// 宿主编辑：转小写、只留字母表里的字母、按当前上限截断。C++ 在 `raw_input_with_cases` 非空时读它；转小写后两种拼写给出同一个码，传哪个都行。反查允许时，第一个字母是 `z` 的文本整段按反查收：字母全部保留，上限 32。
    pub fn set_raw_input(&mut self, raw: &str) {
        // 宿主编辑写回的是确定的字母，不是 14 键组码。
        self.grid = false;
        let lookup = self.pinyin_lookup_allowed
            && raw
                .bytes()
                .find(u8::is_ascii_alphabetic)
                .is_some_and(|first| first.to_ascii_lowercase() == PINYIN_LOOKUP_PREFIX);
        // 上限由新文本决定，不能读旧组字：旧组字是反查时 `max_code_length` 会给出 32。
        let limit = if lookup || self.extended_length_allowed {
            MAX_MIXED_CODE_LENGTH
        } else {
            MAX_CODE_LENGTH
        };
        let mixed_pinyin_allowed = self.mixed_pinyin_allowed;
        let z_wildcard = self.z_wildcard;
        self.raw.clear();
        self.raw.reserve(limit.min(raw.len()));
        self.raw.extend(
            raw.bytes()
                .map(|byte| byte.to_ascii_lowercase())
                .filter(|&lower| {
                    if lookup {
                        lower.is_ascii_lowercase()
                    } else {
                        is_wubi_letter(lower, mixed_pinyin_allowed, z_wildcard)
                    }
                })
                .take(limit)
                .map(char::from),
        );
    }

    /// 正好四个字母。更长的混输拼音是回退查询，不是完整的五笔码；反查里的字母是拼音，四个字母也不是完整五笔码。
    pub fn has_complete_code(&self) -> bool {
        self.raw.len() == MAX_CODE_LENGTH && !self.in_pinyin_lookup()
    }

    pub fn set_mixed_pinyin_allowed(&mut self, allowed: bool) {
        self.mixed_pinyin_allowed = allowed;
    }

    /// 打开或关闭 `z` 通配。只影响下一次按键与宿主编辑，已在组字里的文本不变。
    pub fn set_z_wildcard(&mut self, enabled: bool) {
        self.z_wildcard = enabled;
    }

    /// 打开或关闭 `z` 临时拼音反查。只决定下一次组字能否以 `z` 开头，已在组字中的文本不变。
    pub fn set_pinyin_lookup_allowed(&mut self, allowed: bool) {
        self.pinyin_lookup_allowed = allowed;
    }

    /// 当前组字是临时拼音反查：反查允许且组字以 `z` 开头。
    pub fn in_pinyin_lookup(&self) -> bool {
        self.pinyin_lookup_allowed && self.raw.as_bytes().first() == Some(&PINYIN_LOOKUP_PREFIX)
    }

    /// 当前组字是 `z` 通配查询：通配打开且码里确实有 `z`。
    pub fn wildcard_query(&self) -> bool {
        self.z_wildcard && self.raw.contains('z')
    }

    pub fn set_extended_length_allowed(&mut self, allowed: bool) {
        self.extended_length_allowed = allowed;
    }

    pub fn extended_length_allowed(&self) -> bool {
        self.extended_length_allowed
    }

    fn max_code_length(&self) -> usize {
        if self.extended_length_allowed || self.in_pinyin_lookup() {
            MAX_MIXED_CODE_LENGTH
        } else {
            MAX_CODE_LENGTH
        }
    }
}


