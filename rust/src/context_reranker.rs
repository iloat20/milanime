//! v0.9.192–v0.9.194：可插拔、可开关的上下文重排器（Context Reranker）。
//!
//! 设计约束：
//! - 只重排召回后的候选池（前 `MAX_RERANK_CANDIDATES` 个），不新增候选、不改拼音切分；
//! - 不跨硬分层桶（精确/补全/纠错/后置模糊/辅助），避免弱上下文信号越层；
//! - 一级证据：NWX1 上下文表（3–4 字短后缀、前一词 bigram、5–8 字长后缀、手写搭配），
//!   同一后缀按分值降序取首个同层候选提首（强上下文表分值高者自然优先）；
//!   v0.9.194：若命中项已是当前硬分层桶首，也立即认定一级证据已裁决，
//!   不再回落二级字符模型把首选改走（修复「需要 + chengshou」被词频改走）；
//!   NWX1 每前词容量与单次访问上限同步扩大，以纳入高竞争前词的长尾搭配；
//! - 二级证据：轻量字符 bigram 模型（`.clm`）+ 语料词频先验（WFQ1，权重 `word_alpha`），
//!   仅在一级证据完全无命中时启用，且相对当前首选必须有足够置信优势（`lm_margin`）才提升；
//! - 无已上屏上下文时不运行，保证“无上下文首选翻转率”为 0；
//! - 每次运行受微秒级预算约束（目标 ≤1ms），由 `HOT_CONTEXT_RERANK_US` 观测。

use crate::context_charlm::CharLm;
use crate::candidate_ranker::{is_pure_han, static_log_score, user_evidence_bonus};
use msime_engine::NextWordIndex;

pub const MAX_RERANK_CANDIDATES: usize = 40;
/// 二级字符模型默认置信优势阈值（自然对数域；v0.9.194 在 v1/v2 held-out 上重新扫描校准）。
pub const DEFAULT_LM_MARGIN: f64 = 0.4;
/// 词频先验默认权重（自然对数域）；用于抑制字符 bigram 对低频同音词的过度提升。
pub const DEFAULT_WORD_ALPHA: f64 = 2.0;
const MAX_SUFFIX_HAN: usize = 8;
const NWX1_VISIT_LIMIT: usize = 224;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RerankSource {
    None,
    NextWord,
    CharLm,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RerankOutcome {
    pub changed: bool,
    pub source: RerankSource,
    /// 发生移动时移动前的候选下标。
    pub moved_from: Option<usize>,
}

impl Default for RerankOutcome {
    fn default() -> Self {
        Self { changed: false, source: RerankSource::None, moved_from: None }
    }
}

/// 与 engine::candidate_layer 保持一致的硬分层桶。
#[inline]
fn layer_of(source: u8) -> u8 {
    match source {
        0 | 1 | 2 | 8 => 0, // EXACT | JIANPIN | FUZZY | INLINE
        7 => 1,             // COMPLETION
        3 => 2,             // CORRECTION
        10 => 3,            // FUZZY_DEFERRED
        _ => 4,
    }
}

#[inline]
fn is_han(c: char) -> bool {
    ('\u{4E00}'..='\u{9FFF}').contains(&c)
}

fn move_to_layer_front(candidates: &mut Vec<String>, sources: &mut Vec<u8>, from: usize) -> bool {
    if from == 0 || from >= candidates.len() {
        return false;
    }
    let layer = layer_of(sources.get(from).copied().unwrap_or(255));
    let mut to = 0usize;
    while to < candidates.len() && layer_of(sources.get(to).copied().unwrap_or(255)) != layer {
        to += 1;
    }
    if to >= from {
        return false;
    }
    let w = candidates.remove(from);
    candidates.insert(to, w);
    if from < sources.len() {
        let s = sources.remove(from);
        if to <= sources.len() {
            sources.insert(to, s);
        }
    }
    true
}

/// 一级证据：前文最多 8 个汉字后缀查 NWX1，同硬分层内按统一对数分（先验 + 用户证据 + 上下文）
/// 选择最强候选，不再让弱上下文无条件覆盖高置信用户偏好。
fn promote_by_next_word(
    index: &NextWordIndex,
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
    static_bases: &[f64; MAX_RERANK_CANDIDATES],
    user_bonuses: &[f64; MAX_RERANK_CANDIDATES],
    max_candidates: usize,
) -> Option<(usize, usize)> {
    let limit = candidates.len().min(max_candidates).min(sources.len()).min(MAX_RERANK_CANDIDATES);
    if limit < 2 || context.is_empty() {
        return None;
    }
    let leader_layer = layer_of(sources.get(0).copied().unwrap_or(255));
    let mut trailing = ['\0'; MAX_SUFFIX_HAN];
    let mut n = 0usize;
    for ch in context.chars().rev() {
        if !is_han(ch) {
            break;
        }
        trailing[n] = ch;
        n += 1;
        if n == MAX_SUFFIX_HAN {
            break;
        }
    }
    if n == 0 {
        return None;
    }
    let mut suffix_buf = [0u8; MAX_SUFFIX_HAN * 4];
    // v0.9.195：后缀长度从 1 开始，兼容高置信单字前词表（的/和/少/兼 等）。
    // v0.9.205：同一后缀内所有同层命中均参与统一打分，ln(1+NWX分) 作为上下文对数证据。
    for len in (1..=n).rev() {
        let mut s_len = 0usize;
        for idx in (0..len).rev() {
            let mut ch_buf = [0u8; 4];
            let enc = trailing[idx].encode_utf8(&mut ch_buf).as_bytes();
            suffix_buf[s_len..s_len + enc.len()].copy_from_slice(enc);
            s_len += enc.len();
        }
        let Ok(suffix) = std::str::from_utf8(&suffix_buf[..s_len]) else { continue; };
        let mut context_bonus = [0.0f64; MAX_RERANK_CANDIDATES];
        let mut any_hit = false;
        index.visit(suffix, NWX1_VISIT_LIMIT, |_, next, score| {
            if let Some(pos) = candidates[..limit].iter().position(|w| w == next) {
                if layer_of(sources.get(pos).copied().unwrap_or(255)) == leader_layer {
                    let bonus = (1.0 + score.max(0) as f64).ln();
                    if bonus > context_bonus[pos] {
                        context_bonus[pos] = bonus;
                    }
                    any_hit = true;
                }
            }
            true
        });
        if !any_hit {
            continue;
        }
        let mut best_pos = 0usize;
        let mut best_score = static_bases[0] + user_bonuses[0] + context_bonus[0];
        for pos in 1..limit {
            if layer_of(sources.get(pos).copied().unwrap_or(255)) != leader_layer {
                continue;
            }
            let score = static_bases[pos] + user_bonuses[pos] + context_bonus[pos];
            if score > best_score + 1e-9 {
                best_score = score;
                best_pos = pos;
            }
        }
        if best_pos == 0 {
            // 上下文一级证据已裁决且当前桶首仍有更高融合分：不再回落二级字符模型。
            return Some((0, len));
        }
        if move_to_layer_front(candidates, sources, best_pos) {
            return Some((best_pos, len));
        }
        return Some((0, len));
    }
    None
}

/// 二级证据：字符 bigram + 词频先验 + 用户证据在硬分层内统一打分，仅当置信优势足够时提升。
fn promote_by_charlm(
    lm: &CharLm,
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
    user_bonuses: &[f64; MAX_RERANK_CANDIDATES],
    max_candidates: usize,
    margin: f64,
    word_alpha: f64,
) -> Option<usize> {
    let limit = candidates.len().min(max_candidates).min(sources.len()).min(MAX_RERANK_CANDIDATES);
    if limit < 2 || context.is_empty() || margin <= 0.0 {
        return None;
    }
    // 字符 bigram 只承接「以汉字结尾」的已上屏上下文；数字/标点结尾时不猜测，
    // 避免覆盖数字量词调频等既有规则（如 买了3 + jin → 斤）。
    if !context.chars().last().is_some_and(is_han) {
        return None;
    }
    let leader_layer = layer_of(sources[0]);
    if !is_pure_han(&candidates[0]) {
        return None;
    }
    let last_ctx = context.chars().rev().next().unwrap_or('\0');
    // 门控：若当前首选的第一个字已被上下文末字直接观察到，说明已有字符 bigram 证据支持原首选，
    // 不再用二级模型覆盖（例如「今天天气很好」+ haoma 保留「好吗」）。
    let leader_first = candidates[0].chars().next().unwrap_or('\0');
    if lm.observes(last_ctx, leader_first) {
        return None;
    }
    // 字符上下文分 + WFQ1 语料词频先验 + 用户证据，全部为自然对数域可加项。
    let score_of = |pos: usize, word: &str| -> f64 {
        user_bonuses[pos] + lm.score(context, word) + word_alpha * lm.word_log_prob(word)
    };
    let leader_score = score_of(0, &candidates[0]);
    let leader_observed = lm.has_observed_transition(context, &candidates[0]);
    let mut best: Option<(f64, usize)> = None;
    for pos in 1..limit {
        if layer_of(sources[pos]) != leader_layer || !is_pure_han(&candidates[pos]) {
            continue;
        }
        // 上下文门控：首选已有语料直接观察到的字符 bigram 时，不允许被没有任何
        // 观察到字符搭配的候选仅凭词频先验压过（如 今天天气很好 + jiyao 保留 既要）。
        if leader_observed && !lm.has_observed_transition(context, &candidates[pos]) {
            continue;
        }
        let score = score_of(pos, &candidates[pos]);
        if score - leader_score >= margin {
            if best.is_none_or(|(b, _)| score > b) {
                best = Some((score, pos));
            }
        }
    }
    let (_, pos) = best?;
    if move_to_layer_front(candidates, sources, pos) {
        Some(pos)
    } else {
        None
    }
}

/// 可插拔上下文重排入口（兼容旧调用，不带用户证据）。
pub fn rerank(
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
    next_word_index: Option<&NextWordIndex>,
    char_lm: Option<&CharLm>,
    lm_margin: f64,
    word_alpha: f64,
    max_candidates: usize,
) -> RerankOutcome {
    rerank_weighted(
        context,
        candidates,
        sources,
        None,
        None,
        next_word_index,
        char_lm,
        lm_margin,
        word_alpha,
        max_candidates,
    )
}

/// v0.9.205：带系统权重与用户有效次数的统一打分入口。
/// `weights` 与 `user_effective_counts` 均按当前候选下标对齐；缺失时退化为原行为。
pub fn rerank_weighted(
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
    weights: Option<&[i64]>,
    user_effective_counts: Option<&[f64]>,
    next_word_index: Option<&NextWordIndex>,
    char_lm: Option<&CharLm>,
    lm_margin: f64,
    word_alpha: f64,
    max_candidates: usize,
) -> RerankOutcome {
    if context.is_empty() || candidates.len() < 2 {
        return RerankOutcome::default();
    }
    let limit = max_candidates.clamp(2, MAX_RERANK_CANDIDATES).min(candidates.len());
    let mut priors = [1.0f64; MAX_RERANK_CANDIDATES];
    let mut static_bases = [0.0f64; MAX_RERANK_CANDIDATES];
    let mut user_bonuses = [0.0f64; MAX_RERANK_CANDIDATES];
    if let Some(w) = weights {
        let mut total = 0.0f64;
        for i in 0..limit {
            let weight = w.get(i).copied().unwrap_or(0).max(0);
            static_bases[i] = static_log_score(weight);
            total += crate::candidate_ranker::static_prior_mass(weight);
        }
        if total > 0.0 {
            for i in 0..limit {
                let weight = w.get(i).copied().unwrap_or(0).max(0);
                priors[i] = (crate::candidate_ranker::static_prior_mass(weight) / total)
                    .clamp(1e-12, 1.0 - 1e-12);
            }
        }
    } else {
        for i in 0..limit {
            priors[i] = 1.0 / limit as f64;
        }
    }
    if let Some(counts) = user_effective_counts {
        for i in 0..limit {
            let eff = counts.get(i).copied().unwrap_or(0.0);
            if eff > 0.0 {
                user_bonuses[i] = user_evidence_bonus(priors[i], eff);
            }
        }
    }
    if let Some(index) = next_word_index {
        if let Some((pos, _suffix_len)) = promote_by_next_word(
            index,
            context,
            candidates,
            sources,
            &static_bases,
            &user_bonuses,
            limit,
        ) {
            return RerankOutcome { changed: true, source: RerankSource::NextWord, moved_from: Some(pos) };
        }
    }
    if let Some(lm) = char_lm {
        if let Some(pos) = promote_by_charlm(
            lm,
            context,
            candidates,
            sources,
            &user_bonuses,
            limit,
            lm_margin,
            word_alpha,
        ) {
            return RerankOutcome { changed: true, source: RerankSource::CharLm, moved_from: Some(pos) };
        }
    }
    RerankOutcome::default()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lm_asset() -> CharLm {
        // 与 context_charlm 单测相同结构的最小模型：你→好 强，你→们 弱，好→的 强。
        let mut ctxs: Vec<(u32, Vec<(u32, u32)>, u32)> = vec![
            ('你' as u32, vec![('好' as u32, 8), ('们' as u32, 2)], 10),
            ('好' as u32, vec![('的' as u32, 4)], 4),
        ];
        ctxs.sort_by_key(|x| x.0);
        let mut unis: Vec<(u32, u32)> = vec![('你' as u32, 10), ('好' as u32, 9), ('们' as u32, 2), ('的' as u32, 20)];
        unis.sort_by_key(|x| x.0);
        let entries: usize = ctxs.iter().map(|x| x.1.len()).sum();
        let (ctx_off, ctx_size) = (48usize, ctxs.len() * 16);
        let (entry_off, entry_size) = (ctx_off + ctx_size, entries * 8);
        let (uni_off, uni_size) = (entry_off + entry_size, unis.len() * 8);
        let mut out = b"CLM1".to_vec();
        for v in [1u32, ctxs.len() as u32, entries as u32, unis.len() as u32, ctx_off as u32, ctx_size as u32,
                  entry_off as u32, entry_size as u32, uni_off as u32, uni_size as u32,
                  unis.iter().map(|x| x.1).sum::<u32>()] {
            out.extend_from_slice(&v.to_le_bytes());
        }
        let mut start = 0u32;
        for (cp, items, total) in &ctxs {
            out.extend_from_slice(&cp.to_le_bytes());
            out.extend_from_slice(&start.to_le_bytes());
            out.extend_from_slice(&(items.len() as u16).to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&total.to_le_bytes());
            start += items.len() as u32;
        }
        for (_, items, _) in &ctxs {
            for (cp, cnt) in items {
                out.extend_from_slice(&cp.to_le_bytes());
                out.extend_from_slice(&cnt.to_le_bytes());
            }
        }
        for (cp, cnt) in &unis {
            out.extend_from_slice(&cp.to_le_bytes());
            out.extend_from_slice(&cnt.to_le_bytes());
        }
        CharLm::from_bytes(out).unwrap()
    }

    #[test]
    fn charlm_promotes_only_within_same_layer_and_margin() {
        let lm = lm_asset();
        let mut c = vec!["们好".to_string(), "好的".to_string(), "好们".to_string()];
        let mut s = vec![0u8, 0, 0];
        let out = rerank("你好", &mut c, &mut s, None, Some(&lm), 0.5, DEFAULT_WORD_ALPHA, 40);
        assert!(out.changed);
        assert_eq!(out.source, RerankSource::CharLm);
        assert_eq!(c[0], "好的");
        // 不同硬分层不得被字符模型越过：completion(1) 不得压过 exact(0)
        let mut c2 = vec!["们好".to_string(), "好的".to_string()];
        let mut s2 = vec![0u8, 7];
        let out2 = rerank("你好", &mut c2, &mut s2, None, Some(&lm), 0.5, DEFAULT_WORD_ALPHA, 40);
        assert!(!out2.changed);
        assert_eq!(c2, ["们好", "好的"]);
    }

    #[test]
    fn rerank_only_permutes_candidates() {
        let lm = lm_asset();
        let mut c = vec!["们好".to_string(), "好的".to_string(), "好们".to_string()];
        let mut s = vec![0u8, 0, 0];
        let before = c.clone();
        let out = rerank("你好", &mut c, &mut s, None, Some(&lm), 0.5, DEFAULT_WORD_ALPHA, 40);
        assert!(out.changed);
        let mut a = before; let mut b = c.clone();
        a.sort(); b.sort();
        assert_eq!(a, b, "重排只能置换顺序，不能新增或删除候选");
        assert_eq!(s.len(), c.len());
    }

    #[test]
    fn rerank_with_user_evidence_prevents_weak_context_from_overriding_learned_leader() {
        let lm = lm_asset();
        let mut c = vec!["们好".to_string(), "好的".to_string()];
        let mut s = vec![0u8, 0];
        // 没有用户证据时，字符模型会在 margin 0.5 以上把「好的」提首。
        let baseline = rerank("你好", &mut c.clone(), &mut s.clone(), None, Some(&lm), 0.5, DEFAULT_WORD_ALPHA, 40);
        assert_eq!(baseline.source, RerankSource::CharLm);
        // 用户对「们好」有足够多次选择，同一量纲的先验 + 用户证据应阻止弱上下文覆盖。
        let out = rerank_weighted(
            "你好",
            &mut c,
            &mut s,
            Some(&[1000, 200]),
            Some(&[10.0, 0.0]),
            None,
            Some(&lm),
            0.5,
            DEFAULT_WORD_ALPHA,
            40,
        );
        assert_eq!(c[0], "们好", "用户证据必须参与上下文重排的统一打分: {out:?}");
    }

    #[test]
    fn empty_context_never_changes_order() {
        let lm = lm_asset();
        let mut c = vec!["们好".to_string(), "好的".to_string()];
        let mut s = vec![0u8, 0];
        let out = rerank("", &mut c, &mut s, None, Some(&lm), 0.1, DEFAULT_WORD_ALPHA, 40);
        assert!(!out.changed);
        assert_eq!(c, ["们好", "好的"]);
    }
}
