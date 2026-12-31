//! 全拼切分（quanpin.md §3）：最少音节切分、按撇号分段的字面切分、以及可按纠错类型过滤的别名切分。

use std::collections::HashMap;
use std::sync::OnceLock;

use super::syllables::{intact_piece, intact_pinyin_list, is_prefix_piece, MAX_SYLLABLE_LENGTH};
use crate::types::{autocorrect_type, request_autocorrect_mask};

/// At most this many correction paths per part and in the cartesian product (QQ:39).
pub const CORRECTION_PATH_LIMIT: usize = 32;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CutMode {
    /// 抑制纠错时按原字母切分，优先把整段读成完整音节。
    Greedy,
    /// 保留全部别名读法，找不到路径时按字面切分。
    Correction,
    /// 只允许指定类型的纠错别名。
    CorrectionTypes(u32),
}

const ALIAS_TYPES: u32 =
    autocorrect_type::TRANSPOSITION | autocorrect_type::DELETION | autocorrect_type::INSERTION;

impl CutMode {
    pub(crate) fn for_autocorrect_types(types: u32) -> Self {
        match types & ALIAS_TYPES {
            0 => Self::Greedy,
            ALIAS_TYPES => Self::Correction,
            types => Self::CorrectionTypes(types),
        }
    }

    /// 会话沿用两个旧开关的兼容映射，与词典查询使用同一掩码。
    pub(crate) fn for_legacy_autocorrect_types(types: u32) -> Self {
        Self::for_autocorrect_types(request_autocorrect_mask(
            types & autocorrect_type::TRANSPOSITION != 0,
            types & autocorrect_type::NEIGHBOR != 0,
        ))
    }
}

/// 短拼音切分使用栈上的动态规划表；更长输入继续使用堆回退，避免扩大递归调用方的栈帧。
const SMALL_MIN_CUT_LENGTH: usize = 64;

/// 优先使用最少音节数，同数时递归选择更短的首音节；空结果表示无法切分（QU:354-422）。
pub fn cut_one_piece_min_segments(pinyin: &str, intact_only: bool) -> Vec<String> {
    with_minimum_cut(pinyin, intact_only, |best| {
        let segment_count = best[0].map_or(0, |(_, count)| count);
        let mut segments = Vec::with_capacity(segment_count);
        let mut index = 0;
        while index < pinyin.len() {
            let Some((end, _)) = best[index] else {
                return Vec::new();
            };
            segments.push(pinyin[index..end].to_owned());
            index = end;
        }
        segments
    })
}

// 切分结果与完整性检查共享同一张表，调用方只在需要返回路径时构造字符串。
fn with_minimum_cut<T>(
    pinyin: &str,
    intact_only: bool,
    operation: impl FnOnce(&[Option<(usize, usize)>]) -> T,
) -> T {
    if pinyin.len() <= SMALL_MIN_CUT_LENGTH {
        let mut best = [None; SMALL_MIN_CUT_LENGTH + 1];
        return with_minimum_cut_best(
            pinyin,
            intact_only,
            &mut best[..pinyin.len() + 1],
            operation,
        );
    }
    let mut best = vec![None; pinyin.len() + 1];
    with_minimum_cut_best(pinyin, intact_only, &mut best, operation)
}

fn with_minimum_cut_best<T>(
    pinyin: &str,
    intact_only: bool,
    best: &mut [Option<(usize, usize)>],
    operation: impl FnOnce(&[Option<(usize, usize)>]) -> T,
) -> T {
    let bytes = pinyin.as_bytes();
    let length = bytes.len();
    let in_set = |piece: &[u8]| {
        if intact_only {
            intact_piece(piece).is_some()
        } else {
            is_prefix_piece(piece)
        }
    };
    // best[i] = (end of the first piece, segment count) of the chosen cut of `pinyin[i..]`. The C++ memoised recursion's result at an index does not depend on call order, so filling it from the back gives the same cuts.
    for index in (0..length).rev() {
        let mut chosen: Option<(usize, usize)> = None;
        // Longest piece first; both sets only hold pieces of at most six letters.
        for end in (index + 1..=length.min(index + MAX_SYLLABLE_LENGTH)).rev() {
            if !in_set(&bytes[index..end]) {
                continue;
            }
            let count = if end == length {
                1
            } else {
                match best[end] {
                    Some((_, suffix_count)) => 1 + suffix_count,
                    None => continue,
                }
            };
            chosen = match chosen {
                None => Some((end, count)),
                Some((_, best_count)) if count < best_count => Some((end, count)),
                // Equal counts: the shorter first piece hands the next syllable the consonant (`fan'gan`), QU:409-413.
                Some((best_end, best_count)) if count == best_count && end < best_end => {
                    Some((end, count))
                }
                unchanged => unchanged,
            };
        }
        best[index] = chosen;
    }
    operation(best)
}

/// QQ:913-944: cut each `'`-part; a failed part is kept raw unless `intact_only`, which fails the whole input.
pub fn cut_pinyin_greedy(pinyin: &str, intact_only: bool) -> Vec<String> {
    if pinyin.is_empty() {
        return Vec::new();
    }
    if !pinyin.contains('\'') {
        return cut_one_piece_min_segments(pinyin, intact_only);
    }
    let mut merged = Vec::with_capacity(pinyin.len());
    for part in pinyin.split('\'') {
        let cut = cut_one_piece_min_segments(part, intact_only);
        if !cut.is_empty() {
            merged.extend(cut);
        } else if !part.is_empty() {
            if intact_only {
                return Vec::new();
            }
            merged.push(part.to_owned());
        }
    }
    merged
}

#[derive(Clone, Copy)]
struct CorrectionAlias {
    reading: &'static str,
    required_type: u32,
}

type CorrectionAliases = HashMap<String, Vec<CorrectionAlias>>;

/// 按首选读法排序的别名。每条读法单独归类，因为相同输入可对应不同种类的改写（QQ:43-95）。
fn correction_aliases() -> &'static CorrectionAliases {
    use autocorrect_type::{DELETION, INSERTION, TRANSPOSITION};

    static ALIASES: OnceLock<CorrectionAliases> = OnceLock::new();
    ALIASES.get_or_init(|| {
        fn add_alias(
            aliases: &mut CorrectionAliases,
            typed: String,
            reading: &'static str,
            required_type: u32,
        ) {
            let readings = aliases.entry(typed).or_default();
            if !readings.iter().any(|alias| alias.reading == reading) {
                readings.push(CorrectionAlias {
                    reading,
                    required_type,
                });
            }
        }
        fn add_suffix_aliases(
            aliases: &mut CorrectionAliases,
            canonical_suffix: &str,
            typed_suffix: &str,
            required_type: u32,
        ) {
            for &syllable in intact_pinyin_list() {
                if let Some(prefix) = syllable.strip_suffix(canonical_suffix) {
                    add_alias(
                        aliases,
                        format!("{prefix}{typed_suffix}"),
                        syllable,
                        required_type,
                    );
                }
            }
        }
        // 插入顺序决定主读法。额外的 h 只在它确实是多打时归入 INSERTION。
        let mut aliases = HashMap::new();
        add_suffix_aliases(&mut aliases, "iang", "aing", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "uang", "aung", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "ian", "ain", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "uan", "aun", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "iao", "aio", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "ing", "ihng", INSERTION);
        add_suffix_aliases(&mut aliases, "ang", "agn", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "eng", "egn", TRANSPOSITION);
        add_alias(&mut aliases, "egn".to_owned(), "eng", TRANSPOSITION);
        // jv 是合法的输入写法，ju 是规范读音；它不属于误按修正。
        add_alias(&mut aliases, "jv".to_owned(), "ju", 0);
        // 漏掉尾 g，例如 zhonguo 可以从 zhon'guo 恢复成 zhong'guo。
        add_suffix_aliases(&mut aliases, "ong", "on", DELETION);
        add_suffix_aliases(&mut aliases, "hang", "ahng", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "ang", "ahng", INSERTION);
        add_suffix_aliases(&mut aliases, "heng", "ehng", TRANSPOSITION);
        add_suffix_aliases(&mut aliases, "eng", "ehng", INSERTION);
        aliases
    })
}

/// The longest piece the correction cut can read: alias keys run to seven letters (`shuahng`), past the longest syllable.
fn max_correction_piece_length() -> usize {
    static LENGTH: OnceLock<usize> = OnceLock::new();
    *LENGTH.get_or_init(|| {
        correction_aliases()
            .keys()
            .map(String::len)
            .max()
            .unwrap_or(0)
            .max(MAX_SYLLABLE_LENGTH)
    })
}

#[derive(Debug, Clone)]
struct RankedPath {
    segments: Vec<RankedSegment>,
}

#[derive(Debug, Clone, Copy)]
struct RankedSegment {
    reading: &'static str,
    typed_length: usize,
    correction_rank: usize,
}

/// QQ:97-200. An empty part has one empty path.
fn cut_one_piece_with_corrections(pinyin: &str, types: u32) -> Vec<Vec<&'static str>> {
    let bytes = pinyin.as_bytes();
    let length = bytes.len();
    let aliases = correction_aliases();
    let max_piece = max_correction_piece_length();
    // paths[i] = the ranked cuts of `pinyin[i..]`, filled from the back; the C++ memo gives the same lists whatever the call order.
    let mut paths: Vec<Vec<RankedPath>> = vec![Vec::new(); length + 1];
    paths[length] = vec![RankedPath {
        segments: Vec::new(),
    }];
    for index in (0..length).rev() {
        let mut ranked = Vec::new();
        let mut minimum = usize::MAX;
        for end in (index + 1..=length.min(index + max_piece)).rev() {
            let Ok(typed) = std::str::from_utf8(&bytes[index..end]) else {
                continue;
            };
            // 先过滤别名，再决定它能否参与最少音节路径；没有可用别名时照常尝试字面音节。
            let mut readings = aliases
                .get(typed)
                .into_iter()
                .flatten()
                .filter(|alias| alias.required_type == 0 || types & alias.required_type != 0)
                .map(|alias| alias.reading)
                .peekable();
            let literal = if readings.peek().is_none() {
                let Some(syllable) = intact_piece(typed.as_bytes()) else {
                    continue;
                };
                Some(syllable)
            } else {
                None
            };
            let Some(suffix_count) = paths[end].first().map(|path| path.segments.len()) else {
                continue;
            };
            // 后缀表只保留最少音节路径，同一终点生成的候选音节数一致。
            let count = 1 + suffix_count;
            if count > minimum {
                continue;
            }
            if count < minimum {
                ranked.clear();
                minimum = count;
            }
            for (rank, reading) in readings.chain(literal).enumerate() {
                for suffix in &paths[end] {
                    // 首条完整后缀路径出现时才预留原有初始容量，不可达位置保持空缓冲。
                    if ranked.is_empty() {
                        ranked.reserve_exact(CORRECTION_PATH_LIMIT);
                    }
                    let mut segments = Vec::with_capacity(1 + suffix.segments.len());
                    segments.push(RankedSegment {
                        reading,
                        typed_length: end - index,
                        correction_rank: rank,
                    });
                    segments.extend_from_slice(&suffix.segments);
                    ranked.push(RankedPath { segments });
                }
            }
        }
        // 音节数已在构建阶段筛选，完整长度序列仍优先于所有别名排名。
        ranked.sort_by(|lhs, rhs| {
            lhs.segments
                .iter()
                .map(|segment| segment.typed_length)
                .cmp(rhs.segments.iter().map(|segment| segment.typed_length))
                .then_with(|| {
                    lhs.segments
                        .iter()
                        .map(|segment| segment.correction_rank)
                        .cmp(rhs.segments.iter().map(|segment| segment.correction_rank))
                })
        });
        ranked.dedup_by(|later, earlier| {
            later
                .segments
                .iter()
                .map(|segment| segment.reading)
                .eq(earlier.segments.iter().map(|segment| segment.reading))
        });
        ranked.truncate(CORRECTION_PATH_LIMIT);
        paths[index] = ranked;
    }
    std::mem::take(&mut paths[0])
        .into_iter()
        .map(|path| {
            path.segments
                .into_iter()
                .map(|segment| segment.reading)
                .collect()
        })
        .collect()
}

/// QQ:97-234: alias-aware cut of every `'`-part and their cartesian product, capped at `CORRECTION_PATH_LIMIT`. An empty part (trailing `'`) contributes nothing; a non-empty part without a path empties the result.
pub fn cut_pinyin_with_corrections(pinyin: &str) -> Vec<Vec<String>> {
    cut_pinyin_with_correction_types(pinyin, ALIAS_TYPES)
}

fn cut_pinyin_with_correction_types(pinyin: &str, types: u32) -> Vec<Vec<String>> {
    if !pinyin.contains('\'') {
        return cut_one_piece_with_corrections(pinyin, types)
            .into_iter()
            .map(|path| path.into_iter().map(str::to_owned).collect())
            .collect();
    }
    let mut merged: Vec<Vec<&'static str>> = vec![Vec::new()];
    for part in pinyin.split('\'') {
        let part_paths = cut_one_piece_with_corrections(part, types);
        if part_paths.is_empty() {
            return Vec::new();
        }
        let capacity = CORRECTION_PATH_LIMIT.min(merged.len().saturating_mul(part_paths.len()));
        let mut combined = Vec::with_capacity(capacity);
        'product: for head in &merged {
            for tail in &part_paths {
                let mut path = Vec::with_capacity(head.len() + tail.len());
                path.extend_from_slice(head);
                path.extend_from_slice(tail);
                combined.push(path);
                if combined.len() == CORRECTION_PATH_LIMIT {
                    break 'product;
                }
            }
        }
        merged = combined;
    }
    merged
        .into_iter()
        .map(|path| path.into_iter().map(str::to_owned).collect())
        .collect()
}

/// QQ:946-976.
pub fn cut_pinyin_by_mode(pinyin: &str, mode: CutMode) -> Vec<Vec<String>> {
    let preferred = match mode {
        // 保留完整字面读法，避免拒绝 `gong'gan` 后把 `gongan` 切成不完整的 `gon'gan`。
        CutMode::Greedy => {
            let complete = cut_pinyin_greedy(pinyin, true);
            if complete.is_empty() {
                Vec::new()
            } else {
                vec![complete]
            }
        }
        CutMode::Correction => cut_pinyin_with_corrections(pinyin),
        CutMode::CorrectionTypes(types) => cut_pinyin_with_correction_types(pinyin, types),
    };
    if !preferred.is_empty() {
        return preferred;
    }
    let greedy = cut_pinyin_greedy(pinyin, false);
    if let Some(literal) = cut_with_only_unfinished_tail(pinyin, &greedy) {
        return vec![literal];
    }
    if greedy.is_empty() {
        Vec::new()
    } else {
        vec![greedy]
    }
}

/// 末尾还在输入时，优先把残缺限制在末音节。保留完整路径、手动边界和确实包含简拼的回退路径。
fn cut_with_only_unfinished_tail(pinyin: &str, greedy: &[String]) -> Option<Vec<String>> {
    let (last, head) = greedy.split_last()?;
    if intact_piece(last.as_bytes()).is_some()
        || head
            .iter()
            .all(|piece| intact_piece(piece.as_bytes()).is_some())
        || !pinyin.bytes().all(|byte| byte.is_ascii_lowercase())
    {
        return None;
    }
    // 从短尾找起，保留尽可能长的完整字面前缀。
    let max_tail = pinyin.len().saturating_sub(1).min(MAX_SYLLABLE_LENGTH - 1);
    for tail_length in 1..=max_tail {
        let (prefix, tail) = pinyin.split_at(pinyin.len() - tail_length);
        if !is_prefix_piece(tail.as_bytes()) || intact_piece(tail.as_bytes()).is_some() {
            continue;
        }
        let mut segments = cut_one_piece_min_segments(prefix, true);
        if !segments.is_empty() {
            segments.push(tail.to_owned());
            return Some(segments);
        }
    }
    None
}

/// Split on `'`, keeping empty parts; empty input gives no segments (QQ:978-986).
pub fn split_segments(segmentation: &str) -> Vec<String> {
    if segmentation.is_empty() {
        return Vec::new();
    }
    let count = segmentation.bytes().filter(|&byte| byte == b'\'').count() + 1;
    let mut segments = Vec::with_capacity(count);
    segments.extend(segmentation.split('\'').map(str::to_owned));
    segments
}

/// Join with `'` (QQ:988-1000).
pub fn join_segments(segments: &[String]) -> String {
    segments.join("'")
}

/// 输入非空，且每个撇号分段都能完整切分为合法音节（QU:424-445）。
pub fn is_complete_pinyin_input(pinyin: &str) -> bool {
    !pinyin.is_empty()
        && pinyin
            .split('\'')
            .all(|part| !part.is_empty() && with_minimum_cut(part, true, |best| best[0].is_some()))
}

/// 整串是一段正在打的合法全拼：前面全是完整音节，末尾至多跟一个还没打完的音节（`wozaishiyongsougo` 的 `go`、`nenggoube` 的 `be`、单独的 `zho`）。带 `'` 的输入不算，手动边界另有规则（#11772）。
pub fn reads_as_full_pinyin_while_typing(pinyin: &str) -> bool {
    if pinyin.is_empty() || pinyin.contains('\'') || !pinyin.is_ascii() {
        return false;
    }
    if is_complete_pinyin_input(pinyin) {
        return true;
    }
    // A complete syllable is at most six letters, so an unfinished one is at most five.
    (1..=pinyin.len().min(MAX_SYLLABLE_LENGTH - 1)).any(|tail_length| {
        let (head, tail) = pinyin.split_at(pinyin.len() - tail_length);
        is_prefix_piece(tail.as_bytes()) && (head.is_empty() || is_complete_pinyin_input(head))
    })
}

/// The first letter of each non-empty segment (QQ:245-256).
pub fn segments_to_jianpin(segments: &[String]) -> String {
    let mut result = String::with_capacity(segments.len());
    for segment in segments {
        if let Some(initial) = segment.chars().next() {
            result.push(initial);
        }
    }
    result
}


