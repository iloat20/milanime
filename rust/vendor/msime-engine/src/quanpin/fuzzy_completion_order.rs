use std::collections::HashSet;

use crate::types::WordItem;

/// 同一词条既是末音节补全又完整命中模糊读法时，保留完整匹配的语义。
pub(super) fn mark_fuzzy_tail_completions(
    rows: &mut [WordItem],
    fuzzy_rows: &[WordItem],
    raw: &str,
) {
    let letters = matched_letters(raw);
    let completions: HashSet<_> = fuzzy_rows
        .iter()
        .take_while(|row| matched_letters(&row.pinyin) == letters)
        .filter(|row| {
            row.canonical_pinyin
                .strip_prefix(row.pinyin.as_str())
                .is_some_and(|tail| !tail.is_empty() && !tail.contains('\''))
        })
        .map(reading_and_word)
        .collect();
    if completions.is_empty() {
        return;
    }
    for row in rows.iter_mut().filter(|row| row.source.is_dictionary()) {
        if completions.contains(&reading_and_word(row)) {
            row.fuzzy = true;
        }
    }
}

fn reading_and_word(row: &WordItem) -> (&str, &str, &str) {
    (
        row.pinyin.as_str(),
        row.canonical_pinyin.as_str(),
        row.word.as_str(),
    )
}

/// 整词按用户启用的模糊读法覆盖全部输入时，不能再被多出音节的补全词压住。
pub(super) fn lead_whole_fuzzy_before_completion(rows: &mut [WordItem], raw: &str) {
    let letters = matched_letters(raw);
    if letters == 0 {
        return;
    }
    let Some(start) = rows
        .iter()
        .position(|row| matched_letters(&row.pinyin) == letters)
    else {
        return;
    };
    let count = rows[start..]
        .iter()
        .take_while(|row| matched_letters(&row.pinyin) == letters)
        .count();
    let bucket = &mut rows[start..start + count];
    let Some(completion) = bucket.iter().position(is_longer_completion) else {
        return;
    };
    let tail = &mut bucket[completion..];
    if tail.iter().any(is_whole_fuzzy) {
        // 只提升模糊整词；精确词、整句及补全词之间的原先后关系保持。
        tail.sort_by_key(|row| !is_whole_fuzzy(row));
    }
}

fn matched_letters(pinyin: &str) -> usize {
    pinyin.bytes().filter(|&byte| byte != b'\'').count()
}

fn is_longer_completion(row: &WordItem) -> bool {
    !row.fuzzy
        && row.source.is_dictionary()
        && !row.sentence_association
        && row
            .canonical_pinyin
            .strip_prefix(row.pinyin.as_str())
            .is_some_and(|suffix| suffix.starts_with('\''))
}

fn is_whole_fuzzy(row: &WordItem) -> bool {
    row.fuzzy
        && row.source.is_dictionary()
        && !row.pinyin.is_empty()
        && !row.canonical_pinyin.is_empty()
        && row.pinyin.bytes().filter(|&byte| byte == b'\'').count()
            == row
                .canonical_pinyin
                .bytes()
                .filter(|&byte| byte == b'\'')
                .count()
}




