//! 输入方案状态机（全拼 26 键）：按键路由、中文标点映射、空格转换、重复标点、
//! 成对标点自动补全/跨过、双击空格句号。
//!
//! 设计目标（v0.9.234「引擎方案化、宿主薄壳化」）：
//! - 这里拥有全部「按键 → 上屏动作」的决策与跨键状态；
//! - Kotlin 宿主只负责收集光标上下文/偏好标志、把按键送给这里，并按返回的命令
//!   操作 InputConnection 与引擎线程；
//! - 不依赖 Android / JNI 类型，可用 `cargo test` 完整回归。
//!
//! 命令协议（每个元素一条，制表符分隔）：
//! - `push_letter\t<engKey>`   把字母送入组词引擎（宿主维护 composing 展示态）
//! - `push_backspace`           组字中退格（引擎删一个字母）
//! - `select_first`             选中当前首选候选（空格上屏）
//! - `commit\t<text>`           直接上屏文本（英文/大写直通/重复标点）
//! - `commit_aux\t<text>[\t<closing>]`
//!                              标点等辅助上屏：组字中先选首选再上屏；可选自动补右半边
//! - `replace_before\t<text>\t<fallback>`
//!                              删除光标前 1 个字符并上屏 text；删除失败则上屏 fallback
//! - `delete_backward`          普通退格
//! - `dismiss_prediction`       联想态首次退格只退出联想
//! - `step_over\t<closing>`     成对右半边已存在时跨过

use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock};

pub const FLAG_CHINESE: u32 = 1 << 0;
pub const FLAG_SMART_PUNCT: u32 = 1 << 1;
pub const FLAG_PAIRED: u32 = 1 << 2;
pub const FLAG_CORNER_QUOTES: u32 = 1 << 3;
pub const FLAG_SPACE_CONVERT: u32 = 1 << 4;
pub const FLAG_DOUBLE_SPACE: u32 = 1 << 5;
pub const FLAG_COMPOSING: u32 = 1 << 6;
pub const FLAG_PREDICTION: u32 = 1 << 7;

const REPEAT_WINDOW_MS: i64 = 2000;
const DOUBLE_SPACE_WINDOW_MS: i64 = 500;
const PAIRED_STACK_LIMIT: usize = 16;

#[derive(Clone, Copy, Default)]
struct Flags(u32);

impl Flags {
    fn has(self, bit: u32) -> bool {
        self.0 & bit != 0
    }
}

#[derive(Default)]
pub struct SchemeSession {
    session: i64,
    session_bound: bool,
    /// (已上屏中文标点, 对应 ASCII, 输入会话)
    space_convert: Option<(char, char, i64)>,
    /// (最近上屏的智能 ASCII 标点, 输入会话, 时刻 ms)
    repeat: Option<(char, i64, i64)>,
    /// 成对左标点对应的右标点栈（尾在最后）
    paired: VecDeque<(String, i64)>,
    last_space_at: i64,
}

impl SchemeSession {
    fn clear_transient(&mut self) {
        self.space_convert = None;
        self.repeat = None;
    }

    /// 输入框切换/完成输入：全部状态清空
    pub fn reset_all(&mut self) {
        self.clear_transient();
        self.paired.clear();
        self.last_space_at = 0;
        self.session_bound = false;
        self.session = 0;
    }

    /// 外部上屏（候选选择、剪贴板、动作键等）与引擎 reset：清空空格转换/重复标点/双击空格，
    /// 保留成对标点栈（成对跨过依赖光标后字符校验，跨输入不误触发）。
    pub fn external_commit(&mut self) {
        self.clear_transient();
        self.last_space_at = 0;
    }

    /// 光标/选区发生移动：所有跨键状态失效
    pub fn cursor_moved(&mut self) {
        self.clear_transient();
        self.paired.clear();
        self.last_space_at = 0;
    }

    /// 处理一次按键。`before` 是光标前最多 2 个字符，`after` 是光标后最多 1 个字符；
    /// 只有空格/标点/退格等非字母键需要宿主读取并传入，字母键可传空串。
    pub fn on_key(
        &mut self,
        key: &str,
        flags: u32,
        before: &str,
        after: &str,
        now_ms: i64,
        session: i64,
    ) -> Vec<String> {
        if !self.session_bound || self.session != session {
            self.clear_transient();
            self.paired.clear();
            self.last_space_at = 0;
            self.session = session;
            self.session_bound = true;
        }
        let f = Flags(flags);
        let chinese = f.has(FLAG_CHINESE);
        let smart_pref = f.has(FLAG_SMART_PUNCT);
        let paired_pref = f.has(FLAG_PAIRED);
        let corner = f.has(FLAG_CORNER_QUOTES);
        let space_convert_pref = f.has(FLAG_SPACE_CONVERT);
        let double_space_pref = f.has(FLAG_DOUBLE_SPACE);
        let composing = f.has(FLAG_COMPOSING);
        let prediction = f.has(FLAG_PREDICTION);

        // 退格
        if key == "backspace" {
            self.last_space_at = 0;
            self.clear_transient();
            if chinese && prediction && !composing {
                return vec!["dismiss_prediction".to_string()];
            }
            if chinese && composing {
                return vec!["push_backspace".to_string()];
            }
            self.paired.clear();
            return vec!["delete_backward".to_string()];
        }

        // 空格
        if key == " " {
            self.repeat = None;
            if chinese && composing {
                self.space_convert = None;
                self.last_space_at = 0;
                return vec!["select_first".to_string()];
            }
            if let Some((mark, ascii, armed_session)) = self.space_convert.take() {
                if space_convert_pref
                    && chinese
                    && !composing
                    && armed_session == session
                    && before_chars_eq(before, mark)
                {
                    self.last_space_at = 0;
                    let replacement = replacement_text(mark, ascii).to_string();
                    return vec![replace_before(&replacement, " ", mark)];
                }
            }
            if double_space_pref
                && self.last_space_at > 0
                && now_ms >= self.last_space_at
                && now_ms - self.last_space_at <= DOUBLE_SPACE_WINDOW_MS
                && is_replaceable_space_context(before)
            {
                let replacement = if chinese { "。" } else { ". " };
                self.last_space_at = 0;
                return vec![replace_before(replacement, " ", ' ')];
            }
            self.last_space_at = if now_ms > 0 { now_ms } else { 0 };
            return vec![commit(" ")];
        }

        // 以下均为非空格键：空格转换/双击空格计时/非智能键的重复标点快照全部失效
        self.last_space_at = 0;
        self.space_convert = None;
        let key_chars: Vec<char> = key.chars().collect();
        if key_chars.len() != 1 {
            self.repeat = None;
            return Vec::new();
        }
        let c = key_chars[0];
        let is_smart = is_smart_key(c);
        if !is_smart {
            self.repeat = None;
        }

        // 字母键：全拼直接送入引擎；英文/中文空闲大写直通
        if c.is_ascii_alphabetic() {
            if !chinese {
                return vec![commit(key)];
            }
            if c.is_ascii_uppercase() && !composing {
                return vec![commit(key)];
            }
            let lower = c.to_ascii_lowercase();
            return vec![format!("push_letter\t{lower}")];
        }

        // 标点/数字/符号
        let mapped: String = if chinese {
            map_chinese(key, corner)
        } else {
            map_english(key)
        };

        // 1) 重复标点：智能 ASCII 标点刚上屏后紧接着再按同一个键，改成中文标点
        if is_smart {
            if let Some((snap_ascii, armed_session, armed_at)) = self.repeat.take() {
                let fresh = armed_session == session
                    && session > 0
                    && now_ms >= armed_at
                    && now_ms - armed_at <= REPEAT_WINDOW_MS;
                if smart_pref
                    && chinese
                    && !composing
                    && !prediction
                    && snap_ascii == c
                    && fresh
                    && before_chars_eq(before, c)
                {
                    if let Some(repeat_chinese) = chinese_for_smart(c) {
                        return vec![replace_before(&repeat_chinese.to_string(), &mapped, c)];
                    }
                }
            }
        }

        // 2) 成对标点：设置关闭或切到英文时清空已有栈
        if !(chinese && paired_pref) {
            self.paired.clear();
        } else if !composing && is_closing_char(&mapped) {
            if let Some((top, top_session)) = self.paired.back().cloned() {
                if top == mapped && top_session == session && session > 0 && after.starts_with(&mapped) {
                    self.paired.pop_back();
                    return vec![format!("step_over\t{mapped}")];
                }
                // 右半边不匹配/会话不符：按原策略清空栈后走普通标点
                self.paired.clear();
            }
        }

        // 3) 智能 ASCII 标点：前一个字符是 ASCII 字母数字时直通英文标点并记下重复快照
        if chinese
            && !composing
            && smart_pref
            && is_smart
            && preceding_ascii_alnum(before)
            && chinese_for_smart(c).is_some()
        {
            if session > 0 && now_ms > 0 {
                self.repeat = Some((c, session, now_ms));
            }
            return vec![commit(key)];
        }

        // 4) 成对标点自动补全：左半边上屏后追加右半边并压栈
        if chinese && paired_pref {
            if let Some(closing) = paired_completion(&mapped) {
                if session > 0 {
                    if self.paired.len() >= PAIRED_STACK_LIMIT {
                        self.paired.pop_front();
                    }
                    self.paired.push_back((closing.to_string(), session));
                }
                return vec![format!("commit_aux\t{mapped}\t{closing}")];
            }
        }

        // 5) 普通标点上屏；开启空格转换时记下可转换标点
        if chinese && space_convert_pref && is_single_char(&mapped) {
            let mark = mapped.chars().next().unwrap();
            if let Some(ascii) = ascii_for(mark) {
                self.space_convert = Some((mark, ascii, session));
            }
        }
        vec![format!("commit_aux\t{mapped}")]
    }
}

fn commit(text: &str) -> String {
    format!("commit\t{text}")
}

fn replace_before(text: &str, fallback: &str, expected: char) -> String {
    format!("replace_before\t{text}\t{fallback}\t{expected}")
}

fn is_single_char(s: &str) -> bool {
    s.chars().count() == 1
}

fn is_smart_key(c: char) -> bool {
    matches!(c, ',' | '.' | ':')
}

/// 与旧 PunctuationStylePolicy.mapChinese 保持一致。
pub fn map_chinese(key: &str, corner_quotes: bool) -> String {
    let out = match key {
        "," => "，",
        "." => "。",
        "?" => "？",
        "!" => "！",
        ":" => "：",
        ";" => "；",
        "(" => "（",
        ")" => "）",
        "~" => "～",
        "“" => if corner_quotes { "『" } else { "“" },
        "”" => if corner_quotes { "』" } else { "”" },
        "‘" => if corner_quotes { "「" } else { "‘" },
        "’" => if corner_quotes { "」" } else { "’" },
        other => other,
    };
    out.to_string()
}

/// 与旧 ImeService.mapEnglishPunctuation 保持一致。
pub fn map_english(key: &str) -> String {
    match key {
        "，" => ",",
        "。" => ".",
        "？" => "?",
        "！" => "!",
        "、" => ",",
        "：" => ":",
        "；" => ";",
        "（" => "(",
        "）" => ")",
        "《" => "<",
        "》" => ">",
        "〈" => "<",
        "〉" => ">",
        "【" | "〖" => "[",
        "】" | "〗" => "]",
        "“" | "”" | "『" | "』" => "\"",
        "‘" | "’" | "「" | "」" => "'",
        "￥" => "¥",
        other => other,
    }
    .to_string()
}

/// 智能标点键重复时输出的中文标点。
fn chinese_for_smart(c: char) -> Option<char> {
    match c {
        ',' => Some('，'),
        '.' => Some('。'),
        ':' => Some('：'),
        _ => None,
    }
}

/// 与旧 SpaceConvertPolicy.asciiFor 一致：中文标点 → 对应 ASCII。
fn ascii_for(mark: char) -> Option<char> {
    match mark {
        '。' => Some('.'),
        '，' => Some(','),
        '、' => Some(','),
        '！' => Some('!'),
        '？' => Some('?'),
        '；' => Some(';'),
        '：' => Some(':'),
        '“' | '”' => Some('"'),
        '‘' | '’' => Some('\''),
        '「' | '」' => Some('\''),
        '『' | '』' => Some('"'),
        '（' => Some('('),
        '）' => Some(')'),
        '《' => Some('<'),
        '》' => Some('>'),
        '〈' => Some('<'),
        '〉' => Some('>'),
        '【' | '〖' => Some('['),
        '】' | '〗' => Some(']'),
        _ => None,
    }
}

/// 分句、句末标点在英文里后面本来要接空格；顿号只转逗号、不补空格。
fn replacement_text(mark: char, ascii: char) -> String {
    let trails = matches!(ascii, ',' | '.' | '!' | '?' | ';' | ':') && mark != '、';
    if trails { format!("{ascii} ") } else { ascii.to_string() }
}

fn before_chars_eq(before: &str, mark: char) -> bool {
    let mut chars = before.chars().rev();
    matches!(chars.next(), Some(c) if c == mark)
}

/// 双击空格前上下文：前一个是空格，且再前一个既不是空白也不是控制字符。
fn is_replaceable_space_context(before: &str) -> bool {
    let mut it = before.chars().rev();
    let Some(last) = it.next() else { return false };
    if last != ' ' {
        return false;
    }
    let Some(prev) = it.next() else { return false };
    !prev.is_whitespace() && !prev.is_control()
}

fn preceding_ascii_alnum(before: &str) -> bool {
    before.chars().last().is_some_and(|c| c.is_ascii_alphanumeric())
}

fn is_closing_char(s: &str) -> bool {
    matches!(
        s,
        "）" | ")" | "】" | "]" | "》" | ">" | "」" | "』" | "”" | "’" | "〉" | "〗" | "〕" | "｝" | "}"
    )
}

/// 成对左半边 → 自动补全的右半边。
fn paired_completion(mapped: &str) -> Option<&'static str> {
    if !is_single_char(mapped) {
        return None;
    }
    match mapped {
        "（" | "(" => Some("）"),
        "【" | "[" => Some("】"),
        "《" | "<" => Some("》"),
        "“" => Some("”"),
        "‘" => Some("’"),
        "「" => Some("」"),
        "『" => Some("』"),
        "〈" => Some("〉"),
        "〖" => Some("〗"),
        _ => None,
    }
}

static GLOBAL_SCHEME: OnceLock<Mutex<SchemeSession>> = OnceLock::new();

fn global_scheme() -> &'static Mutex<SchemeSession> {
    GLOBAL_SCHEME.get_or_init(|| Mutex::new(SchemeSession::default()))
}

fn lock_scheme() -> std::sync::MutexGuard<'static, SchemeSession> {
    match global_scheme().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    }
}

/// JNI 入口：重置会话（输入框切换/语言切换/完成输入），并把新输入会话绑定到状态机。
pub fn reset_global(session: i64) {
    let mut s = lock_scheme();
    s.reset_all();
    if session > 0 {
        s.session = session;
        s.session_bound = true;
    }
}

/// JNI 入口：宿主侧外部上屏（候选/剪贴板/动作键）。
pub fn external_commit_global() {
    lock_scheme().external_commit();
}

/// JNI 入口：光标/选区移动；只接受当前输入会话，迟到的旧会话回调直接忽略。
pub fn cursor_moved_global(session: i64) {
    let mut s = lock_scheme();
    if session > 0 && s.session_bound && s.session != session {
        return;
    }
    s.cursor_moved();
}

/// JNI 入口：按键路由。
pub fn key_global(
    key: &str,
    flags: u32,
    before: &str,
    after: &str,
    now_ms: i64,
    session: i64,
) -> Vec<String> {
    lock_scheme().on_key(key, flags, before, after, now_ms, session)
}

#[cfg(test)]
mod tests {
    use super::*;

    const ZH: u32 = FLAG_CHINESE;

    fn key(s: &mut SchemeSession, k: &str, flags: u32, before: &str, after: &str, now: i64, session: i64) -> Vec<String> {
        s.on_key(k, flags, before, after, now, session)
    }

    #[test]
    fn letters_route_by_language_composing_and_case() {
        let mut s = SchemeSession::default();
        // 中文小写：送引擎
        assert_eq!(key(&mut s, "n", ZH, "", "", 100, 1), vec!["push_letter\tn"]);
        // 中文组字中大写：按小写送引擎
        assert_eq!(key(&mut s, "I", ZH | FLAG_COMPOSING, "", "", 110, 1), vec!["push_letter\ti"]);
        // 中文空闲大写：直通
        assert_eq!(key(&mut s, "I", ZH, "", "", 120, 1), vec!["commit\tI"]);
        // 英文：直通原样大小写
        assert_eq!(key(&mut s, "n", 0, "", "", 130, 1), vec!["commit\tn"]);
        assert_eq!(key(&mut s, "N", 0, "", "", 140, 1), vec!["commit\tN"]);
    }

    #[test]
    fn space_selects_first_while_composing_and_clears_state() {
        let mut s = SchemeSession::default();
        let f = ZH | FLAG_COMPOSING | FLAG_SPACE_CONVERT;
        assert_eq!(key(&mut s, " ", f, "", "", 1000, 1), vec!["select_first"]);
        // 组字中空格不进入双击计时
        let out = key(&mut s, " ", ZH | FLAG_DOUBLE_SPACE, "。", "", 1200, 1);
        assert_eq!(out, vec!["commit\t "]);
    }

    #[test]
    fn backspace_dismiss_prediction_then_composing_then_delete() {
        let mut s = SchemeSession::default();
        assert_eq!(
            key(&mut s, "backspace", ZH | FLAG_PREDICTION, "", "", 1, 1),
            vec!["dismiss_prediction"]
        );
        assert_eq!(
            key(&mut s, "backspace", ZH | FLAG_COMPOSING, "", "", 2, 1),
            vec!["push_backspace"]
        );
        assert_eq!(key(&mut s, "backspace", ZH, "", "", 3, 1), vec!["delete_backward"]);
        // 英文模式不退联想
        assert_eq!(
            key(&mut s, "backspace", FLAG_PREDICTION, "", "", 4, 1),
            vec!["delete_backward"]
        );
    }

    #[test]
    fn punctuation_maps_chinese_english_and_corner_quotes() {
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, ",", ZH, "", "", 1, 1), vec!["commit_aux\t，"]);
        assert_eq!(key(&mut s, "“", ZH | FLAG_CORNER_QUOTES, "", "", 2, 1), vec!["commit_aux\t『"]);
        assert_eq!(key(&mut s, "“", ZH, "", "", 3, 1), vec!["commit_aux\t“"]);
        assert_eq!(key(&mut s, ",", 0, "", "", 4, 1), vec!["commit_aux\t,"]);
        assert_eq!(key(&mut s, "，", 0, "", "", 5, 1), vec!["commit_aux\t,"]);
        assert_eq!(key(&mut s, "1", ZH, "", "", 6, 1), vec!["commit_aux\t1"]);
    }

    #[test]
    fn paired_open_pushes_and_closing_steps_over_only_when_following_matches() {
        let mut s = SchemeSession::default();
        let flags = ZH | FLAG_PAIRED;
        // 左括号：自动补全并压栈
        assert_eq!(key(&mut s, "(", flags, "", "", 1, 7), vec!["commit_aux\t（\t）"]);
        // 右括号：光标后是 ） → 跨过
        assert_eq!(key(&mut s, ")", flags, "", "）", 2, 7), vec!["step_over\t）"]);
        // 栈已空：普通上屏
        assert_eq!(key(&mut s, ")", flags, "", "）", 3, 7), vec!["commit_aux\t）"]);
        // 光标后不匹配：清栈后普通上屏
        assert_eq!(key(&mut s, "(", flags, "", "", 4, 7), vec!["commit_aux\t（\t）"]);
        assert_eq!(key(&mut s, ")", flags, "", "x", 5, 7), vec!["commit_aux\t）"]);
        assert_eq!(key(&mut s, ")", flags, "", "）", 6, 7), vec!["commit_aux\t）"]);
        // 关闭成对补全：不再自动补/跨过，栈清空
        assert_eq!(key(&mut s, "(", ZH, "", "", 7, 7), vec!["commit_aux\t（"]);
        assert_eq!(key(&mut s, ")", flags, "", "）", 8, 7), vec!["commit_aux\t）"]);
    }

    #[test]
    fn paired_step_over_requires_same_session_and_resets_on_cursor_move() {
        let mut s = SchemeSession::default();
        let flags = ZH | FLAG_PAIRED;
        assert_eq!(key(&mut s, "(", flags, "", "", 1, 3), vec!["commit_aux\t（\t）"]);
        s.cursor_moved();
        assert_eq!(key(&mut s, ")", flags, "", "）", 2, 3), vec!["commit_aux\t）"]);
        assert_eq!(key(&mut s, "(", flags, "", "", 3, 3), vec!["commit_aux\t（\t）"]);
        // 新会话自动清空
        assert_eq!(key(&mut s, ")", flags, "", "）", 4, 4), vec!["commit_aux\t）"]);
    }

    #[test]
    fn smart_ascii_punctuation_and_repeat_window() {
        let flags = ZH | FLAG_SMART_PUNCT | FLAG_SPACE_CONVERT;
        let mut s = SchemeSession::default();
        // 光标前是字母数字：智能 ASCII 直通，并记快照
        assert_eq!(key(&mut s, ",", flags, "a", "", 1000, 5), vec!["commit\t,"]);
        // 2 秒内紧接着再按同一个键且光标前还是逗号：删掉逗号换成中文逗号
        assert_eq!(key(&mut s, ",", flags, ",", "", 1500, 5), vec!["replace_before\t，\t，\t,"]);
        // 快照已消费，第三次按不会继续替换
        assert_eq!(key(&mut s, ",", flags, ",", "", 1600, 5), vec!["commit_aux\t，"]);
        // 宿主传入光标前 2 个字符时，只看最后一个字符是否仍是刚上屏的半角标点
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, ".", flags, "ab", "", 100, 5), vec!["commit\t."]);
        assert_eq!(key(&mut s, ".", flags, "b.", "", 200, 5), vec!["replace_before\t。\t。\t."]);
    }

    #[test]
    fn repeat_rejects_timeout_context_and_prediction() {
        let flags = ZH | FLAG_SMART_PUNCT;
        // 超时
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, ".", flags, "x", "", 100, 5), vec!["commit\t."]);
        assert_eq!(key(&mut s, ".", flags, ".", "", 2201, 5), vec!["commit_aux\t。"]);
        // 光标前不是同一个逗号
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, ",", flags, "x", "", 100, 5), vec!["commit\t,"]);
        assert_eq!(key(&mut s, ",", flags, "a", "", 200, 5), vec!["commit\t,"]);
        // 联想态不允许智能 ASCII/重复
        let mut s = SchemeSession::default();
        let pred = flags | FLAG_PREDICTION;
        assert_eq!(key(&mut s, ":", pred, "a", "", 100, 5), vec!["commit\t:"]);
        // 中文输入法下，前一个非 ASCII 直接出中文标点
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, ",", flags, "你", "", 100, 5), vec!["commit_aux\t，"]);
    }

    #[test]
    fn space_converts_armed_punctuation_only_with_matching_context() {
        let flags = ZH | FLAG_SPACE_CONVERT | FLAG_DOUBLE_SPACE | FLAG_SMART_PUNCT;
        let mut s = SchemeSession::default();
        // 先上屏中文逗号（光标前是中文）
        assert_eq!(key(&mut s, ",", flags, "你", "", 100, 1), vec!["commit_aux\t，"]);
        // 按空格：光标前是「，」且会话一致 → 替换成 ", "
        assert_eq!(key(&mut s, " ", flags, "，", "", 200, 1), vec!["replace_before\t, \t \t，"]);
        // 转换状态已消费
        assert_eq!(key(&mut s, " ", flags, "，", "", 300, 1), vec!["commit\t "]);

        // 光标前不匹配 → 不转换
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "!", flags, "你", "", 100, 1), vec!["commit_aux\t！"]);
        assert_eq!(key(&mut s, " ", flags, "x", "", 200, 1), vec!["commit\t "]);

        // 关闭空格转换 → 不记状态
        let mut s = SchemeSession::default();
        let no_conv = ZH | FLAG_DOUBLE_SPACE;
        assert_eq!(key(&mut s, ".", no_conv, "你", "", 100, 1), vec!["commit_aux\t。"]);
        assert_eq!(key(&mut s, " ", no_conv, "。", "", 200, 1), vec!["commit\t "]);
    }

    #[test]
    fn non_space_key_clears_armed_space_conversion() {
        let flags = ZH | FLAG_SPACE_CONVERT;
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "?", flags, "你", "", 1, 1), vec!["commit_aux\t？"]);
        // 中间输入字母：清掉转换状态
        assert_eq!(key(&mut s, "a", flags, "", "", 2, 1), vec!["push_letter\ta"]);
        assert_eq!(key(&mut s, " ", flags, "？", "", 3, 1), vec!["commit\t "]);
    }

    #[test]
    fn double_space_replaces_in_english_and_chinese_when_enabled() {
        // 英文模式双击空格 → ". "
        let flags = FLAG_DOUBLE_SPACE;
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, " ", flags, "hi", "", 1000, 1), vec!["commit\t "]);
        assert_eq!(key(&mut s, " ", flags, "hi ", "", 1400, 1), vec!["replace_before\t. \t \t "]);
        // 超时 → 普通空格
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, " ", flags, "hi", "", 1000, 1), vec!["commit\t "]);
        assert_eq!(key(&mut s, " ", flags, "hi ", "", 1601, 1), vec!["commit\t "]);
        // 中文模式启用双击空格 → "。"
        let zh_flags = ZH | FLAG_DOUBLE_SPACE;
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, " ", zh_flags, "好", "", 1000, 1), vec!["commit\t "]);
        assert_eq!(key(&mut s, " ", zh_flags, "好 ", "", 1300, 1), vec!["replace_before\t。\t \t "]);
        // 前一个也是空白或句首空格 → 不替换
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, " ", zh_flags, "  ", "", 1000, 1), vec!["commit\t "]);
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, " ", zh_flags, " ", "", 1000, 1), vec!["commit\t "]);
        // 关闭双空格但中文：普通空格
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, " ", ZH, "好", "", 1000, 1), vec!["commit\t "]);
        assert_eq!(key(&mut s, " ", ZH, "好 ", "", 1300, 1), vec!["commit\t "]);
    }

    #[test]
    fn external_commit_and_reset_clear_expected_state() {
        let flags = ZH | FLAG_SPACE_CONVERT | FLAG_DOUBLE_SPACE;
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "!", flags, "你", "", 1, 1), vec!["commit_aux\t！"]);
        s.external_commit();
        assert_eq!(key(&mut s, " ", flags, "！", "", 2, 1), vec!["commit\t "]);
        // 重置后会话绑定与状态全部清空
        assert_eq!(key(&mut s, "(", ZH | FLAG_PAIRED, "", "", 3, 1), vec!["commit_aux\t（\t）"]);
        s.reset_all();
        assert_eq!(key(&mut s, ")", ZH | FLAG_PAIRED, "", "）", 4, 1), vec!["commit_aux\t）"]);
    }

    #[test]
    fn paired_stack_is_bounded() {
        let flags = ZH | FLAG_PAIRED;
        let mut s = SchemeSession::default();
        for i in 0..(PAIRED_STACK_LIMIT + 4) {
            assert_eq!(key(&mut s, "(", flags, "", "", i as i64, 1), vec!["commit_aux\t（\t）"]);
        }
        assert_eq!(s.paired.len(), PAIRED_STACK_LIMIT);
        assert_eq!(key(&mut s, ")", flags, "", "）", 100, 1), vec!["step_over\t）"]);
    }
    #[test]
    fn full_punctuation_tables_match_legacy() {
        assert_eq!(map_chinese("~", false), "～");
        assert_eq!(map_chinese("(", false), "（");
        assert_eq!(map_chinese(")", false), "）");
        assert_eq!(map_chinese("’", true), "」");
        assert_eq!(map_chinese("、", false), "、");
        assert_eq!(map_english("￥"), "¥");
        assert_eq!(map_english("《"), "<");
        assert_eq!(map_english("“"), "\"");
        assert_eq!(map_english("‘"), "'");
        assert_eq!(map_english("〈"), "<");
        assert_eq!(map_english("〖"), "[");
        assert_eq!(map_english("〗"), "]");
        assert_eq!(map_english("；"), ";");
    }

    #[test]
    fn corner_quotes_pair_completion_and_conversion() {
        let flags = ZH | FLAG_CORNER_QUOTES | FLAG_PAIRED | FLAG_SPACE_CONVERT | FLAG_DOUBLE_SPACE;
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "“", flags, "你", "", 1, 1), vec!["commit_aux\t『\t』"]);
        assert_eq!(key(&mut s, "”", flags, "", "』", 2, 1), vec!["step_over\t』"]);
        // 空格转换：句号补空格，顿号只转逗号不补空格，括号只转 ASCII
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "。", flags, "你", "", 1, 1), vec!["commit_aux\t。"]);
        assert_eq!(key(&mut s, " ", flags, "。", "", 2, 1), vec!["replace_before\t. \t \t。"]);
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "、", flags, "你", "", 1, 1), vec!["commit_aux\t、"]);
        assert_eq!(key(&mut s, " ", flags, "、", "", 2, 1), vec!["replace_before\t,\t \t、"]);
        let mut s = SchemeSession::default();
        // 括号由成对开关接管，不进入空格转换；关闭成对后测试括号转换
        let no_pair_flags = ZH | FLAG_SPACE_CONVERT | FLAG_DOUBLE_SPACE;
        assert_eq!(key(&mut s, "（", no_pair_flags, "你", "", 1, 1), vec!["commit_aux\t（"]);
        assert_eq!(key(&mut s, " ", no_pair_flags, "（", "", 2, 1), vec!["replace_before\t(\t \t（"]);
    }

    #[test]
    fn external_commit_preserves_paired_stack_but_cursor_move_clears_it() {
        let flags = ZH | FLAG_PAIRED;
        let mut s = SchemeSession::default();
        assert_eq!(key(&mut s, "《", flags, "", "", 1, 2), vec!["commit_aux\t《\t》"]);
        s.external_commit();
        assert_eq!(key(&mut s, "》", flags, "", "》", 2, 2), vec!["step_over\t》"]);
        assert_eq!(key(&mut s, "《", flags, "", "", 3, 2), vec!["commit_aux\t《\t》"]);
        s.cursor_moved();
        assert_eq!(key(&mut s, "》", flags, "", "》", 4, 2), vec!["commit_aux\t》"]);
    }


    #[test]
    fn reset_binds_session_and_stale_cursor_move_is_ignored() {
        reset_global(5);
        let f = ZH | FLAG_PAIRED;
        assert_eq!(key(&mut lock_scheme(), "（", f, "", "", 100, 5), vec!["commit_aux\t（\t）"]);
        // 旧会话的 cursor move 不得清掉新会话的成对栈
        cursor_moved_global(4);
        assert!(lock_scheme().paired.len() == 1);
        cursor_moved_global(5);
        assert!(lock_scheme().paired.is_empty());
        reset_global(6);
        assert_eq!(key(&mut lock_scheme(), "（", f, "", "", 110, 6), vec!["commit_aux\t（\t）"]);
    }
}