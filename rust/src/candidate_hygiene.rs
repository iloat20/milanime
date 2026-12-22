include!("common_han_table.rs");

/// 候选整句里出现一级常用字表之外的汉字时，视为低置信生僻字候选。
/// 非汉字字符不参与判断（英文、数字与标点保持原样）。
pub(crate) fn has_rare_han(word: &str) -> bool {
    word.chars().any(|c| ('\u{4E00}'..='\u{9FFF}').contains(&c) && !is_common_han(c))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flags_rare_han_and_keeps_common_sentences() {
        assert!(!has_rare_han("会议纪要"));
        assert!(!has_rare_han("你好世界"));
        assert!(has_rare_han("会议龘"));
        assert!(!has_rare_han("hello"));
    }
}