//! v0.9.148：候选过滤/排序策略从 Kotlin 候选层迁入 Rust 引擎。
//!
//! 迁移顺序遵循“先搬纯策略、后搬依赖状态”的约束：本模块先承接
//! CandidateFilter 的候选卫生规则（隐藏词、纯英文混入、汉字+英文伪混输），
//! 让 Kotlin 侧只负责按键与绘制。规则与旧 Kotlin `CandidateFilter` 保持逐条等价：
//! 1. 用户主动隐藏的词一律剔除；
//! 2. 组字态存在中文等非 ASCII 候选时，纯 ASCII 候选一律剔除；
//! 3. 只有纯 ASCII 候选（无任何中文候选）时，只保留与原始输入完全一致且不含撇号的英文词；
//! 4. 汉字 + 英文/拼音混合候选（如“变小nxiao”）一律剔除。

use std::collections::HashSet;

/// 就地过滤候选与来源数组；返回是否发生了删除。
/// `words` 与 `sources` 必须等长（或 sources 为空）；过滤后保持相对顺序与逐项对齐。
pub fn filter_in_place(
    preedit: &str,
    words: &mut Vec<String>,
    sources: &mut Vec<u8>,
    hidden_words: &HashSet<String>,
) -> bool {
    let n = words.len();
    if n == 0 {
        return false;
    }
    let has_preedit = preedit.chars().any(|ch| ch != '\'');
    // 预扫描：与 Kotlin 旧实现一致，has_non_ascii 只看原始列表，不随删除变化。
    let mut has_hidden = false;
    let mut has_ascii = false;
    let mut has_mixed = false;
    let mut has_non_ascii = false;
    for w in words.iter() {
        if !hidden_words.is_empty() && hidden_words.contains(w.as_str()) {
            has_hidden = true;
        }
        if is_pure_ascii_word(w) {
            has_ascii = true;
        } else if !w.is_empty() {
            has_non_ascii = true;
            if is_mixed_han_ascii(w) {
                has_mixed = true;
            }
        }
    }
    if !has_hidden && (!has_preedit || (!has_ascii && !has_mixed)) {
        return false;
    }

    let raw = normalize_raw(preedit);
    let source_aligned = sources.len() == n;
    let mut write = 0usize;
    for read in 0..n {
        let w = &words[read];
        if !hidden_words.is_empty() && hidden_words.contains(w.as_str()) {
            continue;
        }
        if has_preedit && is_pure_ascii_word(w) {
            if has_non_ascii {
                continue;
            }
            if !w.eq_ignore_ascii_case(&raw) || w.contains('\'') {
                continue;
            }
        }
        if has_preedit && is_mixed_han_ascii(w) {
            continue;
        }
        if write != read {
            words.swap(write, read);
            if source_aligned {
                sources.swap(write, read);
            }
        }
        write += 1;
    }
    if write == n {
        return false;
    }
    words.truncate(write);
    if source_aligned {
        sources.truncate(write);
    } else if !sources.is_empty() {
        sources.truncate(sources.len().min(write));
    }
    true
}

/// 只有小写字母/撇号时复用原串；含大写或撇号时去撇号并转小写（等价于旧 Kotlin 的 raw）。
fn normalize_raw(preedit: &str) -> String {
    let mut clean = true;
    for ch in preedit.chars() {
        if ch == '\'' || ch.is_ascii_uppercase() {
            clean = false;
            break;
        }
    }
    if clean {
        preedit.to_owned()
    } else {
        preedit
            .chars()
            .filter(|&ch| ch != '\'')
            .flat_map(char::to_lowercase)
            .collect()
    }
}

fn is_pure_ascii_word(word: &str) -> bool {
    if word.is_empty() {
        return false;
    }
    word.chars().all(|ch| {
        ch.is_ascii_alphabetic() || ch == '\'' || ch == '-'
    })
}

fn is_mixed_han_ascii(word: &str) -> bool {
    let mut han = false;
    let mut ascii = false;
    for ch in word.chars() {
        if ('\u{4e00}'..='\u{9fff}').contains(&ch) {
            han = true;
        } else if ch.is_ascii_alphabetic() {
            ascii = true;
        }
        if han && ascii {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    fn words(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn filters_hidden_words_and_keeps_source_alignment() {
        let mut w = words(&["你好", "你好像", "你好好", "拟好"]);
        let mut s = vec![0u8, 1, 2, 3];
        let hidden: HashSet<String> = ["你好像".to_owned()].into();
        assert!(filter_in_place("", &mut w, &mut s, &hidden));
        assert_eq!(w, words(&["你好", "你好好", "拟好"]));
        assert_eq!(s, vec![0, 2, 3]);
    }

    #[test]
    fn drops_mixed_han_ascii_candidates() {
        let mut w = words(&["变小", "变小nxiao", "边笑nxiao", "边笑"]);
        let mut s = vec![0u8, 1, 2, 3];
        assert!(filter_in_place("bian'xiao", &mut w, &mut s, &HashSet::new()));
        assert_eq!(w, words(&["变小", "边笑"]));
        assert_eq!(s, vec![0, 3]);
    }

    #[test]
    fn drops_pure_english_when_chinese_exists() {
        let mut w = words(&["你", "night", "泥", "拟"]);
        let mut s = vec![0u8, 1, 2, 3];
        assert!(filter_in_place("ni", &mut w, &mut s, &HashSet::new()));
        assert_eq!(w, words(&["你", "泥", "拟"]));
        assert_eq!(s, vec![0, 2, 3]);
    }

    #[test]
    fn drops_english_prefix_on_valid_pinyin_gao() {
        let mut w = words(&["gaol", "搞", "高", "告", "糕"]);
        let mut s = vec![0u8, 1, 2, 3, 4];
        assert!(filter_in_place("gao", &mut w, &mut s, &HashSet::new()));
        assert_eq!(w, words(&["搞", "高", "告", "糕"]));
        assert_eq!(s, vec![1, 2, 3, 4]);
    }

    #[test]
    fn keeps_exact_raw_english_only_when_no_chinese_candidate() {
        let mut w = words(&["night", "NI", "ni"]);
        let mut s = vec![0u8, 1, 2];
        assert!(filter_in_place("ni", &mut w, &mut s, &HashSet::new()));
        assert_eq!(w, words(&["NI", "ni"]));
        assert_eq!(s, vec![1, 2]);
    }

    #[test]
    fn noop_returns_false_without_allocation_order_change() {
        let mut w = words(&["你好", "拟好"]);
        let mut s = vec![0u8, 1];
        assert!(!filter_in_place("ni'hao", &mut w, &mut s, &HashSet::new()));
        assert_eq!(w, words(&["你好", "拟好"]));
        assert_eq!(s, vec![0, 1]);
    }
}
