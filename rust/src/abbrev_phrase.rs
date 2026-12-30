//! 混合简拼/全拼词组组合候选（v0.9.136）。
//!
//! 当用户输入类似 `ni'h'b'j`（全拼 + 多个声母）或 `dag'hai'y'd's'r`（长句混合缩写）时，
//! 引擎的常规切开与整句路径无法把缩写段展开成正确全拼，快照里只剩截断前缀候选。
//! 这里只在命中含多个非完整音节的多段输入时触发：
//! 1. 6 段以内先按左右两块（每侧 2..=3 段）切成少量候选分组；
//! 2. 长句或两词切分无结果时，在 8 段 / 12 字母上限内做连续分段的多词 DP 组合
//!    （每词 2..=4 段、整句最多 8 字 / 4 词）；
//! 3. 每个连续分段在现有 Session 中临时 Cancel + 重放查询词典候选（只保留简拼与
//!    canonical 全拼首字母严格一致的整词，避免模糊音污染），查询结束后恢复原组字；
//! 4. 组合整句用词频对数 + 稀疏词对 bigram（命中才加分）+ 省/地级市命名实体小先验排序。
//!
//! 全部复用现有离线词库与 bigram 表，不新增模型或网络调用；仅在多段混合缩写时
//! 才发生少量轻量探测，不进入全拼/普通输入的逐键热路径。

use msime_engine::{CandidateSource, Command, NgramTable, Session};

use crate::context_charlm::CharLm;

use crate::place_names::PLACE_NAMES;

/// 单侧最多取多少条词参与交叉组合；`b'j` 的「北京」排第 4，取 8 可稳定覆盖。
const SIDE_LIMIT: usize = 8;
/// 参与组合的单侧词最低词频权重：过滤词典里的负权/低频同音词（如 `senhuo` 的「森或」-1572），
/// 避免与高频词交叉出「森或官方」这类低质组合盖过原有模糊音首选。
// v0.9.207：q(raw 1,000) = 6909（log1p_milli_v1）。
const MIN_COMPONENT_WEIGHT: i64 = 6_909;
/// 最多返回多少条组合短语给快照层。
const COMBO_LIMIT: usize = 12;
/// 稀疏 bigram 分数权重（与引擎整句解码的 bigram_weight 同量级）。
const BIGRAM_WEIGHT: f64 = 2.0;
/// 省/地级市短名在组合候选中的命名实体先验加分（约 2 nat，可覆盖常见功能词
/// 与地名之间的词频差，例如「你好北京」与「你好比较」）。
const PLACE_BONUS: f64 = 2.0;
/// 词库整词词频达到该阈值时，纯声母输入已由词库完整命中（如 g'l'd'q→格力电器），
/// 缩写组合层不再用「地名+高频词」合成候选覆盖它。
const MIN_FULL_WORD_OVERRIDE_WEIGHT: i64 = 6_909;

#[derive(Clone)]
struct SpanWord {
    word: String,
    weight: i64,
}

/// 最长支持的混合缩写分段数：覆盖「大概还有多少人」(7 段) 这类 7~8 字整句。
const MAX_SEGMENTS: usize = 8;
/// 输入字母总上限，避免长串缩写触发过多词典探测。
const MAX_LETTERS: usize = 12;
/// 多词 DP 合成整句的最大汉字数（原两词组合为 6 字，长句放宽到 8 字）。
const MAX_COMBO_CHARS: usize = 8;
/// 多词 DP 最多拼接的词数，避免纯缩写串合成过长噪声短语。
const MAX_COMBO_WORDS: usize = 4;
/// 每个分段位置保留的候选路径数，控制多词 DP 的探测/组合规模。
const DP_PATH_LIMIT: usize = 24;
/// 字符 bigram 语言模型在长句 DP 中的权重：只做词内/跨词搭配微调，
/// 不改变 6 段以内既有两词组合路径。
const CHARLM_WEIGHT: f64 = 0.15;

/// 把引擎 preedit 的每个撇号块进一步拆成「完整音节 / 声母」序列，写入起止区间。
///
/// 引擎自身并不总会把连续声母逐个用撇号分开：例如 `nihshj` 的 preedit 可能是
/// `nih'shj`。这里在每个撇号块内先贪心取最长完整音节（`nih` → `ni`+`h`），
/// 再按 `zh/ch/sh` 双字母声母或单字母声母切分（`shj` → `sh`+`j`），
/// 从而让混合缩写识别不依赖引擎的撇号摆放。
fn tokenize_preedit(
    preedit: &str,
    starts: &mut [usize; MAX_SEGMENTS],
    ends: &mut [usize; MAX_SEGMENTS],
) -> Option<usize> {
    let bytes = preedit.as_bytes();
    if bytes.is_empty() {
        return Some(0);
    }
    let mut count = 0usize;
    let mut letters = 0usize;
    let mut chunk_start = 0usize;
    let mut i = 0usize;
    while i <= bytes.len() {
        let at_end = i == bytes.len();
        if !at_end && bytes[i] != b'\'' {
            if !bytes[i].is_ascii_lowercase() {
                return None;
            }
            i += 1;
            continue;
        }
        // 处理 [chunk_start, i) 这个不带撇号的字母块。
        let chunk_end = i;
        let mut pos = chunk_start;
        while pos < chunk_end {
            if count >= MAX_SEGMENTS || letters >= MAX_LETTERS {
                return None;
            }
            let remain = chunk_end - pos;
            let mut matched = 0usize;
            for len in (1..=remain.min(6)).rev() {
                if crate::engine::is_complete_pinyin_syllable(&preedit[pos..pos + len]) {
                    matched = len;
                    break;
                }
            }
            if matched == 0 {
                if remain >= 2 && matches!(&preedit[pos..pos + 2], "zh" | "ch" | "sh") {
                    matched = 2;
                } else {
                    matched = 1;
                }
            }
            starts[count] = pos;
            ends[count] = pos + matched;
            count += 1;
            letters += matched;
            if letters > MAX_LETTERS {
                return None;
            }
            pos += matched;
        }
        chunk_start = i + 1;
        if at_end {
            break;
        }
        i += 1;
    }
    Some(count)
}

fn is_abbrev_at(preedit: &str, starts: &[usize; MAX_SEGMENTS], ends: &[usize; MAX_SEGMENTS], idx: usize) -> bool {
    !crate::engine::is_complete_pinyin_syllable(&preedit[starts[idx]..ends[idx]])
}

/// 快速形状预判：preedit 是否可能触发混合缩写组合。
/// 只做定长栈扫描，不分配；普通全拼（所有分段都是完整音节）直接返回 false。
pub(crate) fn looks_like_abbrev_phrase(preedit: &str) -> bool {
    if preedit.is_empty() || preedit.len() > 24 {
        return false;
    }
    // 尚未打完的单个音节（如 `zhon` 正在打 `zhong`）会被 tokenize 拆成 `zh+o+n`
    // 而误判成两个缩写段，进而在每个这样的前缀按键上跑整句合成（实测 3ms 尖刺）。
    // 无撇号且整体是完整音节前缀时一定不是在写混合简拼，直接跳过。
    if !preedit.contains('\'')
        && preedit.bytes().all(|b| b.is_ascii_lowercase())
        && crate::engine::is_pinyin_syllable_prefix(preedit)
    {
        return false;
    }
    let mut starts = [0usize; MAX_SEGMENTS];
    let mut ends = [0usize; MAX_SEGMENTS];
    let Some(count) = tokenize_preedit(preedit, &mut starts, &mut ends) else {
        return false;
    };
    let mut letters = 0usize;
    let mut abbrev_segments = 0usize;
    for s in 0..count {
        letters += ends[s] - starts[s];
        if is_abbrev_at(preedit, &starts, &ends, s) {
            abbrev_segments += 1;
        }
    }
    // 至少两个缩写段；混合输入（至少一个完整音节）全部接管。
    if count < 2 || letters < 2 || letters > MAX_LETTERS || abbrev_segments < 2 {
        return false;
    }
    // 纯声母简拼只接管 4 段（两个双字母半边，如 nhbj / zhgrm / zgrm），
    // 更长整句（mtyqq、wmyqqgy 等）继续交给 vendor 的整句 DP，避免双重合成抢位。
    if abbrev_segments == count && count != 4 {
        return false;
    }
    // 混合输入只要有两个以上缩写段就接管：6 段以内走两词快路径，
    // 7~8 段长句由下方多词 DP 逐段展开，不再受「左右各 ≤3 段」门槛限制。
    true
}

/// 查询一个连续分段区间（如 `ni'h` 或 `b'j`）的整词候选。
/// 调用方负责最终恢复原组字。
fn query_span(session: &mut Session, segs: &[&str]) -> Vec<SpanWord> {
    let letters: String = segs.concat();
    session.command(Command::Cancel);
    for b in letters.bytes() {
        session.character(b, false);
    }
    let mut out: Vec<SpanWord> = Vec::with_capacity(SIDE_LIMIT);
    if let Some((_prediction, cands)) = session.display_candidates_borrowed() {
        for item in cands.iter().take(24) {
            let word = item.word.as_str();
            if word.is_empty()
                || !word.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
            {
                continue;
            }
            let canonical = item.canonical_pinyin.as_str();
            if canonical.is_empty() || !canonical_matches_segments(canonical, segs) {
                continue;
            }
            if item.weight < MIN_COMPONENT_WEIGHT {
                continue;
            }
            if out.iter().any(|w| w.word == word) {
                continue;
            }
            out.push(SpanWord { word: word.to_owned(), weight: item.weight });
            if out.len() >= SIDE_LIMIT {
                break;
            }
        }
    }
    out
}

/// canonical 全拼与输入分段逐段对齐：
/// - 完整音节段（如 `ni`）要求 canonical 对应音节完全相同；
/// - 缩写段（如 `h` / `b` / `zh`）要求 canonical 对应音节以该串开头；
/// - 音节数必须等于分段数。这样 `ni'h` 只接受 `ni'hao` 类词、`b'j` 只接受
///   b+j 起音的词，不接受模糊音/错切召回。
fn canonical_matches_segments(canonical: &str, segs: &[&str]) -> bool {
    let mut it = canonical.split('\'').filter(|s| !s.is_empty());
    for seg in segs {
        let Some(syl) = it.next() else {
            return false;
        };
        let ok = if crate::engine::is_complete_pinyin_syllable(seg) {
            syl == *seg
        } else {
            syl.starts_with(seg)
        };
        if !ok {
            return false;
        }
    }
    it.next().is_none()
}

fn is_place_name(word: &str) -> bool {
    PLACE_NAMES.binary_search(&word).is_ok()
}

#[derive(Clone)]
struct PhrasePath {
    text: String,
    last_word: String,
    score: f64,
    chars: usize,
    word_count: usize,
    place: bool,
}

/// 7~8 段长句或两词切分无解时，用连续分段多词 DP 拼出整句。
/// 每个词覆盖 2..=4 个分段、至少 2 个汉字；整句最多 MAX_COMBO_WORDS 词 /
/// MAX_COMBO_CHARS 字。调用方负责最终恢复原组字。
fn build_multiword_combos(
    session: &mut Session,
    segs: &[&str],
    bigram: Option<&NgramTable>,
    charlm: Option<&CharLm>,
    pure_initial: bool,
) -> Vec<(String, f64)> {
    let n = segs.len();
    let mut dp: Vec<Vec<PhrasePath>> = vec![Vec::new(); n + 1];
    dp[0].push(PhrasePath {
        text: String::new(),
        last_word: String::new(),
        score: 0.0,
        chars: 0,
        word_count: 0,
        place: false,
    });
    for end in 1..=n {
        let min_start = end.saturating_sub(4);
        let mut next: Vec<PhrasePath> = Vec::new();
        for start in min_start..end {
            let span_len = end - start;
            if !(2..=4).contains(&span_len) || dp[start].is_empty() {
                continue;
            }
            let letters: usize = segs[start..end].iter().map(|s| s.len()).sum();
            if letters < 2 {
                continue;
            }
            let span_words = query_span(session, &segs[start..end]);
            if span_words.is_empty() {
                continue;
            }
            for w in &span_words {
                let wchars = w.word.chars().count();
                if wchars < 2 {
                    continue;
                }
                let ww = crate::candidate_ranker::static_log_score(w.weight);
                let wplace = is_place_name(&w.word);
                for prev in &dp[start] {
                    if prev.word_count >= MAX_COMBO_WORDS {
                        continue;
                    }
                    let chars = prev.chars + wchars;
                    if chars > MAX_COMBO_CHARS {
                        continue;
                    }
                    let mut score = prev.score + ww;
                    if let Some(lm) = charlm {
                        score += CHARLM_WEIGHT * lm.score(&prev.text, &w.word);
                    }
                    if !prev.last_word.is_empty() {
                        if let Some(table) = bigram {
                            let b = table.bigram(&prev.last_word, &w.word) as f64;
                            if b > 0.0 {
                                score += BIGRAM_WEIGHT * b;
                            }
                        }
                    }
                    if !prev.place && wplace {
                        score += PLACE_BONUS;
                    }
                    let text = format!("{}{}", prev.text, w.word);
                    let path = PhrasePath {
                        text,
                        last_word: w.word.clone(),
                        score,
                        chars,
                        word_count: prev.word_count + 1,
                        place: prev.place || wplace,
                    };
                    if let Some(slot) = next.iter_mut().find(|p| p.text == path.text) {
                        if path.score > slot.score {
                            *slot = path;
                        }
                    } else {
                        next.push(path);
                    }
                }
            }
        }
        next.sort_by(|a, b| {
            b.score
                .partial_cmp(&a.score)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| a.chars.cmp(&b.chars))
                .then_with(|| a.text.cmp(&b.text))
        });
        next.truncate(DP_PATH_LIMIT);
        dp[end] = next;
    }
    let mut out: Vec<(String, f64)> = Vec::new();
    for path in &dp[n] {
        if path.word_count < 2 || path.chars < 2 || (pure_initial && !path.place) {
            continue;
        }
        if let Some(slot) = out.iter_mut().find(|(w, _)| w == &path.text) {
            if path.score > slot.1 {
                slot.1 = path.score;
            }
        } else {
            out.push((path.text.clone(), path.score));
        }
    }
    out
}

/// 为混合缩写 preedit 生成组合整句候选（已按分数降序）。
/// 无论成功与否都会恢复原组字；不修改学习数据。
pub(crate) fn build_abbrev_phrases(
    session: &mut Session,
    preedit: &str,
    bigram: Option<&NgramTable>,
    charlm: Option<&CharLm>,
) -> Vec<String> {
    if !looks_like_abbrev_phrase(preedit) {
        return Vec::new();
    }
    let mut starts = [0usize; MAX_SEGMENTS];
    let mut ends = [0usize; MAX_SEGMENTS];
    let Some(count) = tokenize_preedit(preedit, &mut starts, &mut ends) else {
        return Vec::new();
    };
    let segs: Vec<&str> = (0..count).map(|i| &preedit[starts[i]..ends[i]]).collect();
    let original_letters: String = segs.concat();
    if original_letters.len() < 2 || original_letters.len() > 12 {
        return Vec::new();
    }
    // 纯声母 4 段输入（无完整音节）只在组合中含省/地级市名时接管，
    // 避免把已由 vendor 正确组合的 `zgrm -> 中国人民` 改写为高频误切「这个人们」。
    let pure_initial = !segs.iter().any(|s| crate::engine::is_complete_pinyin_syllable(s));
    // 混合输入中，供应商当前 Top1 若已与全部输入分段逐段对齐（如 `shenhuogf` → 神火股份），
    // 说明引擎/自定义词库已正确组合，合成层不得用高频通用词（神火官方）覆盖它；
    // 纯声母 4 段（如 nhbj）仍允许词库薄弱时由地名词组覆盖低权误切「拈花把酒」，
    // 但已有高权完整词库整词（如 g'l'd'q → 格力电器）时不得被「桂林地球」类组合抢占。
    if let Some((_pred, cands)) = session.display_candidates_borrowed() {
        if !pure_initial {
            if let Some(first) = cands.first() {
                // 只有词库真实整词才受保护；`你好比较` 这类由整句拼接出来的同音节候选
                // 仍应允许合成层用 bigram/地名证据选出更合适的「你好北京」。
                if matches!(first.source, CandidateSource::Database)
                    && !first.sentence_association
                    && !first.fuzzy
                    && first.corrected_from.is_empty()
                    && !first.word.is_empty()
                    && !first.canonical_pinyin.is_empty()
                    && canonical_matches_segments(first.canonical_pinyin.as_str(), &segs)
                {
                    return Vec::new();
                }
            }
        } else if {
            // `sh'g'f'l` 这类含双字母声母（zh/ch/sh）的简拼，段边界比分段全单字母更明确：
            // 只要词库已有整词覆盖全部输入（如「申购费率」），即使词频不高也优先保留词库整词，
            // 不让「上海国富论」这类多词合成短语覆盖它；纯单字母 4 段仍沿用高权重门槛。
            let has_multi_letter_initial = segs.iter().any(|seg| seg.len() > 1);
            let min_override = if has_multi_letter_initial { 1 } else { MIN_FULL_WORD_OVERRIDE_WEIGHT };
            cands.iter().take(48).any(|item| {
            matches!(item.source, CandidateSource::Database)
                && !item.sentence_association
                && !item.fuzzy
                && item.corrected_from.is_empty()
                && item.weight >= min_override
                && ((item.word.chars().count() == segs.len()
                        && canonical_matches_segments(item.canonical_pinyin.as_str(), &segs))
                    // 4 段纯声母末尾是单字母虚词（如 g'l'd'd → 高利贷+的）时，
                    // 已有高权 3 字词覆盖前三段，就保留 vendor 的虚词补全，不再塞地名词组。
                    || (segs.len() == 4
                        && item.word.chars().count() == 3
                        && canonical_matches_segments(item.canonical_pinyin.as_str(), &segs[..3])))
            })
        } {
            return Vec::new();
        }
    }
    // (word, score)
    let mut combos: Vec<(String, f64)> = Vec::new();
    for k in 1..segs.len() {
        let left = &segs[..k];
        let right = &segs[k..];
        if left.len() > 3 || right.len() > 3 {
            continue;
        }
        // 允许「完整词 + 缩写词」（如 ni'hao'b'j → 你好北京、bei'jing'n'h → 北京你好），
        // 不再要求两侧都必须含缩写段；单字切分仍会在下方按每侧 ≥2 字母/双字词过滤。
        // 每侧至少要有 2 个拼音字母才可能命中双字词；像 `ni'h'b'j` 的 3+1 切分
        // 右侧 `j` 只能出单字，直接跳过，少一次 Cancel/重放探测，保住末键时延。
        let left_letters: usize = left.iter().map(|s| s.len()).sum();
        let right_letters: usize = right.iter().map(|s| s.len()).sum();
        if left_letters < 2 || right_letters < 2 {
            continue;
        }
        let left_words = query_span(session, left);
        if left_words.is_empty() {
            continue;
        }
        let right_words = query_span(session, right);
        if right_words.is_empty() {
            continue;
        }
        for l in &left_words {
            // 只做「词组 + 词组」组合；排除 `bu'f'f` 这类原本已由引擎正确处理的
            // 单字 + 单字碎片（如「部分分」），避免合成层抢走既有 Top1。
            if l.word.chars().count() < 2 {
                continue;
            }
            let lw = crate::candidate_ranker::static_log_score(l.weight);
            for r in &right_words {
                if r.word.chars().count() < 2 {
                    continue;
                }
                let word = format!("{}{}", l.word, r.word);
                let chars = word.chars().count();
                if chars < 2 || chars > 6 {
                    continue;
                }
                let mut score = lw + crate::candidate_ranker::static_log_score(r.weight);
                if let Some(table) = bigram {
                    let b = table.bigram(&l.word, &r.word) as f64;
                    if b > 0.0 {
                        score += BIGRAM_WEIGHT * b;
                    }
                }
                let place_hit = is_place_name(&l.word) || is_place_name(&r.word);
                if pure_initial && !place_hit {
                    continue;
                }
                if place_hit {
                    score += PLACE_BONUS;
                }
                if let Some(slot) = combos.iter_mut().find(|(w, _)| w == &word) {
                    if score > slot.1 {
                        slot.1 = score;
                    }
                } else {
                    combos.push((word, score));
                }
            }
        }
    }
    // 6 段以内的两词快路径无结果，或 7~8 段长句无法靠一次两词切分覆盖时，
    // 回退到连续分段多词 DP（如 dag'hai'y'd's'r → 大概 + 还有 + 多少人）。
    if combos.is_empty() && segs.len() > 2 {
        combos = build_multiword_combos(session, &segs, bigram, charlm, pure_initial);
    }
    // 恢复原组字状态（与原 probe_corrections 一致：Cancel 后按原字母重放）。
    session.command(Command::Cancel);
    for b in original_letters.bytes() {
        session.character(b, false);
    }
    if combos.is_empty() {
        return Vec::new();
    }
    combos.sort_by(|a, b| {
        b.1.partial_cmp(&a.1)
            .unwrap_or(std::cmp::Ordering::Equal)
            // 同分时短词优先，其次按字典序稳定输出。
            .then_with(|| a.0.chars().count().cmp(&b.0.chars().count()))
            .then_with(|| a.0.cmp(&b.0))
    });
    combos.into_iter().take(COMBO_LIMIT).map(|(w, _)| w).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shape_predicate_matches_mixed_abbreviations_only() {
        assert!(looks_like_abbrev_phrase("ni'h'b'j"));
        assert!(looks_like_abbrev_phrase("ni'h'b"));
        // 引擎把连续声母并成一块（nih'shj / ni'shh）时也要能识别。
        assert!(looks_like_abbrev_phrase("nih'shj"));
        assert!(looks_like_abbrev_phrase("ni'shh"));
        assert!(looks_like_abbrev_phrase("ni'h'zh'g"));
        // 4 段纯声母简拼可以安全接管（两词各两字），如你好北京 / 中国人民。
        assert!(looks_like_abbrev_phrase("n'h'b'j"));
        assert!(looks_like_abbrev_phrase("zh'g'r'm"));
        // 7~8 段长句混合缩写（完整音节 + 多个单字母声母）进入多词组合层。
        assert!(looks_like_abbrev_phrase("dag'hai'y'd's'r"));
        assert!(looks_like_abbrev_phrase("dag'hai'y'd's'r't"));
        // 超过 8 段上限仍交回 vendor，避免无界探测。
        assert!(!looks_like_abbrev_phrase("dag'hai'y'd's'r't'w"));
        // 3 段或 5 段以上纯声母简拼留给 vendor 整句 DP。
        assert!(!looks_like_abbrev_phrase("m't'y'q'q"));
        assert!(!looks_like_abbrev_phrase("n'h'b"));
        assert!(!looks_like_abbrev_phrase("n'h"));
        // 全拼与单一缩写段不进组合层
        assert!(!looks_like_abbrev_phrase("ni'hao'bei'jing"));
        assert!(!looks_like_abbrev_phrase("ni'h"));
        assert!(!looks_like_abbrev_phrase("nihao"));
        // 正在逐键输入的单个未完成音节（zhon→zhong、chon→chong）不能当成混合简拼合成整句。
        assert!(!looks_like_abbrev_phrase("zhon"));
        assert!(!looks_like_abbrev_phrase("chon"));
        assert!(!looks_like_abbrev_phrase(""));
        assert!(crate::engine::is_pinyin_syllable_prefix("zhon"));
        assert!(!crate::engine::is_pinyin_syllable_prefix("nhbj"));
    }

    #[test]
    fn canonical_initials_filter_rejects_fuzzy_and_wrong_length() {
        assert!(canonical_matches_segments("bei'jing", &["b", "j"]));
        assert!(canonical_matches_segments("ni'hao", &["ni", "h"]));
        assert!(!canonical_matches_segments("li'he'biao", &["ni", "h", "b", "j"]));
        assert!(!canonical_matches_segments("bi'jiao", &["b", "j", "x"]));
        assert!(!canonical_matches_segments("bi'jiao", &["ni", "h"]));
        assert!(!canonical_matches_segments("", &["b", "j"]));
    }

    #[test]
    fn place_names_table_is_sorted_for_binary_search() {
        assert!(PLACE_NAMES.binary_search(&"北京").is_ok());
        assert!(PLACE_NAMES.binary_search(&"赣州").is_ok());
        let mut sorted = PLACE_NAMES.to_vec();
        sorted.sort_unstable();
        assert_eq!(PLACE_NAMES, sorted.as_slice());
    }
}