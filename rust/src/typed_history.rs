//! 已上屏记忆提升（原 Kotlin `TypedHistory.isPromotable/promote` + `ImeService.promoteRemembered`）。
//!
//! 宿主 `TypedHistoryStore` 负责持久化与同步；本模块只在 Rust 快照收尾阶段按当前
//! 拼音查表并在合法时把上次上屏的词提到首位。私有输入 / 关闭学习时宿主不提升。

use crate::candidate_ranker::{DYNAMIC, layer_of};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};

/// 与 Kotlin `TypedHistory.normalizeKey` 等价：trim + 小写；已是规范小写且无首尾空白时零分配。
pub fn normalize_key(preedit: &str) -> Cow<'_, str> {
    let trimmed = preedit.trim();
    let needs_lower = trimmed.bytes().any(|b| b.is_ascii_uppercase())
        || trimmed.chars().any(|c| c.is_uppercase());
    if trimmed.len() == preedit.len() && !needs_lower && trimmed.as_ptr() == preedit.as_ptr() {
        return Cow::Borrowed(preedit);
    }
    if !needs_lower && trimmed.as_ptr() == preedit.as_ptr() {
        return Cow::Borrowed(trimmed);
    }
    Cow::Owned(trimmed.to_lowercase())
}

/// 精确键未命中时按去掉音节撇号的键兜底（与 Kotlin `promoteRemembered` 一致）。
pub fn lookup<'a>(history: &'a HashMap<String, String>, preedit: &str) -> Option<&'a String> {
    let key = normalize_key(preedit);
    if let Some(hit) = history.get(key.as_ref()) {
        return Some(hit);
    }
    if preedit.contains('\'') {
        let fallback = preedit.replace('\'', "");
        let key = normalize_key(&fallback);
        if let Some(hit) = history.get(key.as_ref()) {
            return Some(hit);
        }
    }
    None
}

fn is_pure_ascii(word: &str) -> bool {
    word.chars()
        .all(|c| c.is_ascii_alphabetic() || c == '\'' || c == '-')
}

/// 纯声母简拼（如 `h'h'x'x` / `nh`）：每段恰好一个 ASCII 小写字母且至少两段。
/// 这类输入歧义极高，历史记忆里缺失于当前静态候选的合成短语不得越级置顶，
/// 否则一次误选/旧合成结果会永久压住「好好学习」等词库整词。
fn is_pure_initial_preedit(preedit: &str) -> bool {
    let mut count = 0usize;
    for seg in preedit.split('\'').filter(|s| !s.is_empty()) {
        if seg.len() != 1 || !seg.bytes().all(|b| b.is_ascii_lowercase()) {
            return false;
        }
        count += 1;
    }
    count >= 2
}

/// 对应 Kotlin `TypedHistory.isPromotable`：
/// 记忆词非空且未隐藏；非纯 ASCII 直接允许；纯 ASCII 必须与去掉撇号的 preedit 忽略大小写一致。
pub fn is_promotable(preedit: &str, remembered: &str, hidden: &HashSet<String>) -> bool {
    if remembered.is_empty() || hidden.contains(remembered) {
        return false;
    }
    if !is_pure_ascii(remembered) {
        return true;
    }
    let raw = preedit.replace('\'', "");
    remembered.eq_ignore_ascii_case(&raw)
}

/// 把上次上屏词按「静态对数词频 + 有界一次选择增益」参与竞争：
/// - 已在候选池且不高于首位：仅当融合分不弱于当前首位时上移，避免低频词因偶然选过一次压过常用词；
/// - 不在候选池：同分不越级，最多补到首位之后（当前首位足够强时排第 2，保持可召回）。
/// 新合成词登记到 `synth_phrases` 供显示下标按词面解析。返回是否发生改动。
pub fn promote_in_place_with_weights(
    preedit: &str,
    words: &mut Vec<String>,
    sources: &mut Vec<u8>,
    weights: &mut Vec<i64>,
    history: &HashMap<String, String>,
    hidden: &HashSet<String>,
    synth_phrases: &mut Vec<String>,
) -> bool {
    if preedit.is_empty() || words.is_empty() {
        return false;
    }
    let Some(remembered) = lookup(history, preedit) else {
        return false;
    };
    if !is_promotable(preedit, remembered, hidden) {
        return false;
    }
    let n = words.len();
    let aligned = sources.len() == n;
    let weights_aligned = weights.len() == n;
    let pos = words.iter().position(|w| w == remembered);
    let leader_score = weights
        .first()
        .copied()
        .map(crate::candidate_ranker::static_log_score)
        .unwrap_or(0.0);
    match pos {
        Some(0) => false,
        Some(idx) => {
            // 不越级：记忆词不是最高层（非精确/简拼/行内）且当前存在最高层候选时不强行置顶。
            if aligned {
                let layer = layer_of(sources[idx]);
                let has_top = sources.iter().any(|&s| layer_of(s) == 0);
                if layer > 0 && has_top {
                    return false;
                }
            }
            let w = weights.get(idx).copied().unwrap_or(0);
            if crate::candidate_ranker::blended_log_score(w, 1) + 1e-9 < leader_score {
                return false;
            }
            let word = words.remove(idx);
            words.insert(0, word);
            if aligned {
                let src = sources.remove(idx);
                sources.insert(0, src);
            }
            if weights_aligned {
                let weight = weights.remove(idx);
                weights.insert(0, weight);
            }
            true
        }
        None => {
            // 纯声母简拼不做缺失词合成置顶：保留静态/简拼整词排序，
            // 避免历史误选（例如 h'h'x'x 下曾上屏的合成短语）长期占据首位。
            if is_pure_initial_preedit(preedit) {
                return false;
            }
            let remembered_score = crate::candidate_ranker::blended_log_score(0, 1);
            let insert_at = if remembered_score + 1e-9 >= leader_score {
                0
            } else {
                1.min(words.len())
            };
            words.insert(insert_at, remembered.clone());
            if aligned {
                sources.insert(insert_at, DYNAMIC);
            }
            if weights_aligned {
                weights.insert(insert_at, 0);
            }
            if !synth_phrases.iter().any(|s| s == remembered) {
                synth_phrases.push(remembered.clone());
            }
            true
        }
    }
}

/// 兼容旧调用方：无可用静态词频时按 0 权重处理（等价于无强首位时保持原有置顶行为）。
pub fn promote_in_place(
    preedit: &str,
    words: &mut Vec<String>,
    sources: &mut Vec<u8>,
    history: &HashMap<String, String>,
    hidden: &HashSet<String>,
    synth_phrases: &mut Vec<String>,
) -> bool {
    let mut weights = vec![0i64; words.len()];
    promote_in_place_with_weights(preedit, words, sources, &mut weights, history, hidden, synth_phrases)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::candidate_ranker::{CORRECTION, EXACT, JIANPIN};

    fn s(items: &[&str]) -> Vec<String> {
        items.iter().map(|x| (*x).to_owned()).collect()
    }

    fn history(pairs: &[(&str, &str)]) -> HashMap<String, String> {
        pairs
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect()
    }

    #[test]
    fn normalize_key_lowercases_and_trims() {
        assert_eq!(normalize_key("NiHao").as_ref(), "nihao");
        assert_eq!(normalize_key(" ni'hao ").as_ref(), "ni'hao");
        assert_eq!(normalize_key("nihao").as_ref(), "nihao");
    }

    #[test]
    fn lookup_exact_then_apostrophe_fallback() {
        let h = history(&[("nihao", "拟好"), ("ni'hao", "你好")]);
        assert_eq!(lookup(&h, "ni'hao").map(String::as_str), Some("你好"));
        let h2 = history(&[("nihao", "拟好")]);
        assert_eq!(lookup(&h2, "ni'hao").map(String::as_str), Some("拟好"));
        assert!(lookup(&h2, "niha").is_none());
    }

    #[test]
    fn promotable_rules() {
        let hidden = HashSet::new();
        assert!(is_promotable("nihao", "拟好", &hidden));
        assert!(is_promotable("ni'hao", "你好", &hidden)); // 非纯 ASCII 词（汉字）允许
        assert!(!is_promotable("nih'kao", "nihao", &hidden)); // 纯 ASCII 词必须等于去撇号 raw
        assert!(is_promotable("nihao", "nihao", &hidden));
        assert!(is_promotable("ni'hao", "NIHAO", &hidden));
        let hidden: HashSet<String> = ["拟好".to_owned()].into_iter().collect();
        assert!(!is_promotable("nihao", "拟好", &hidden));
        assert!(!is_promotable("nihao", "", &hidden));
    }

    #[test]
    fn promotes_existing_word_preserving_source_and_dedup() {
        let h = history(&[("nihao", "拟好")]);
        let hidden = HashSet::new();
        let mut words = s(&["你好", "拟好", "你好像"]);
        let mut sources = vec![EXACT, EXACT, EXACT];
        let mut synth = Vec::new();
        assert!(promote_in_place("nihao", &mut words, &mut sources, &h, &hidden, &mut synth));
        assert_eq!(words, s(&["拟好", "你好", "你好像"]));
        assert_eq!(sources, vec![EXACT, EXACT, EXACT]);
        assert!(synth.is_empty());
        // 已在首位：无改动
        assert!(!promote_in_place("nihao", &mut words, &mut sources, &h, &hidden, &mut synth));
    }

    #[test]
    fn missing_remembered_is_inserted_as_synthetic_front() {
        let h = history(&[("yice", "一坡测")]);
        let hidden = HashSet::new();
        // 与 Kotlin TypedHistory.promote 一致：idx < 0 时补成合成候选（来源 DYNAMIC）置顶
        let mut words = s(&["一次", "预测"]);
        let mut sources = vec![EXACT, EXACT];
        let mut synth = Vec::new();
        assert!(promote_in_place("yice", &mut words, &mut sources, &h, &hidden, &mut synth));
        assert_eq!(words, s(&["一坡测", "一次", "预测"]));
        assert_eq!(sources, vec![DYNAMIC, EXACT, EXACT]);
        assert_eq!(synth, s(&["一坡测"]));
    }

    #[test]
    fn promoted_lower_layer_existing_skips_higher_layer() {
        let h = history(&[("ce", "测")]);
        let hidden = HashSet::new();
        let mut words = s(&["次", "测"]);
        let mut sources = vec![EXACT, CORRECTION];
        let mut synth = Vec::new();
        assert!(!promote_in_place("ce", &mut words, &mut sources, &h, &hidden, &mut synth));
    }
    #[test]
    fn pure_initial_does_not_insert_missing_remembered_phrase() {
        let h = history(&[("h'h'x'x", "和回学校")]);
        let hidden = HashSet::new();
        let mut words = s(&["好好学习", "好好休息"]);
        let mut sources = vec![JIANPIN, JIANPIN];
        let mut synth = Vec::new();
        assert!(!promote_in_place("h'h'x'x", &mut words, &mut sources, &h, &hidden, &mut synth));
        assert_eq!(words, s(&["好好学习", "好好休息"]));
        assert!(synth.is_empty());
        // 普通全拼仍保持记忆词置顶能力（由现有用例覆盖）。
    }

}