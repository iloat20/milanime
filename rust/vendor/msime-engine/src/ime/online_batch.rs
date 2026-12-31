//! `replace_online_candidate_batch` (core-session.md §7.2, quanpin.md §13, overlays.md §7.2).

use std::collections::HashSet;

use crate::types::{CandidateSource, WordItem};

pub const AI_QUOTA: usize = 10;
pub const CLOUD_QUOTA: usize = 1;
pub const MAX_ONLINE_WORD_BYTES: usize = 4_096;
const EXISTING_WORD_LINEAR_SCAN_LIMIT: usize = 64;

/// Validate a provider batch without constructing rows that a caller may immediately discard.
pub(crate) fn validate_online_candidate_batch(words: &[String], source: CandidateSource) -> bool {
    let quota = match source {
        CandidateSource::AiSuggestion => AI_QUOTA,
        CandidateSource::CloudSuggestion => CLOUD_QUOTA,
        _ => return false,
    };
    if words.is_empty() {
        return false;
    }
    if words.iter().any(|word| !is_acceptable_online_word(word)) {
        return false;
    }
    unique_online_words(words, quota).is_some()
}

/// 校验、去重、限额，去掉同一来源之前的行后插入，已在列表里的词跳过。云候选插在第 1 位；AI 批次按回答的顺序接在列表末尾，到达时不挪动任何已有的行（#6888）。第一条 AI 候选显示在哪里由 input-runtime 按宿主的每页候选数决定（`normalize_online_slots`，第一页最后一格），引擎这一层不知道一页有几格，所以只把它们放在最后，混排英文、emoji 和固定位置时也就不会因为 AI 行在前面而错开。返回 false 时 `list` 不变。
pub fn replace_online_candidate_batch(
    list: &mut Vec<WordItem>,
    key: &str,
    words: &[String],
    source: CandidateSource,
) -> bool {
    let quota = match source {
        CandidateSource::AiSuggestion => AI_QUOTA,
        CandidateSource::CloudSuggestion => CLOUD_QUOTA,
        _ => return false,
    };
    if words.is_empty() {
        return false;
    }
    if words.iter().any(|word| !is_acceptable_online_word(word)) {
        return false;
    }
    // 在线候选的协议配额最多为 10 个，固定数组可避免每批次的临时堆分配。
    let Some((mut unique, unique_count)) = unique_online_words(words, quota) else {
        return false;
    };
    // Providers repeat candidates, so the quota counts distinct words: a repeat must neither reject a valid batch nor use up a seat (online_candidate_batch.h:32-33).

    let pending_index = (source == CandidateSource::CloudSuggestion).then(|| {
        list.iter()
            .position(|item| item.source == CandidateSource::CloudPending)
    });
    if source == CandidateSource::AiSuggestion {
        // 新的 AI 批次替换掉之前的 AI 行；旧版本留下的占位行（来源 12）也一并去掉。
        list.retain(|item| !item.source.holds_ai_seat());
    } else {
        list.retain(|item| {
            item.source != source
                && !(source == CandidateSource::CloudSuggestion
                    && item.source == CandidateSource::CloudPending)
        });
    }
    let new_count = mark_existing_online_words(list, &mut unique, unique_count);
    list.reserve(new_count);
    let words = unique.into_iter().flatten();
    if source == CandidateSource::AiSuggestion {
        list.extend(words.map(|word| WordItem::new(key, word, 1, source, "")));
        return true;
    }
    // 回包里的词全部已在本地列表时仍保留云席位，避免“回答到达但没有可见云词”再次挤动本地候选。
    if source == CandidateSource::CloudSuggestion
        && new_count == 0
        && pending_index.flatten().is_some()
    {
        let index = pending_index
            .flatten()
            .expect("pending cloud seat was found")
            .min(list.len());
        list.insert(
            index,
            WordItem::new(key, "☁", 0, CandidateSource::CloudPending, ""),
        );
        return true;
    }
    // 第 1 位；列表里只有 AI 行时排在它们前面，AI 行始终在最后。
    let index = pending_index.flatten().map_or_else(
        || {
            list.iter()
                .position(|item| item.source.holds_ai_seat())
                .unwrap_or(list.len())
                .min(1)
        },
        |index| index.min(list.len()),
    );
    for (offset, word) in words.enumerate() {
        list.insert(index + offset, WordItem::new(key, word, 1, source, ""));
    }
    true
}

/// 已有缓存页直接更新；成功后收紧外层存储，避免历史大批次的富余槽长期留存。
pub(crate) fn replace_cached_online_candidate_batch(
    list: &mut Vec<WordItem>,
    key: &str,
    words: &[String],
    source: CandidateSource,
) -> bool {
    let changed = replace_online_candidate_batch(list, key, words, source);
    if changed {
        list.shrink_to_fit();
    }
    changed
}

fn unique_online_words(
    words: &[String],
    quota: usize,
) -> Option<([Option<&str>; AI_QUOTA], usize)> {
    let mut unique = [None; AI_QUOTA];
    let mut count = 0;
    for word in words {
        if unique[..count]
            .iter()
            .flatten()
            .any(|candidate| *candidate == word.as_str())
        {
            continue;
        }
        if count == quota {
            return None;
        }
        unique[count] = Some(word.as_str());
        count += 1;
    }
    Some((unique, count))
}

fn mark_existing_online_words(
    list: &[WordItem],
    unique: &mut [Option<&str>; AI_QUOTA],
    unique_count: usize,
) -> usize {
    let mut new_count = 0;
    if list.len() <= EXISTING_WORD_LINEAR_SCAN_LIMIT {
        for word in unique.iter_mut().take(unique_count) {
            if list
                .iter()
                .any(|item| item.word == *word.as_ref().expect("unique online word is present"))
            {
                *word = None;
            } else {
                new_count += 1;
            }
        }
        return new_count;
    }
    let existing: HashSet<&str> = list.iter().map(|item| item.word.as_str()).collect();
    for word in unique.iter_mut().take(unique_count) {
        if existing.contains(word.as_ref().expect("unique online word is present")) {
            *word = None;
        } else {
            new_count += 1;
        }
    }
    new_count
}

/// Non-empty, at most 4096 bytes, no C0 control byte and no DEL.
fn is_acceptable_online_word(word: &str) -> bool {
    !word.is_empty()
        && word.len() <= MAX_ONLINE_WORD_BYTES
        && !word.bytes().any(|byte| byte < 32 || byte == 127)
}


