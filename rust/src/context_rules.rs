//! 万象式轻量上下文规则（v0.9.155）：
//! 1. 数字后量词调频：刚上屏内容以阿拉伯数字结尾时，输入匹配量词拼音的候选提到首位（1 + jin → 斤）；
//! 2. 回头码掉头：上屏一个词后整段退格删光，再重打同一编码时把上次选中的词放到第二位，
//!    方便用户直接改选之前被排序压住的另一个候选。

use crate::cuoyin::normalize_code;
use msime_engine::NextWordIndex;

/// 数字后常用量词/单位：无调拼音码 → 目标词。
const CLASSIFIER_BY_CODE: &[(&str, &str)] = &[
    ("ge", "个"),
    ("jin", "斤"),
    ("sui", "岁"),
    ("tian", "天"),
    ("ri", "日"),
    ("yue", "月"),
    ("nian", "年"),
    ("hao", "号"),
    ("yuan", "元"),
    ("jiao", "角"),
    ("fen", "分"),
    ("miao", "秒"),
    ("mi", "米"),
    ("li", "里"),
    ("gongli", "公里"),
    ("ke", "克"),
    ("gongjin", "公斤"),
    ("dun", "吨"),
    ("kuai", "块"),
    ("zhang", "张"),
    ("tiao", "条"),
    ("ben", "本"),
    ("wei", "位"),
    ("ming", "名"),
    ("ci", "次"),
    ("bei", "倍"),
    ("zhou", "周"),
    ("dian", "点"),
    ("liang", "辆"),
    ("jian", "件"),
    ("tao", "套"),
    ("shuang", "双"),
    ("dui", "对"),
    ("tou", "头"),
    ("xiaoshi", "小时"),
    ("fenzhong", "分钟"),
    ("pingfangmi", "平方米"),
];

pub fn classifier_for_code(code: &str) -> Option<&'static str> {
    CLASSIFIER_BY_CODE
        .iter()
        .find(|(c, _)| *c == code)
        .map(|(_, w)| *w)
}

fn context_ends_with_digit(context: &str) -> bool {
    context
        .chars()
        .rev()
        .find(|c| !c.is_whitespace())
        .map(|c| c.is_ascii_digit() || ('０'..='９').contains(&c))
        .unwrap_or(false)
}

fn move_word_to_front(candidates: &mut Vec<String>, sources: &mut Vec<u8>, word: &str) -> bool {
    let Some(pos) = candidates.iter().position(|w| w == word) else {
        return false;
    };
    move_index_to_front(candidates, sources, pos)
}

fn move_index_to_front(candidates: &mut Vec<String>, sources: &mut Vec<u8>, pos: usize) -> bool {
    if pos == 0 || pos >= candidates.len() {
        return false;
    }
    let w = candidates.remove(pos);
    candidates.insert(0, w);
    if pos < sources.len() {
        let s = sources.remove(pos);
        sources.insert(0, s);
    } else if !sources.is_empty() {
        sources.insert(0, 0);
    }
    true
}


fn is_han(c: char) -> bool {
    ('\u{4E00}'..='\u{9FFF}').contains(&c)
}

/// 前词语境调频：从已上屏上下文尾部取最多 4 个汉字作为前词后缀，查 NWX1 下一词表；
/// 若当前候选池里存在搭配下一词，把排名最靠前的一个提到首位（如「工作」后打 jingli → 经历）。
/// 只重排当前已有候选，不新增词，避免上下文表把生词塞进候选栏。
pub fn promote_context_next_word(
    index: &NextWordIndex,
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
) -> bool {
    if candidates.is_empty() || context.is_empty() {
        return false;
    }
    // 末尾最多 4 个汉字；trailing[0] 是紧跟光标的末字。栈上缓冲构造后缀，零分配。
    let mut trailing = ['\0'; 4];
    let mut trailing_len = 0usize;
    for ch in context.chars().rev() {
        if !is_han(ch) {
            break;
        }
        trailing[trailing_len] = ch;
        trailing_len += 1;
        if trailing_len == trailing.len() {
            break;
        }
    }
    if trailing_len == 0 {
        return false;
    }
    let mut suffix_buf = [0u8; 16];
    for len in (1..=trailing_len).rev() {
        let mut suffix_len = 0usize;
        for idx in (0..len).rev() {
            let mut ch_buf = [0u8; 4];
            let encoded = trailing[idx].encode_utf8(&mut ch_buf).as_bytes();
            suffix_buf[suffix_len..suffix_len + encoded.len()].copy_from_slice(encoded);
            suffix_len += encoded.len();
        }
        let suffix = std::str::from_utf8(&suffix_buf[..suffix_len]).unwrap_or("");
        let mut hit_pos = None;
        index.visit(suffix, 24, |_, next, _| {
            if let Some(pos) = candidates.iter().position(|w| w == next) {
                hit_pos = Some(pos);
                false
            } else {
                true
            }
        });
        if let Some(pos) = hit_pos {
            return move_index_to_front(candidates, sources, pos);
        }
        // 最长匹配前词没有任何候选命中时，再尝试更短后缀（例如「今天天气」→「天气」）。
    }
    false
}

/// 数字后量词调频：仅当上下文（最近上屏文本）以数字结尾且当前预编辑码正好是量词拼音时，
/// 将对应量词候选提到首位；候选不在当前池里时不动，避免引入生词。
pub fn promote_classifier(
    preedit: &str,
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
) -> bool {
    if candidates.is_empty() || !context_ends_with_digit(context) {
        return false;
    }
    let Some(code) = normalize_code(preedit) else { return false; };
    let Some(word) = classifier_for_code(&code) else { return false; };
    move_word_to_front(candidates, sources, word)
}

/// 回头码掉头：仅当最近一条上屏记录已整段删光（remaining_chars == 0）、编码与当前一致，
/// 且当前首选正是上次选中的词时，与第二位互换；调用方保证 remaining_chars==0 才传 previous_word。
pub fn swap_fallback(
    preedit: &str,
    previous_word: Option<&str>,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
) -> bool {
    let Some(previous) = previous_word else { return false; };
    if candidates.len() < 2 || candidates[0] != previous {
        return false;
    }
    let code = normalize_code(preedit);
    if code.is_none() {
        return false;
    }
    candidates.swap(0, 1);
    if sources.len() >= 2 {
        sources.swap(0, 1);
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifier_recognizes_digits_but_not_plain_context() {
        let mut c = vec!["近".to_string(), "进".to_string(), "斤".to_string()];
        let mut s = vec![0u8, 0, 0];
        assert!(promote_classifier("jin", "买了3", &mut c, &mut s));
        assert_eq!(c[0], "斤");
        let mut c2 = vec!["近".to_string(), "进".to_string(), "斤".to_string()];
        let mut s2 = vec![0u8, 0, 0];
        assert!(!promote_classifier("jin", "今天天气", &mut c2, &mut s2));
        assert_eq!(c2[0], "近");
    }

    fn shipped_nextword() -> NextWordIndex {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../app/src/main/assets/dict/msime-nextword.bin");
        NextWordIndex::load(&path).expect("load shipped NWX1")
    }

    #[test]
    fn context_next_word_promotes_ranked_match_without_adding_candidates() {
        let index = shipped_nextword();
        let mut c = vec!["经理".to_string(), "记录".to_string(), "纪律".to_string()];
        let mut s = vec![0u8, 0, 0];
        assert!(promote_context_next_word(&index, "会议", &mut c, &mut s));
        assert_eq!(c[0], "记录");
        assert_eq!(c.len(), 3);
        let before = c.clone();
        let mut c2 = vec!["无关词".to_string(), "另一个".to_string()];
        let mut s2 = vec![0u8, 0];
        assert!(!promote_context_next_word(&index, "会议", &mut c2, &mut s2));
        assert_eq!(c2, ["无关词", "另一个"]);
        assert_eq!(before, ["记录", "经理", "纪律"]);
    }

    #[test]
    fn fallback_swaps_only_when_previous_word_is_top() {
        let mut c = vec!["你好".to_string(), "拟好".to_string()];
        let mut s = vec![0u8, 0];
        assert!(swap_fallback("nihao", Some("你好"), &mut c, &mut s));
        assert_eq!(c[0], "拟好");
        assert_eq!(c[1], "你好");
        let mut c2 = vec!["你好".to_string(), "拟好".to_string()];
        let mut s2 = vec![0u8, 0];
        assert!(!swap_fallback("nihao", Some("别的词"), &mut c2, &mut s2));
    }
}
