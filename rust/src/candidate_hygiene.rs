include!("common_han_table.rs");

/// 整句候选的生僻字门控：长句里夹 1 个一级表外汉字很常见（混沌、脚踝、远眺），
/// 不能因为单个二级词用字把整条完整输入句丢掉、只剩前缀候选。
/// 4 字及以内出现一级表外字仍视为低置信；5 字以上最多容忍 1 个表外字，多个才丢弃。
pub(crate) fn sentence_has_rare_han(word: &str) -> bool {
    let mut han_count = 0usize;
    let mut rare_count = 0usize;
    for c in word.chars() {
        if ('\u{4E00}'..='\u{9FFF}').contains(&c) {
            han_count += 1;
            if !is_common_han(c) {
                rare_count += 1;
            }
        }
    }
    if rare_count == 0 {
        return false;
    }
    rare_count > 1 || han_count < 5
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flags_rare_han_and_keeps_common_sentences() {
        assert!(!sentence_has_rare_han("会议纪要"));
        assert!(!sentence_has_rare_han("你好世界"));
        assert!(!sentence_has_rare_han("hello"));
        // 长句夹 1 个二级词用字（沌/踝/眺）不丢弃，4 字以内或 2 个以上表外字仍丢弃。
        assert!(!sentence_has_rare_han("混沌工程同"));
        assert!(!sentence_has_rare_han("避免扭伤脚踝"));
        assert!(!sentence_has_rare_han("远眺放松眼睛"));
        assert!(sentence_has_rare_han("会议龘"));
        assert!(sentence_has_rare_han("龘龘龘龘"));
        assert!(sentence_has_rare_han("混沌工程龘瘩"));
    }
}