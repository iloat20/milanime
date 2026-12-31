use super::{
    is_pinyin_word, satisfies_syllable_helpcodes, HelpcodeKeymap, SyllableHelpcode, WordItem,
};

/// `demote` 开着时句中辅助码也让原首选退到其他命中行之后；越出词长的约束没有筛过这条前缀，不算命中。关着时只筛不动顺序。
pub(super) fn filter_and_demote(
    candidates: &mut Vec<WordItem>,
    helpcodes: &[SyllableHelpcode],
    keymap: &HelpcodeKeymap,
    demote: bool,
) {
    if helpcodes.is_empty() {
        return;
    }
    let constrained = |item: &WordItem| {
        is_pinyin_word(item)
            && helpcodes
                .iter()
                .any(|code| code.syllable < item.word.chars().count())
    };
    let demote_first = demote
        && candidates.first().is_some_and(|item| {
            constrained(item) && satisfies_syllable_helpcodes(helpcodes, &item.word, keymap)
        });
    candidates.retain(|item| {
        !is_pinyin_word(item) || satisfies_syllable_helpcodes(helpcodes, &item.word, keymap)
    });
    if demote_first {
        if let Some(last) = candidates.iter().rposition(constrained) {
            candidates[..=last].rotate_left(1);
        }
    }
}


