//! 纠错合并策略（原 Kotlin `ImeService.appendCorrections` + `PinyinCorrection` 的
//! `correctionOrder` / `mergeCorrections` 迁入 Rust 引擎快照尾声）。
//!
//! 顺序固定：候选卫生过滤 → CandidateRanker + 来源配额 → 纠错合并 → 已上屏记忆提升。
//! 纠错结果由宿主异步探测后通过 `set_correction_words` 同步；本模块只做纯策略逻辑。

use crate::candidate_ranker::{
    CORRECTION, EXACT, INLINE, JIANPIN, layer_of, segment_count,
};
use std::collections::HashSet;

const INITIALS: &str = "bpmfdtnlgkhjqxrzcsyw";

/// 与 Kotlin `normalizedRaw` 等价：只接受小写 a-z 与音节分隔符 `'`，并去掉撇号返回纯字母串。
fn normalized_raw(preedit: &str) -> Option<String> {
    let lower = preedit.to_ascii_lowercase();
    let mut raw = String::with_capacity(lower.len());
    for ch in lower.chars() {
        if ch.is_ascii_lowercase() {
            raw.push(ch);
        } else if ch == '\'' {
            // 分隔符不进入切分与笔误判断
        } else {
            return None;
        }
    }
    if raw.is_empty() {
        return None;
    }
    Some(raw)
}

fn is_valid_pinyin(raw: &str) -> bool {
    segment_count(raw) > 0
}

/// 对应 Kotlin `PinyinCorrection.shouldPromoteShortCorrection`：
/// 短输入（4–6 字母）且整串无法合法切分时，允许纠错候选前置。
pub fn should_promote_short_correction(preedit: &str) -> bool {
    let lower = preedit.to_ascii_lowercase();
    let mut raw = String::new();
    for ch in lower.chars() {
        if ch.is_ascii_lowercase() {
            raw.push(ch);
        } else if ch == '\'' {
            // 分隔符忽略
        } else {
            return false;
        }
    }
    if raw.is_empty() || raw.len() < 4 || raw.len() > 6 {
        return false;
    }
    if lower.contains('\'') {
        let segments: Vec<&str> = lower.split('\'').collect();
        if segments.len() > 2 {
            return false;
        }
        if segments
            .iter()
            .all(|s| s.chars().count() == 1 && s.chars().next().map_or(false, |c| INITIALS.contains(c)))
        {
            return false;
        }
    }
    !is_valid_pinyin(&raw)
}

fn is_recoverable_transposition(preedit: &str) -> bool {
    let Some(raw) = normalized_raw(preedit) else {
        return false;
    };
    let bytes = raw.as_bytes();
    if bytes.len() < 6 || !is_valid_pinyin(&raw) {
        return false;
    }
    // 末尾重复字母由上方分支优先处理；这里排除末尾重复
    if bytes.len() >= 2 && bytes[bytes.len() - 1] == bytes[bytes.len() - 2] {
        let dropped = &raw[..raw.len() - 1];
        if is_valid_pinyin(dropped) {
            return false;
        }
    }
    for i in 0..bytes.len().saturating_sub(1) {
        if bytes[i] == bytes[i + 1] {
            continue;
        }
        let mut swapped = bytes.to_vec();
        swapped.swap(i, i + 1);
        let Ok(swapped_str) = std::str::from_utf8(&swapped) else {
            continue;
        };
        // 只要求换成合法拼音即可：ming'ti'na → ming'tian 这类笔误的音节数会从 3 变 2，
        // 与 engine::correction_probe_allowed 的换位门控保持一致，不能再被旧音节数条件挡掉。
        if is_valid_pinyin(swapped_str) {
            return true;
        }
    }
    false
}

/// 对应 Kotlin `PinyinCorrection.isRecoverableValidTypo`：
/// 原始串本身可完整切分，但存在可恢复的末字重复或相邻换位笔误。
pub fn is_recoverable_valid_typo(preedit: &str) -> bool {
    let Some(raw) = normalized_raw(preedit) else {
        return false;
    };
    if raw.len() < 4 || !is_valid_pinyin(&raw) {
        return false;
    }
    let bytes = raw.as_bytes();
    if bytes.len() >= 2 && bytes[bytes.len() - 1] == bytes[bytes.len() - 2] {
        let dropped = &raw[..raw.len() - 1];
        if is_valid_pinyin(dropped) {
            return true;
        }
    }
    is_recoverable_transposition(preedit)
}

/// 对应 Kotlin `PinyinCorrection.correctionOrder`：返回 (前置纠错词, 尾部纠错词)。
pub fn correction_order(
    _preedit: &str,
    corr: &[String],
    existing: &[String],
    allow_promote: bool,
) -> (Vec<String>, Vec<String>) {
    let mut cands: Vec<&str> = Vec::new();
    let mut seen = HashSet::new();
    for w in corr {
        if !w.is_empty() && seen.insert(w.as_str()) {
            cands.push(w.as_str());
        }
    }
    if cands.is_empty() {
        return (Vec::new(), Vec::new());
    }
    let existing_set: HashSet<&str> = existing.iter().map(|s| s.as_str()).collect();
    // allow_promote 已由调用方保证「没有强精确候选」或「可恢复换位/重复笔误」；
    // 非法长串（zhonnguo/pendyou）探测出的正确整词也必须前置，不能再被 buried 到单字残片之后。
    let promote = allow_promote;
    if promote {
        let front_n = cands.len().min(2);
        let front_set: HashSet<&str> = cands[..front_n].iter().copied().collect();
        let front: Vec<String> = cands[..front_n].iter().map(|s| (*s).to_owned()).collect();
        let tail: Vec<String> = cands
            .iter()
            .skip(front_n)
            .filter(|w| !front_set.contains(**w) && !existing_set.contains(**w))
            .map(|s| (*s).to_owned())
            .collect();
        (front, tail)
    } else {
        let tail: Vec<String> = cands
            .iter()
            .filter(|w| !existing_set.contains(**w))
            .map(|s| (*s).to_owned())
            .collect();
        (Vec::new(), tail)
    }
}

/// 在 `words/sources` 上执行纠错合并；新合成词登记到 `synth_phrases`，保证显示下标按词面解析。
/// 返回是否发生改动。
pub fn apply_corrections(
    preedit: &str,
    corrections: &[String],
    words: &mut Vec<String>,
    sources: &mut Vec<u8>,
    synth_phrases: &mut Vec<String>,
) -> bool {
    if corrections.is_empty() {
        return false;
    }
    let has_sources = sources.len() == words.len();
    let strong_exact = has_sources
        && sources.iter().any(|&s| matches!(s, EXACT | JIANPIN | INLINE));
    // v0.9.191：原始串不是合法完整拼音时，单字残片（如 womeb 的「我」、ksyi 的「可」）
    // 不能当作强精确候选压住纠错整词；只有存在多字强精确候选时才保持精确优先。
    let invalid_raw = normalized_raw(preedit)
        .is_some_and(|raw| !is_valid_pinyin(&raw));
    let strong_exact_multi = has_sources
        && words
            .iter()
            .zip(sources.iter())
            .any(|(w, &s)| matches!(s, EXACT | JIANPIN | INLINE) && w.chars().count() >= 2);
    // 已有两字及以上强精确候选时仍保持「精确 → 纠错」硬分层；只有非法原始串且
    // 强精确候选仅为单字残片时才允许纠错整词前置。
    let allow_promote = !strong_exact || (invalid_raw && !strong_exact_multi);
    let (front, tail) = correction_order(preedit, corrections, words, allow_promote);
    if front.is_empty() && tail.is_empty() {
        return false;
    }
    let old_words = words.clone();
    let old_sources = sources.clone();
    let mut consumed = vec![false; words.len()];
    let mut new_words: Vec<String> = Vec::with_capacity(words.len() + front.len() + tail.len());
    let mut new_sources: Vec<u8> = Vec::with_capacity(new_words.capacity());
    let mut new_synthetics: Vec<String> = Vec::new();
    for w in &front {
        let mut hit = None;
        for (i, existing) in words.iter().enumerate() {
            if !consumed[i] && existing == w {
                hit = Some(i);
                break;
            }
        }
        if let Some(i) = hit {
            consumed[i] = true;
            new_words.push(words[i].clone());
            new_sources.push(if has_sources { sources[i] } else { CORRECTION });
        } else {
            new_words.push(w.clone());
            new_sources.push(CORRECTION);
            new_synthetics.push(w.clone());
        }
    }
    // 尾部纠错词并入纠错层（层 2）：放在第一个低优先层（模糊后置/前缀/联想/动态）之前，
    // 不能简单追加到整表末尾，否则来源桶号 2→3→2 破坏硬分层。
    let corr_layer = layer_of(CORRECTION);
    let mut tail_iter = tail.iter().peekable();
    let mut tail_flushed = false;
    for (i, existing) in words.iter().enumerate() {
        if !consumed[i] {
            let src = if has_sources { sources[i] } else { EXACT };
            if !tail_flushed && layer_of(src) > corr_layer {
                while let Some(w) = tail_iter.next() {
                    new_words.push((*w).clone());
                    new_sources.push(CORRECTION);
                    new_synthetics.push((*w).clone());
                }
                tail_flushed = true;
            }
            new_words.push(existing.clone());
            new_sources.push(src);
        }
    }
    if !tail_flushed {
        while let Some(w) = tail_iter.next() {
            new_words.push((*w).clone());
            new_sources.push(CORRECTION);
            new_synthetics.push((*w).clone());
        }
    }
    if new_words == old_words && (new_sources == old_sources || !has_sources) {
        // 词序未变化时仍可能新增来源？若词序完全相同则来源也对应一致，无实际改动。
        return false;
    }
    *words = new_words;
    if has_sources || !sources.is_empty() {
        *sources = new_sources;
    }
    for w in new_synthetics {
        if !synth_phrases.iter().any(|s| s == &w) {
            synth_phrases.push(w);
        }
    }
    true
}

/// 来源标签辅助：暴露给测试确认纠错来源常量未漂移。
pub fn layer_for_source(source: u8) -> u8 {
    layer_of(source)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::candidate_ranker::{PREFIX, PREDICTION};

    fn s(items: &[&str]) -> Vec<String> {
        items.iter().map(|x| (*x).to_owned()).collect()
    }

    #[test]
    fn short_typo_promotion_matches_kotlin_cases() {
        assert!(should_promote_short_correction("nih'kao"));
        assert!(should_promote_short_correction("nihoa"));
        assert!(!should_promote_short_correction("nihao"));
        assert!(!should_promote_short_correction("ni'hao"));
        assert!(!should_promote_short_correction("w's'y'w"));
        assert!(!should_promote_short_correction("jintiantianqizhenhao"));
        assert!(!should_promote_short_correction("wo'yao'meeting"));
        assert!(!should_promote_short_correction("xie'x'e"));
        assert!(!should_promote_short_correction("wo'yao'ip'o"));
    }

    #[test]
    fn recoverable_typo_matches_kotlin_cases() {
        assert!(is_recoverable_valid_typo("zhong'guo'o"));
        assert!(is_recoverable_valid_typo("jin'tian'tian'qi'zhen'hao'o"));
        assert!(is_recoverable_valid_typo("zhong'gou"));
        assert!(!is_recoverable_valid_typo("ni'hao"));
        assert!(!is_recoverable_valid_typo("h'l'l"));
        assert!(!is_recoverable_valid_typo("nihao"));
    }

    #[test]
    fn blocked_promotion_keeps_existing_order() {
        let (front, tail) = correction_order("zhong'gou", &s(&["中国", "种过"]), &s(&["您靠"]), false);
        assert!(front.is_empty());
        assert_eq!(tail, s(&["中国", "种过"]));
    }

    #[test]
    fn allowed_promotion_fronts_two_and_dedups_existing() {
        let (front, tail) = correction_order(
            "nih'kao",
            &s(&["你好", "你好像", "您靠", "泥靠"]),
            &s(&["您靠"]),
            true,
        );
        assert_eq!(front, s(&["你好", "你好像"]));
        assert_eq!(tail, s(&["泥靠"]));
    }

    #[test]
    fn tail_corrections_are_inserted_before_low_priority_layers() {
        let mut words = s(&["中国", "中", "种"]);
        let mut sources = vec![CORRECTION, PREFIX, PREDICTION];
        let mut synth = Vec::new();
        apply_corrections("zhonnguo", &s(&["中国", "中过", "中锅"]), &mut words, &mut sources, &mut synth);
        assert_eq!(words, s(&["中国", "中过", "中锅", "中", "种"]));
        assert_eq!(sources, vec![CORRECTION, CORRECTION, CORRECTION, PREFIX, PREDICTION]);
    }

    #[test]
    fn merge_fronts_existing_and_registers_synthetic() {
        let mut words = s(&["您靠", "您好"]);
        // 来源不是强精确层时允许短错拼纠错前置
        let mut sources = vec![PREDICTION, PREDICTION];
        let mut synth = Vec::new();
        let changed = apply_corrections(
            "nih'kao",
            &s(&["你好", "你好像", "泥靠"]),
            &mut words,
            &mut sources,
            &mut synth,
        );
        assert!(changed);
        assert_eq!(words, s(&["你好", "你好像", "泥靠", "您靠", "您好"]));
        assert_eq!(sources, vec![CORRECTION, CORRECTION, CORRECTION, PREDICTION, PREDICTION]);
        assert_eq!(synth, s(&["你好", "你好像", "泥靠"]));
        assert_eq!(layer_for_source(EXACT), 0);
        assert!(layer_for_source(CORRECTION) > 0);
    }

    #[test]
    fn strong_exact_blocks_short_promotion_but_allows_recoverable_transposition() {
        // nih'kao raw 不是合法切分，强精确候选存在 → allowPromote = false → 纠错只进尾部
        let mut words = s(&["您靠"]);
        let mut sources = vec![EXACT];
        let mut synth = Vec::new();
        apply_corrections("nih'kao", &s(&["你好", "你好像"]), &mut words, &mut sources, &mut synth);
        assert_eq!(words, s(&["您靠", "你好", "你好像"]));
        assert_eq!(sources, vec![EXACT, CORRECTION, CORRECTION]);

        // 强精确候选存在时一律不跨层前置，纠错词进入精确层之后的纠错层。
        let mut words = s(&["您靠"]);
        let mut sources = vec![EXACT];
        let mut synth = Vec::new();
        apply_corrections("zhong'gou", &s(&["中国", "种过"]), &mut words, &mut sources, &mut synth);
        assert_eq!(words, s(&["您靠", "中国", "种过"]));
        assert_eq!(sources, vec![EXACT, CORRECTION, CORRECTION]);
    }

    #[test]
    fn no_change_returns_false() {
        let mut words = s(&["你好"]);
        let mut sources = vec![CORRECTION];
        let mut synth = Vec::new();
        let changed = apply_corrections("nihao", &s(&["你好"]), &mut words, &mut sources, &mut synth);
        assert!(!changed);
        assert!(synth.is_empty());
    }
}