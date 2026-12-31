//! Correction resolution, series keys, alternative-segmentation merging and autocorrect marking (quanpin.md §4.2-§4.3, §7.5, §7.7, §11.1-§11.2). Pure functions over rows; the dictionary drives them.

use std::collections::HashSet;
use std::fmt::Write;

use crate::pinyin::autocorrect::{
    autocorrect_cut_kbest, looks_like_syllable_with_jianpin_tail, AutocorrectCut,
};
use crate::pinyin::jianpin::has_single_middle_initial;
use crate::pinyin::segment::{join_segments, reads_as_full_pinyin_while_typing};
use crate::pinyin::syllables::{
    has_only_complete_pinyin_segments, intact_pinyin_list, is_intact, is_prefix,
};
use crate::types::{autocorrect_type, CandidateSource, WordItem};

/// How many ranked correction cuts feed the query pipeline: the primary cut becomes the query key and the rest ride along as alternative segmentations. Dropped-initial keys such as `uan` have 10-15 equally weighted deletion targets (cuan/duan/guan/...), and k = 3 cut the list by table order before reaching the right reading (quan'li for uanli); k = 9 lifted R@1/R@3 on the deletion and mixed eval sets with no p95 change (QD:90-97).
pub const AUTOCORRECT_CUT_KBEST: usize = 9;
pub const ALTERNATIVE_SEGMENTATION_CANDIDATE_LIMIT: usize = 128;
/// 被保护的那个座位只抬升「根本看不见」的读法。已经出现在首页上的读法保留权重挣来的名次：调频学习写的就是权重，
/// 再钉一次等于把用户刚打出来的名次覆盖掉。6 是缺省页大小，而且故意不跟随每页候选数设置（QD:29-34，overlays.md §1.1）。
/// 它和 `QuanpinDictionary::first_page_rows` 是两回事：那条问的是「这一页放不放得下」，所以跟随宿主的每页候选数；
/// 这条保护的是跨输入的固定座位，因此写死。
pub const ALTERNATIVE_SEGMENTATION_FIRST_PAGE_SIZE: usize = 6;
/// Where the promoted best alternative lands.
pub const BEST_ALTERNATIVE_SEGMENTATION_INDEX: usize = 1;
/// An alternative is promoted only when its best weight is at least 1% of the primary reading's top weight; rarer re-segmentations are noise.
pub const ALTERNATIVE_SEGMENTATION_PROMOTION_RATIO: i64 = 100;
pub const MAX_SYLLABLES_FOR_MULTIPLE_SEGMENTATIONS: usize = 4;
/// Continuations are only taken up to three syllables longer: past that the rows' weights have dropped to a few dozen and the seats are better left to prefix characters (QD:23-25).
pub const LONGER_PHRASE_EXTRA_SYLLABLES: usize = 3;
/// 补全词最多并入这么多条。精确同音词够填一页时整组补全词都不并入（见 `query_series`），这个上限再压住同长度表不足一页时补全词能占的座位。
pub const LONGER_PHRASE_LIMIT: usize = 3;
/// 完整输入切分后的精确同音词与同音节补全两字词合计稀疏（不足 28 个）时，把更长的常用补全词上限放宽到 24，
/// 让词库中的真实短语先于首音节单字填充候选池，避免整页都是单字兜底。
pub const SPARSE_LONGER_PHRASE_LIMIT: usize = 24;
/// 稀疏完整输入的目标多字词数量：先用同音节补全两字词填，再用长词补到至少 28 个，其余位置才留给首音节单字。
pub const SPARSE_PHRASE_WORD_TARGET: usize = 28;
const SMALL_UNIQUE_ROWS: usize = 64;

/// How one raw input is read (QD:110-215).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SeriesResolution {
    pub corrected_input: bool,
    pub corrected: Vec<String>,
    pub alternative_corrected_cuts: Vec<Vec<String>>,
    pub costlier_corrected_cuts: Vec<Vec<String>>,
    /// 输入本身是一段正在打的合法全拼时找到的纠错读法（主读法、同成本读法、更贵读法依次排列）。它们不当主键、不进按词频竞争的备选，查询时整组从第二页开头接上，不抢首选也不上首页（#11772）。
    pub deferred_corrected_cuts: Vec<Vec<String>>,
    /// 输入按字面一种切法也没有，主读法是前段连邻键一起纠出来的（#12277）。这时几种同成本读法一样可疑，带简拼尾巴的也要一起查。
    pub unreadable_input: bool,
    pub segmentation: String,
    pub cache_key: String,
}

/// QD:110-215, before memoisation.
pub fn resolve_series_query(
    raw: &str,
    segments: &[String],
    autocorrect_types: u32,
) -> SeriesResolution {
    let mut result = SeriesResolution::default();
    // Guard order matters: the jianpin-shape predicate runs before the search so a guarded input never pays for it. Both guards say "the user did not mistype". The base segmentation is deliberately not part of the gate: the search works on the raw letters, and an empty base cut (a dropped initial such as uanli for quan'li) is often exactly the input that needs correcting.
    let eligible = autocorrect_types != 0
        && !raw.contains('\'')
        && !has_only_complete_pinyin_segments(segments)
        && !looks_like_syllable_with_jianpin_tail(raw)
        && !is_prefix_plus_complete_syllable(raw);
    if eligible {
        let unreadable = unreadable(raw, segments);
        // 「do」是 dou/dong 的未完成前缀，「y」是末音节声母：doy 应按 dou'y / dong'y 的双字混合输入读，
        // 而不是整串纠成一个 dou 后只剩单字。整串纠错已有双音节读法（如 zhopin -> zuo'pin）时
        // 保留它作主读法，只把前缀补全当备选参与词频竞争；否则前缀补全直接作主读法。
        let prefix_completion = incomplete_prefix_with_jianpin_tail(raw).and_then(|(head, tail)| {
            let mut completions: Vec<&'static str> = intact_pinyin_list()
                .iter()
                .copied()
                .filter(|completion| completion.starts_with(head))
                .collect();
            // 补全成本按漏掉的字母数算：do -> dou 比 do -> dong 更接近原串，优先作主读法
            // （doyin 应先把抖音放在前排，而不是 dong'yin 的动因）。
            completions.sort_by_key(|completion| completion.len());
            let (first, rest) = completions.split_first()?;
            let mut cuts = vec![vec![(*first).to_owned(), tail.to_owned()]];
            cuts.extend(
                rest.iter()
                    .map(|completion| vec![(*completion).to_owned(), tail.to_owned()]),
            );
            Some(cuts)
        });
        if let Some((cuts, tail)) = correction_cuts(raw, autocorrect_types, unreadable) {
            result.unreadable_input = unreadable;
            // 打对了一半的全拼（`wozaishiyongsougo` 正打到 `gou` 的 `go`）不能被纠错读法抢走主键：那样已经读出来的字会被改读、分组被重新拆开（#11772）。纠错读法仍查，只是排到字面读法后面。
            // MiniIME：末尾重复字母（如 wanshanghaoo / jintiantianqizhenhaoo）属于明确笔误，
            // 即使整串仍能切成合法音节也优先采用删一字母的纠错读法，不把纠错推迟到字面句之后。
            let repeated_tail = raw.len() >= 4 && {
                let bytes = raw.as_bytes();
                bytes[bytes.len() - 1] == bytes[bytes.len() - 2]
            };
            if !repeated_tail
                && (reads_as_full_pinyin_while_typing(raw)
                    || has_single_middle_initial(segments.iter().map(String::as_str)))
            {
                defer_cuts(&mut result, cuts, tail);
                if let Some(prefix_cuts) = prefix_completion {
                    result.deferred_corrected_cuts.extend(prefix_cuts);
                }
            } else if let Some(mut prefix_cuts) = prefix_completion {
                let whole_multi = tail.is_empty()
                    && cuts.first().is_some_and(|cut| cut.segments.len() >= 2);
                if whole_multi {
                    result.corrected_input = true;
                    populate_from_cuts(&mut result, cuts, tail);
                    result.alternative_corrected_cuts.extend(prefix_cuts);
                } else {
                    let primary = prefix_cuts.remove(0);
                    result.corrected_input = true;
                    result.corrected = primary;
                    result.alternative_corrected_cuts = prefix_cuts;
                }
            } else {
                result.corrected_input = true;
                populate_from_cuts(&mut result, cuts, tail);
            }
        } else if let Some(mut prefix_cuts) = prefix_completion {
            let primary = prefix_cuts.remove(0);
            result.corrected_input = true;
            result.corrected = primary;
            result.alternative_corrected_cuts = prefix_cuts;
        }
    }
    // Both branches rebuild the segmentation from segments: they already carry the alias-normalised spelling, while a caller's explicit string could keep the alias spelling, and then nothing would look rewritten and "nue'hao" could never be marked. Delimiters sit on syllable boundaries, so split and join round-trip them.
    result.segmentation = if result.corrected_input {
        join_segments(&result.corrected)
    } else if segments.is_empty() {
        raw.to_string()
    } else {
        join_segments(segments)
    };
    result.cache_key = series_cache_key_with_prefix(
        raw,
        &result.segmentation,
        autocorrect_types,
        result.corrected_input,
    );
    result
}

/// 未完成音节前缀 + 后一音节（如 doy = do + y、doyu = do + yu、doyin = do + yin）：
/// `do` 是 dou/dong 的合法音节前缀但不是完整音节，漏打韵母时原先会被整串纠成 dou 只剩单字。
/// 尾巴只接受单个非韵母声母，或一个完整音节；避免把 sahng 这类整串换位笔误拆成两字。
fn incomplete_prefix_with_jianpin_tail(raw: &str) -> Option<(&str, &str)> {
    if raw.len() < 3 || !raw.bytes().all(|byte| byte.is_ascii_lowercase()) {
        return None;
    }
    let head_len = raw
        .char_indices()
        .map(|(index, _)| index)
        .find(|&index| {
            index >= 2 && {
                let tail = &raw[index..];
                (tail.len() == 1
                    && !matches!(tail, "a" | "e" | "i" | "o" | "u" | "v"))
                    || (tail.len() >= 2 && is_intact(tail))
            }
        })?;
    let (head, tail) = raw.split_at(head_len);
    if matches!(head, "zh" | "ch" | "sh") || is_intact(head) || !is_prefix(head) {
        return None;
    }
    if tail.len() == 1 && (!is_prefix(tail) || is_intact(tail)) {
        return None;
    }
    Some((head, tail))
}

/// 按字面一种切法也没有：切分为空，或调用方把整串原样当一段交来。
fn unreadable(raw: &str, segments: &[String]) -> bool {
    match segments {
        [] => true,
        [only] => only == raw && !is_prefix(raw) && !is_intact(raw),
        _ => false,
    }
}

/// 整串的纠错读法；整串搜不到时退到去掉末尾一两个字母简拼的前段，返回读法和那段简拼尾巴。
///
/// 前段默认不用邻键纠错。`unreadable` 是整串按字面一种切法也没有（`dhis`、`xhif`）：没有字面候选可以干扰，不纠就一个候选都没有，这时前段也试邻键（#12277）。
fn correction_cuts(
    raw: &str,
    autocorrect_types: u32,
    unreadable: bool,
) -> Option<(Vec<AutocorrectCut>, &str)> {
    let cuts = autocorrect_cut_kbest(raw, autocorrect_types, AUTOCORRECT_CUT_KBEST);
    if !cuts.is_empty() {
        return Some((cuts, ""));
    }
    // The k-best search only reaches the end when every segment is a complete syllable, so "hauzh" (hau typo + zh jianpin) fails outright. Retry on the head without a trailing incomplete syllable, shortest tail first so the correction explains as much of the input as possible. Neighbor corrections are left out of the head: they have the widest false-positive surface, and stacking them on a speculative jianpin boundary turns deletion-shaped input into noise (shng -> sun + g -> 笋干).
    correction_cuts_before_tail(raw, autocorrect_types & !autocorrect_type::NEIGHBOR).or_else(
        || {
            (unreadable && autocorrect_types & autocorrect_type::NEIGHBOR != 0)
                .then(|| correction_cuts_before_tail(raw, autocorrect_types))
                .flatten()
        },
    )
}

fn correction_cuts_before_tail(raw: &str, head_types: u32) -> Option<(Vec<AutocorrectCut>, &str)> {
    let mut tail_len = 1;
    while head_types != 0 && tail_len <= 2 && tail_len < raw.len() {
        let (head, tail) = raw.split_at(raw.len() - tail_len);
        tail_len += 1;
        if !is_prefix(tail) || is_intact(tail) {
            continue;
        }
        let head_cuts = autocorrect_cut_kbest(head, head_types, AUTOCORRECT_CUT_KBEST);
        if !head_cuts.is_empty() {
            return Some((head_cuts, tail));
        }
    }
    None
}

/// 合法全拼输入的纠错读法按原来的先后整组记下，主键仍是字面切分。
fn defer_cuts(result: &mut SeriesResolution, cuts: Vec<AutocorrectCut>, jianpin_tail: &str) {
    result.deferred_corrected_cuts = cuts
        .into_iter()
        .map(|cut| {
            let mut segments = cut.into_syllables();
            if !jianpin_tail.is_empty() {
                segments.push(jianpin_tail.to_string());
            }
            segments
        })
        .collect();
}

/// The primary cut defines the cost tier; same-cost readings compete with it on frequency, costlier ones stay behind it.
fn populate_from_cuts(
    result: &mut SeriesResolution,
    cuts: Vec<AutocorrectCut>,
    jianpin_tail: &str,
) {
    let to_segments = |cut: AutocorrectCut| {
        let mut segments = cut.into_syllables();
        if !jianpin_tail.is_empty() {
            segments.push(jianpin_tail.to_string());
        }
        segments
    };
    let mut cuts = cuts.into_iter();
    let primary = cuts.next().expect("autocorrect cuts are non-empty");
    for cut in cuts {
        if cut.same_cost_as(&primary) {
            result.alternative_corrected_cuts.push(to_segments(cut));
        } else {
            result.costlier_corrected_cuts.push(to_segments(cut));
        }
    }
    result.corrected = to_segments(primary);
}

/// `"T<types>:" + ("M:" | "A:") + (segmentation or raw)` (QD:63-67). The mask is part of the key because correction alternatives and typo sentences depend on it, and one input can be asked with different masks in a session (a suppressed input clears it for that input only).
pub fn series_cache_key(raw: &str, segmentation: &str, autocorrect_types: u32) -> String {
    series_cache_key_with_prefix(raw, segmentation, autocorrect_types, false)
}

fn series_cache_key_with_prefix(
    raw: &str,
    segmentation: &str,
    autocorrect_types: u32,
    corrected: bool,
) -> String {
    let mode = if raw.contains('\'') { "M:" } else { "A:" };
    let reading = if segmentation.is_empty() {
        raw
    } else {
        segmentation
    };
    // Reserve the complete key once: `resolve_series_query` used to format around a second
    // already-allocated key when adding the correction marker.
    let type_digits = if autocorrect_types == 0 {
        1
    } else {
        autocorrect_types.ilog10() as usize + 1
    };
    let mut key =
        String::with_capacity(reading.len() + 4 + type_digits + usize::from(corrected) * 2);
    if corrected {
        key.push_str("C:");
    }
    write!(&mut key, "T{autocorrect_types}:{mode}{reading}")
        .expect("writing a series cache key to String cannot fail");
    key
}

/// Lowercase, drop `'`, keep `v` distinct from `u` (QD:75-88). The ü alias rewrite is a marking source by product decision: a typed `nue` whose primary segmentation is `nve` must compare as different.
pub fn fold_reading(text: &str) -> String {
    let capacity = text.bytes().filter(|&byte| byte != b'\'').count();
    let mut folded = String::with_capacity(capacity);
    for character in text.chars().filter(|&character| character != '\'') {
        folded.push(character.to_ascii_lowercase());
    }
    folded
}

fn folded_reading_equal(left: &str, right: &str) -> bool {
    left.chars()
        .filter(|&character| character != '\'')
        .map(|character| character.to_ascii_lowercase())
        .eq(right
            .chars()
            .filter(|&character| character != '\'')
            .map(|character| character.to_ascii_lowercase()))
}

/// 这次查询的主切分或任一备选切分的字母和原文不同，也就是有纠错读法在作用。
pub fn has_corrected_cut(raw: &str, primary_segmentation: &str, corrected_cuts: &[String]) -> bool {
    std::iter::once(primary_segmentation)
        .chain(corrected_cuts.iter().map(String::as_str))
        .any(|cut| !cut.is_empty() && !folded_reading_equal(cut, raw))
}

/// v0.9.106：原地把读音折叠成小写去撇号串，复用调用方缓冲，避免每候选×每切分反复分配/扫描。
fn fold_reading_into(text: &str, out: &mut String) {
    out.clear();
    for byte in text.bytes() {
        if byte != b'\'' {
            out.push((byte as char).to_ascii_lowercase());
        }
    }
}

/// QD:1006-1054: rows read from a corrected cut get `corrected_from = fold(raw)`.
pub fn mark_autocorrect_candidates(
    candidates: &mut [WordItem],
    raw: &str,
    primary_segmentation: &str,
    corrected_cuts: &[String],
) {
    // A row comes from a corrected reading exactly when its letters equal some correction cut's letters while those differ from the typed letters. Comparing letters alone would also sweep up prefix rows the user spelled correctly (keneng -> ke, single-letter jianpin expansions); both rules together keep those unmarked.
    // v0.9.106：切分先各折叠一次并过滤掉等于原文的切分；候选读音只折叠一次，
    // 把 O(候选数×切分数×读音长度) 的重复字符流比较降为 O(候选数×读音长度 + 切分总长)。
    let folded_raw = fold_reading(raw);
    let mut folded_cuts: Vec<String> = Vec::with_capacity(corrected_cuts.len() + 1);
    for cut in std::iter::once(primary_segmentation).chain(corrected_cuts.iter().map(String::as_str)) {
        if cut.is_empty() {
            continue;
        }
        let folded = fold_reading(cut);
        if folded != folded_raw {
            folded_cuts.push(folded);
        }
    }
    if folded_cuts.is_empty() {
        return;
    }
    let mut buf = String::with_capacity(raw.len() + 8);
    let mut raw_letters: Option<String> = None;
    for item in candidates
        .iter_mut()
        .filter(|item| item.corrected_from.is_empty())
    {
        fold_reading_into(&item.pinyin, &mut buf);
        if folded_cuts.iter().any(|cut| cut == &buf) {
            let folded = raw_letters.get_or_insert_with(|| folded_raw.clone());
            item.corrected_from = folded.as_str().into();
        }
    }
}

/// 全辅音输入（`qjn`、`zhr`、`shng`）本身就是一串简拼，纠错只是另一种猜测（漏了或按偏了韵母）。字面简拼里读满全部按键的多字词条说明这串简拼确实对得上词，于是把它们挪到最前面；纠错读法和只读了一部分按键的字面行依次跟在后面，各自的相对顺序不变，纠错行照旧由 `mark_autocorrect_candidates` 打标。字面简拼一条整词都没有时列表原样不动，纠错读法继续打头。带元音的输入不走这条规则：`sahng` 的字面读法 sa'h'n'g 能读出「撒谎那个」，但那是音节加简拼的混合形状，误触的可能比简拼大得多（#9903）。
///
/// 两字母、三字母的简拼表很密，`zhr` 读满全部按键的 zh'r 词有上百条，全排在前面会把纠错读法挤出前几页，等于关掉了全辅音输入的纠错。所以原来打头的那条纠错候选最多退到 `kept_seat`（调用方给首页最后一个座位）：首位和前面的座位仍归字面简拼词，纠错读法在首页还看得见。
pub fn lead_literal_abbreviation_phrases(rows: &mut [WordItem], raw: &str, kept_seat: usize) {
    let consonants_only = !raw.is_empty()
        && raw.bytes().all(|byte| {
            byte.is_ascii_alphabetic()
                && !matches!(
                    byte.to_ascii_lowercase(),
                    b'a' | b'e' | b'i' | b'o' | b'u' | b'v'
                )
        });
    if !consonants_only {
        return;
    }
    // 匹配码折叠后等于原文字母，就是照原样读满了全部按键的字面行；纠错行的匹配码是改过的读音，整句行不算词条。
    let is_literal_phrase = |item: &WordItem| {
        !item.sentence_association
            && item.word.chars().nth(1).is_some()
            && folded_reading_equal(&item.pinyin, raw)
    };
    let phrases = rows.iter().filter(|item| is_literal_phrase(item)).count();
    if phrases == 0 {
        return;
    }
    // 字面行的匹配码是原文的前缀；不是前缀的打头行来自纠错读法。
    let correction_leads = rows.first().is_some_and(|item| {
        !is_literal_phrase(item) && !fold_reading(raw).starts_with(&fold_reading(&item.pinyin))
    });
    // 稳定排序只把字面整词提到前面，其余行保持原来的先后，原来打头的纠错行因此紧跟在字面整词后面。
    rows.sort_by_key(|item| !is_literal_phrase(item));
    if correction_leads && phrases > kept_seat {
        rows[kept_seat..=phrases].rotate_right(1);
    }
}

/// 带元音的混合简拼输入（如 renmb=ren'm'b、waijb=wai'j'b）被自动纠错改读时，字面读法能组成完整词条的字面整词要留在首屏：
/// 原首位纠错行退到第 2 位；首行已是字面词时不再改动（调用点可能在精确查询与模糊合并后各调用一次，必须幂等）。
/// 全辅音输入由 `lead_literal_abbreviation_phrases` 处理，这里不接管。
pub fn lead_literal_mixed_abbreviation_words(
    rows: &mut Vec<WordItem>,
    raw: &str,
    segment_count: usize,
) {
    if rows.is_empty() || segment_count < 2 {
        return;
    }
    let has_vowel = raw.bytes().any(|byte| {
        matches!(
            byte.to_ascii_lowercase(),
            b'a' | b'e' | b'i' | b'o' | b'u' | b'v'
        )
    });
    if !has_vowel {
        return;
    }
    let is_literal = |item: &WordItem| {
        !item.sentence_association
            && !item.fuzzy
            && item.word.chars().count() == segment_count
            && crate::text::is_all_han(&item.word)
            && folded_reading_equal(&item.pinyin, raw)
    };
    if is_literal(&rows[0]) {
        return;
    }
    if !rows.iter().any(is_literal) {
        return;
    }
    let all = std::mem::take(rows);
    let (mut literal, rest): (Vec<WordItem>, Vec<WordItem>) =
        all.into_iter().partition(is_literal);
    let mut rest = rest.into_iter();
    let leading = rest.next().expect("首行非字面词已排除空行");
    let first = literal.remove(0);
    let mut reordered = Vec::with_capacity(1 + 1 + literal.len() + rest.len());
    reordered.push(first);
    reordered.push(leading);
    reordered.extend(literal);
    reordered.extend(rest);
    *rows = reordered;
}

/// The promotion and union rule of `alternative_segmentation_page` (QD:888-945): `primary_full` and `alternatives` are the full-key rows of the primary and alternative segmentations; `result` is the series answer so far.
pub fn merge_alternative_segmentations(
    result: Vec<WordItem>,
    primary_full: Vec<WordItem>,
    alternatives: Vec<WordItem>,
) -> Vec<WordItem> {
    merge_alternative_rows(result, primary_full.into_iter(), alternatives)
}

/// 主行可逐条从缓存复制进最终向量，拥有页调用方仍直接移交行。
pub(super) fn merge_alternative_rows(
    result: Vec<WordItem>,
    mut primary_full: impl ExactSizeIterator<Item = WordItem>,
    alternatives: Vec<WordItem>,
) -> Vec<WordItem> {
    let Some(best_alternative) = alternatives.first() else {
        return result;
    };
    let capacity = result
        .len()
        .saturating_add(primary_full.len())
        .saturating_add(alternatives.len());
    let first_primary = primary_full.next();
    let promote = best_alternative
        .weight
        .saturating_mul(ALTERNATIVE_SEGMENTATION_PROMOTION_RATIO)
        >= first_primary.as_ref().map_or(0, |item| item.weight);
    // 先记录词面缓冲地址；移动 `WordItem` 不会改变其 `String` 缓冲，唯一词无需复制。存在同文行时保留文字副本，以便去重后回退到幸存行。
    let best_word_pointer = best_alternative.word.as_ptr();
    let mut merged = Vec::with_capacity(capacity);
    merged.extend(first_primary);
    merged.extend(primary_full);
    let duplicate_best_word = (promote
        && merged
            .iter()
            .chain(alternatives.iter().skip(1))
            .any(|item| item.word == best_alternative.word))
    .then(|| best_alternative.word.clone());

    merged.extend(alternatives);
    merged.sort_by_key(|item| std::cmp::Reverse(item.weight));
    retain_unique_sorted_rows(&mut merged);

    if promote {
        let at = merged
            .iter()
            .position(|item| item.word.as_ptr() == best_word_pointer)
            .or_else(|| {
                duplicate_best_word
                    .as_deref()
                    .and_then(|word| merged.iter().position(|item| item.word == word))
            });
        if let Some(at) = at {
            if at >= ALTERNATIVE_SEGMENTATION_FIRST_PAGE_SIZE {
                let promoted = merged.remove(at);
                merged.insert(BEST_ALTERNATIVE_SEGMENTATION_INDEX, promoted);
            }
        }
    }

    // All of `result`, not a suffix of it: the series answer carries whole-sentence rows inside its full-key group, so index arithmetic that assumes it starts with `primary_full` would drop them. The word dedup keeps the primary rows already merged from repeating.
    append_unique_words(&mut merged, result);
    merged
}

/// 末尾的 `er` 也可能是前一音节的 `e` 加上单字母简拼 `r`。
pub(super) fn trailing_er_abbreviation(segments: &[String]) -> Option<Vec<String>> {
    let [leading @ .., previous, last] = segments else {
        return None;
    };
    if last != "er" {
        return None;
    }
    let completed = format!("{previous}e");
    if !is_intact(&completed) {
        return None;
    }
    let mut alternative = leading.to_vec();
    alternative.extend([completed, "r".to_owned()]);
    Some(alternative)
}

/// 备选系列按匹配字母数稳定合并；词频和整句概率不作跨来源比较。
pub(super) fn merge_series_by_coverage(result: &mut Vec<WordItem>, supplemental: Vec<WordItem>) {
    result.extend(supplemental);
    sort_by_coverage_and_dedup(result);
}

/// v0.9.101：复用只读模糊热缓存切片合并，避免每键先克隆整份 Vec<WordItem> 再合并。
pub(super) fn merge_series_by_coverage_borrowed(
    result: &mut Vec<WordItem>,
    supplemental: &[WordItem],
) {
    result.extend_from_slice(supplemental);
    // v0.9.106：与稳定 sort_by_key 等价，但用栈上计数排序 + 原地环置换；
    // 覆盖度通常只有个位数档，96+96 条候选不再走 O(n²) 插入交换（此前模糊合并实测约 19µs）。
    let n = result.len();
    if n <= 512 {
        let mut cover = [0u16; 512];
        let mut max_cover = 0usize;
        let mut fast = true;
        for i in 0..n {
            let c = result[i]
                .pinyin
                .bytes()
                .filter(|&byte| byte != b'\'')
                .count();
            if c >= 512 {
                fast = false;
                break;
            }
            cover[i] = c as u16;
            if c > max_cover { max_cover = c; }
        }
        if fast {
            let mut counts = [0u16; 512];
            for i in 0..n { counts[cover[i] as usize] += 1; }
            let mut next_pos = [0u16; 512];
            let mut pos = 0u16;
            for c in (0..=max_cover).rev() {
                next_pos[c] = pos;
                pos += counts[c];
            }
            let mut order = [0u16; 512];
            for i in 0..n {
                let c = cover[i] as usize;
                order[next_pos[c] as usize] = i as u16;
                next_pos[c] += 1;
            }
            let mut dest = [0u16; 512];
            for new_pos in 0..n { dest[order[new_pos] as usize] = new_pos as u16; }
            let mut visited = [false; 512];
            for start in 0..n {
                if dest[start] as usize == start || visited[start] { continue; }
                let mut cur = start;
                let mut carry = std::mem::take(&mut result[cur]);
                loop {
                    visited[cur] = true;
                    let next = dest[cur] as usize;
                    std::mem::swap(&mut carry, &mut result[next]);
                    cur = next;
                    if cur == start { break; }
                }
            }
        } else {
            result.sort_by_key(|item| {
                std::cmp::Reverse(item.pinyin.bytes().filter(|&byte| byte != b'\'').count())
            });
        }
    } else {
        result.sort_by_key(|item| {
            std::cmp::Reverse(item.pinyin.bytes().filter(|&byte| byte != b'\'').count())
        });
    }
    retain_unique_sorted_rows(result);
}

fn sort_by_coverage_and_dedup(rows: &mut Vec<WordItem>) {
    rows.sort_by_key(|item| {
        std::cmp::Reverse(item.pinyin.bytes().filter(|&byte| byte != b'\'').count())
    });
    retain_unique_sorted_rows(rows);
}

/// 挂了逐键打分器时每条切分多解几条整句读法（`QuanpinDictionary::set_sentence_pool`），而打分器只比较前九条回答整串的行（`ordering::COMPARED_LIMIT`）。主切分多出来的读法照原样排在备选切分的整句前面，就会把备选切分的整句挤出比较：「fangan」的主切分是 fan'gan，多解三条「反感…」以后，备选切分 fang'an 的「两个方案都挺好的」排到第十位，模型再也看不到它，首选从「方案」变成「反感」。
///
/// 所以主切分（第一条整句所在的切分）的整句只留前 `kept` 条在原位，其余挪到所有备选切分的整句之后；整句只来自一条切分时什么都不动。`kept` 是不挂打分器时的条数，备选切分进入比较的那几条因此和以前相同，多解的读法只占用原来空着的比较位。只动来源为词网格、读满整串、不是纠错读出的行，其余行的座位不变。
pub(super) fn defer_pooled_sentences(rows: &mut Vec<WordItem>, raw: &str, kept: usize) {
    let letters = |text: &str| text.bytes().filter(|&byte| byte != b'\'').count();
    let full = letters(raw);
    let slots: Vec<usize> = rows
        .iter()
        .enumerate()
        .filter(|(_, row)| {
            row.source == CandidateSource::Generated
                && row.sentence_association
                && row.corrected_from.is_empty()
                && letters(&row.pinyin) == full
        })
        .map(|(index, _)| index)
        .collect();
    let Some(&first) = slots.first() else {
        return;
    };
    let primary = rows[first].canonical_pinyin.clone();
    if slots
        .iter()
        .all(|&index| rows[index].canonical_pinyin == primary)
    {
        return;
    }
    // 新的第 k 个整句座位放原来第 `order[k]` 个整句。
    let mut order = Vec::with_capacity(slots.len());
    let mut deferred = Vec::new();
    let mut primary_seen = 0;
    for (position, &index) in slots.iter().enumerate() {
        if rows[index].canonical_pinyin == primary {
            primary_seen += 1;
            if primary_seen > kept {
                deferred.push(position);
                continue;
            }
        }
        order.push(position);
    }
    if deferred.is_empty() {
        return;
    }
    order.extend(deferred);
    // 先按座位从后往前取出全部整句，再按新顺序从前往后放回原来的座位。
    let mut taken: Vec<Option<WordItem>> = slots
        .iter()
        .rev()
        .map(|&index| Some(rows.remove(index)))
        .collect();
    taken.reverse();
    for (&index, &from) in slots.iter().zip(&order) {
        let row = taken[from].take().expect("each sentence is placed once");
        rows.insert(index, row);
    }
}

/// 对已排序的行按词面去重，保留首条及原有向量容量。
fn retain_unique_sorted_rows(rows: &mut Vec<WordItem>) {
    // 候选页规模内直接扫描已保留的词，避免为一次合并建立临时哈希表和布尔数组。
    if rows.len() <= SMALL_UNIQUE_ROWS {
        let mut write = 0;
        for read in 0..rows.len() {
            if rows[..write]
                .iter()
                .any(|item| item.word == rows[read].word)
            {
                continue;
            }
            if write != read {
                rows.swap(write, read);
            }
            write += 1;
        }
        rows.truncate(write);
        return;
    }
    // Borrow words while calculating each first occurrence, then retain in place after releasing the set.
    let mut seen = HashSet::with_capacity(rows.len());
    let duplicates = rows
        .iter()
        .enumerate()
        .filter_map(|(index, item)| (!seen.insert(item.word.as_str())).then_some(index))
        .collect::<Vec<_>>();
    drop(seen);
    let mut duplicates = duplicates.into_iter().peekable();
    let mut write = 0;
    for read in 0..rows.len() {
        if duplicates.peek() == Some(&read) {
            duplicates.next();
            continue;
        }
        if write != read {
            rows.swap(write, read);
        }
        write += 1;
    }
    rows.truncate(write);
}

/// Append the rows whose word is not already present (QD:993-1004). A row repeated inside `rows` is kept once, as the reference's scan over the growing list does.
pub fn append_unique_words(result: &mut Vec<WordItem>, rows: Vec<WordItem>) {
    if rows.is_empty() {
        return;
    }
    if result.len().saturating_add(rows.len()) <= SMALL_UNIQUE_ROWS {
        // 候选总量很小时边追加边扫描结果，避免建立临时哈希表和保留标记数组。
        result.reserve(rows.len());
        for item in rows {
            if result.iter().any(|existing| existing.word == item.word) {
                continue;
            }
            result.push(item);
        }
        return;
    }
    // Borrow words while checking duplicates, then release the borrows before moving rows into the result.
    let mut seen = HashSet::with_capacity(result.len().saturating_add(rows.len()));
    seen.extend(result.iter().map(|item| item.word.as_str()));
    let duplicates = rows
        .iter()
        .enumerate()
        .filter_map(|(index, item)| (!seen.insert(item.word.as_str())).then_some(index))
        .collect::<Vec<_>>();
    drop(seen);
    let unique_count = rows.len() - duplicates.len();
    result.reserve(unique_count);
    let mut duplicates = duplicates.into_iter().peekable();
    result.extend(rows.into_iter().enumerate().filter_map(|(index, item)| {
        if duplicates.peek() == Some(&index) {
            duplicates.next();
            None
        } else {
            Some(item)
        }
    }));
}



/// 合法前缀（单字母简拼声母，非独立音节）+ 合法全拼后缀（至少 2 字母的完整音节）：
/// 如 sji = s + ji、zsji? 不应先被删字纠错吞掉中间字母 j 变成 si。
/// 命中时应优先按该分段查混合简拼/全拼，再考虑单音节模糊纠错。
fn is_prefix_plus_complete_syllable(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    if bytes.len() < 3 || !bytes.iter().all(|b| b.is_ascii_lowercase()) {
        return false;
    }
    for prefix_len in 1..=2usize.min(bytes.len() - 2) {
        let prefix = &raw[..prefix_len];
        let suffix = &raw[prefix_len..];
        // 两字母前缀里只有 zh/ch/sh 本身能当声母；do/ro/to 这类只是普通音节前缀，
        // 不能当成简拼首字母（否则 doyu / doyin 会被挡在纠错外，只剩单字）。
        if prefix_len == 2 && !matches!(prefix, "zh" | "ch" | "sh") {
            continue;
        }
        // 前缀必须是合法声母/简拼前缀且自身不是完整音节（排除 a/e/o 等独立韵母）
        if is_prefix(prefix) && !is_intact(prefix) && suffix.len() >= 2 && is_intact(suffix) {
            return true;
        }
    }
    false
}


