//! Quanpin autocorrect (quanpin.md §7.1-§7.4). The static correction tables are generated at first use rather than ported from `autocorrect_table.h`: each syllable of the intact list yields its one-edit variants under four rules (swap two adjacent letters, replace a letter with a QWERTY neighbour, drop a letter, insert a repeat or neighbour of an adjacent letter), and every variant of three to six letters that is not itself a syllable becomes a `(wrong, correct)` row of that rule's table. These are the rules of the reference build's table generator, which the `GEN` citations below give by line; it left the tree with the C++ engine. A unit test pins the per-type row counts (807 / 4442 / 340 / 11939) and rows against a fixture dumped from that header.

#[cfg(test)]
use std::collections::BTreeSet;
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

use super::active_helpcode::strip_active_helpcodes;
#[cfg(test)]
use super::syllables::is_intact;
use super::syllables::{intact_piece, intact_pinyin_list, is_prefix_piece, MAX_SYLLABLE_LENGTH};
use crate::types::autocorrect_type;

/// Tie-break weights; the corrected-edge count is always the primary key (QUH:73-84).
pub const TRANSPOSITION_WEIGHT: i32 = 10;
pub const DELETION_WEIGHT: i32 = 11;
pub const INSERTION_WEIGHT: i32 = 12;
/// A repeated adjacent key is a common physical-keyboard slip and should win over a generic extra-letter correction.
pub const REPEATED_INSERTION_WEIGHT: i32 = 10;
pub const NEIGHBOR_WEIGHT: i32 = 13;
pub const MAX_AUTOCORRECT_EDGES: usize = 3;
pub const MAX_AUTOCORRECT_INPUT_LENGTH: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct AutocorrectCutSegment {
    pub syllable: String,
    /// The typed letters this syllable was read from.
    pub raw_text: String,
    pub start: usize,
    pub corrected: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct AutocorrectCut {
    pub segments: Vec<AutocorrectCutSegment>,
    pub edge_count: usize,
    pub weight: i32,
}

impl AutocorrectCut {
    pub fn is_empty(&self) -> bool {
        self.segments.is_empty()
    }

    pub fn same_cost_as(&self, other: &AutocorrectCut) -> bool {
        self.edge_count == other.edge_count && self.weight == other.weight
    }

    pub fn into_syllables(self) -> Vec<String> {
        self.segments
            .into_iter()
            .map(|segment| segment.syllable)
            .collect()
    }
}

/// QWERTY letter-key neighbours, the generator's finger-movement table (GEN:36-63), indexed by `letter - b'a'`.
const QWERTY_NEIGHBORS: [&[u8]; 26] = [
    b"qwsz",   // a
    b"vghn",   // b
    b"xdfv",   // c
    b"serfcx", // d
    b"wrsd",   // e
    b"drtgvc", // f
    b"ftyhbv", // g
    b"gyujnb", // h
    b"uojk",   // i
    b"huikmn", // j
    b"jiolm",  // k
    b"kop",    // l
    b"njk",    // m
    b"bhjm",   // n
    b"ipkl",   // o
    b"ol",     // p
    b"wa",     // q
    b"etdf",   // r
    b"awdexz", // s
    b"ryfg",   // t
    b"yihj",   // u
    b"cfgb",   // v
    b"qesa",   // w
    b"zsdc",   // x
    b"tugh",   // y
    b"asx",    // z
];

fn neighbors(letter: u8) -> &'static [u8] {
    if letter.is_ascii_lowercase() {
        QWERTY_NEIGHBORS[usize::from(letter - b'a')]
    } else {
        &[]
    }
}

/// 将 2 到 `MAX_SYLLABLE_LENGTH` 个小写 ASCII 字母按 MSB-first 5 bit 打包为 `u32`，与 ASCII 字典序严格同构。
fn pack_letters(bytes: &[u8]) -> Option<u32> {
    if !(2..=MAX_SYLLABLE_LENGTH).contains(&bytes.len()) {
        return None;
    }
    let mut packed = 0u32;
    for (i, &byte) in bytes.iter().enumerate() {
        if !byte.is_ascii_lowercase() {
            return None;
        }
        packed |= u32::from(byte - b'a' + 1) << (25 - 5 * i);
    }
    Some(packed)
}

/// 在栈缓冲区上枚举 `syllable` 经单步编辑规则 `correction_type` 产生的所有变体（含重复项），避免中间堆分配（GEN:176-224）。
fn for_each_rule_variant(syllable: &[u8], correction_type: u32, mut visit: impl FnMut(&[u8])) {
    let len = syllable.len();
    debug_assert!(len <= MAX_SYLLABLE_LENGTH);
    let mut buf = [0u8; MAX_SYLLABLE_LENGTH + 1];
    match correction_type {
        autocorrect_type::TRANSPOSITION => {
            if len < 2 {
                return;
            }
            buf[..len].copy_from_slice(syllable);
            for i in 0..len - 1 {
                buf.swap(i, i + 1);
                visit(&buf[..len]);
                buf.swap(i, i + 1);
            }
        }
        autocorrect_type::NEIGHBOR => {
            buf[..len].copy_from_slice(syllable);
            for (i, &letter) in syllable.iter().enumerate() {
                for &neighbor in neighbors(letter) {
                    buf[i] = neighbor;
                    visit(&buf[..len]);
                }
                buf[i] = letter;
            }
        }
        autocorrect_type::DELETION => {
            if len == 0 {
                return;
            }
            for i in 0..len {
                buf[..i].copy_from_slice(&syllable[..i]);
                buf[i..len - 1].copy_from_slice(&syllable[i + 1..]);
                visit(&buf[..len - 1]);
            }
        }
        autocorrect_type::INSERTION => {
            // 真实的误触多键通常是重复相邻字母或碰到了相邻键；无约束插入会额外引入约 6 万条低置信错键。
            for position in 0..=len {
                buf[..position].copy_from_slice(&syllable[..position]);
                buf[position + 1..len + 1].copy_from_slice(&syllable[position..]);
                if position > 0 {
                    let left = syllable[position - 1];
                    buf[position] = left;
                    visit(&buf[..len + 1]);
                    for &neighbor in neighbors(left) {
                        buf[position] = neighbor;
                        visit(&buf[..len + 1]);
                    }
                }
                if position < len {
                    let right = syllable[position];
                    buf[position] = right;
                    visit(&buf[..len + 1]);
                    for &neighbor in neighbors(right) {
                        buf[position] = neighbor;
                        visit(&buf[..len + 1]);
                    }
                }
            }
        }
        other => panic!("not a single autocorrect type bit: {other}"),
    }
}

/// 按参考生成器的产出方式生成单类纠错规则的排序 `(wrong, correct)` 列表（GEN:141-171, 270-285）；仅保留三到六字母且非合法音节的错键。
///
/// 读不出来的两字母串另有一张表，见 `two_letter_table`。
#[cfg(test)]
fn generate_table(correction_type: u32) -> Vec<(String, String)> {
    let mut pairs = BTreeSet::new();
    for &syllable in intact_pinyin_list() {
        if syllable.len() < 2 {
            continue;
        }
        let syllable_bytes = syllable.as_bytes();
        for_each_rule_variant(syllable_bytes, correction_type, |variant| {
            if variant == syllable_bytes
                || !(3..=MAX_SYLLABLE_LENGTH).contains(&variant.len())
                || variant.contains(&b'\'')
            {
                return;
            }
            if let Ok(variant_str) = std::str::from_utf8(variant) {
                if !is_intact(variant_str) {
                    pairs.insert((variant_str.to_owned(), syllable.to_owned()));
                }
            }
        });
    }
    pairs.into_iter().collect()
}

/// `(wrong, correct)` rows of one correction type, in the generator's sorted row order, which is the runtime's final tie-break. `correction_type` must be exactly one of the four `autocorrect_type` bits; anything else is a caller bug and panics.
#[cfg(test)]
pub fn correction_table(correction_type: u32) -> &'static [(String, String)] {
    static TRANSPOSITION: OnceLock<Vec<(String, String)>> = OnceLock::new();
    static NEIGHBOR: OnceLock<Vec<(String, String)>> = OnceLock::new();
    static DELETION: OnceLock<Vec<(String, String)>> = OnceLock::new();
    static INSERTION: OnceLock<Vec<(String, String)>> = OnceLock::new();
    let table = match correction_type {
        autocorrect_type::TRANSPOSITION => &TRANSPOSITION,
        autocorrect_type::NEIGHBOR => &NEIGHBOR,
        autocorrect_type::DELETION => &DELETION,
        autocorrect_type::INSERTION => &INSERTION,
        other => panic!("not a single autocorrect type bit: {other}"),
    };
    table.get_or_init(|| generate_table(correction_type))
}

/// 两个字母的串能否按简拼或音节前缀读出来：整串是某个音节的前缀（`zh`、`ba`），或两个字母各自是音节的开头（`nh` 读作 n'h）。
fn two_letters_readable(letters: &[u8]) -> bool {
    is_prefix_piece(letters) || (is_prefix_piece(&letters[..1]) && is_prefix_piece(&letters[1..]))
}

/// 两字母纠错键（#10124）：两字母音节换一个邻键或调换两个字母，得到的串既不是音节、又按简拼和音节前缀都读不出来时，记一行 `(错键, 音节)`。只覆盖邻键和乱序两类，按行序排好。
///
/// 参考生成器只收三到六个字母的错键，因为两字母串属于简拼（`nh`、`zh`、`wd`），把它们当错键会抢走简拼。但 `wi`、`hi`、`ia` 这类串里有 `i`/`u`/`v` 这种不能开始音节的字母，既不是简拼也不是任何音节的前缀，整段输入因此一个读法都没有：`wiaini` 想打 `woaini`，本地候选是空的。这里只收这种读不出来的串，所以不会和简拼争读法；固定参考表的那四张表和它们的行数不变。
#[cfg(test)]
fn two_letter_table(correction_type: u32) -> &'static [(String, String)] {
    static TRANSPOSITION: OnceLock<Vec<(String, String)>> = OnceLock::new();
    static NEIGHBOR: OnceLock<Vec<(String, String)>> = OnceLock::new();
    let table = match correction_type {
        autocorrect_type::TRANSPOSITION => &TRANSPOSITION,
        autocorrect_type::NEIGHBOR => &NEIGHBOR,
        _ => return &[],
    };
    table.get_or_init(|| {
        let mut pairs = BTreeSet::new();
        for &syllable in intact_pinyin_list() {
            if syllable.len() != 2 {
                continue;
            }
            for_each_rule_variant(syllable.as_bytes(), correction_type, |variant| {
                if variant.len() != 2 || two_letters_readable(variant) {
                    return;
                }
                if let Ok(variant_str) = std::str::from_utf8(variant) {
                    pairs.insert((variant_str.to_owned(), syllable.to_owned()));
                }
            });
        }
        pairs.into_iter().collect()
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct CompactTarget {
    syllable_index: u16,
    /// 该错键映射所属的全部纠错类型位掩码，查询时按启用的子集取最低权重。
    type_bits: u8,
}

impl CompactTarget {
    fn syllable(self) -> &'static str {
        intact_pinyin_list()[usize::from(self.syllable_index)]
    }

    fn type_bits(self) -> u32 {
        u32::from(self.type_bits)
    }
}

/// 扁平 CSR 纠错索引：`keys` 为严格升序的打包错键，`offsets` 切片指向 `targets` 中按权重与表序排好的目标。
struct CompactCorrectionIndex {
    keys: Vec<u32>,
    offsets: Vec<u32>,
    targets: Vec<CompactTarget>,
}

impl CompactCorrectionIndex {
    fn get(&self, piece: &[u8]) -> Option<&[CompactTarget]> {
        let packed = pack_letters(piece)?;
        let idx = self.keys.binary_search(&packed).ok()?;
        let start = self.offsets[idx] as usize;
        let end = self.offsets[idx + 1] as usize;
        Some(&self.targets[start..end])
    }
}

/// The cheapest weight among the enabled types a pair carries, so switching off a cheaper table lets the surviving one set the cost (QU:585-597).
fn min_enabled_correction_weight(enabled_bits: u32) -> i32 {
    [
        (autocorrect_type::TRANSPOSITION, TRANSPOSITION_WEIGHT),
        (autocorrect_type::DELETION, DELETION_WEIGHT),
        (autocorrect_type::INSERTION, INSERTION_WEIGHT),
        (autocorrect_type::NEIGHBOR, NEIGHBOR_WEIGHT),
    ]
    .into_iter()
    .filter(|(bit, _)| enabled_bits & bit != 0)
    .map(|(_, weight)| weight)
    .min()
    .unwrap_or(i32::MAX)
}

/// 判断字节串 `wrong` 是否由 `correct` 重复某个相邻字母得到。
fn is_repeated_insertion_bytes(wrong: &[u8], correct: &[u8]) -> bool {
    if wrong.len() != correct.len() + 1 {
        return false;
    }
    (0..=correct.len()).any(|position| {
        wrong[..position] == correct[..position]
            && wrong[position + 1..] == correct[position..]
            && ((position > 0 && wrong[position] == correct[position - 1])
                || (position < correct.len() && wrong[position] == correct[position]))
    })
}

/// 判断 `wrong` 是否由 `correct` 重复某个相邻字母得到。
#[cfg(test)]
fn is_repeated_insertion(wrong: &str, correct: &str) -> bool {
    is_repeated_insertion_bytes(wrong.as_bytes(), correct.as_bytes())
}

fn correction_weight_bytes(wrong: &[u8], correct: &str, enabled_bits: u32) -> i32 {
    if enabled_bits & autocorrect_type::INSERTION != 0
        && is_repeated_insertion_bytes(wrong, correct.as_bytes())
    {
        REPEATED_INSERTION_WEIGHT
    } else {
        min_enabled_correction_weight(enabled_bits)
    }
}

#[cfg(test)]
fn correction_weight(wrong: &str, correct: &str, enabled_bits: u32) -> i32 {
    correction_weight_bytes(wrong.as_bytes(), correct, enabled_bits)
}

/// 错键到候选目标的紧凑索引（QU:599-637，不依赖 `correction_table` / `two_letter_table` 常驻表）；按权重顺序（乱序、漏键、多键、邻键）合并，重复映射按位或合入 `type_bits`。
fn correction_index() -> &'static CompactCorrectionIndex {
    static INDEX: OnceLock<CompactCorrectionIndex> = OnceLock::new();
    INDEX.get_or_init(|| {
        let syllables = intact_pinyin_list();
        let mut per_type: Vec<(u32, u16)> = Vec::with_capacity(16_384);
        let mut all_rows: Vec<(u32, u8, u16, u8)> = Vec::with_capacity(20_480);

        for (type_rank, type_bit) in [
            autocorrect_type::TRANSPOSITION,
            autocorrect_type::DELETION,
            autocorrect_type::INSERTION,
            autocorrect_type::NEIGHBOR,
        ]
        .into_iter()
        .enumerate()
        {
            per_type.clear();
            let include_two_letter = matches!(
                type_bit,
                autocorrect_type::TRANSPOSITION | autocorrect_type::NEIGHBOR
            );
            for (syllable_index, &syllable) in syllables.iter().enumerate() {
                if syllable.len() < 2 {
                    continue;
                }
                let syllable_bytes = syllable.as_bytes();
                let syllable_idx =
                    u16::try_from(syllable_index).expect("音节表条目数不超过 u16::MAX");
                let collect_two = include_two_letter && syllable.len() == 2;
                for_each_rule_variant(syllable_bytes, type_bit, |variant| {
                    if (3..=MAX_SYLLABLE_LENGTH).contains(&variant.len()) {
                        if variant != syllable_bytes && intact_piece(variant).is_none() {
                            if let Some(packed) = pack_letters(variant) {
                                per_type.push((packed, syllable_idx));
                            }
                        }
                    } else if collect_two && variant.len() == 2 && !two_letters_readable(variant) {
                        if let Some(packed) = pack_letters(variant) {
                            per_type.push((packed, syllable_idx));
                        }
                    }
                });
            }
            per_type.sort_unstable();
            per_type.dedup();
            let rank = u8::try_from(type_rank).expect("纠错规则数量固定为 4");
            let bit = u8::try_from(type_bit).expect("纠错位掩码不超过 u8::MAX");
            for &(packed, syllable_idx) in &per_type {
                all_rows.push((packed, rank, syllable_idx, bit));
            }
        }
        drop(per_type);

        // 按 `(packed, type_rank, syllable_idx)` 排序，既使 `keys` 严格有序，又保证单键目标顺序与四张表按权重顺序依次并入完全一致。
        all_rows
            .sort_unstable_by_key(|&(packed, rank, syllable_idx, _)| (packed, rank, syllable_idx));

        let mut keys = Vec::with_capacity(16_384);
        let mut offsets = Vec::with_capacity(16_385);
        let mut targets: Vec<CompactTarget> = Vec::with_capacity(all_rows.len());

        let mut cursor = 0;
        while cursor < all_rows.len() {
            let key = all_rows[cursor].0;
            let group_start = targets.len();
            keys.push(key);
            offsets.push(u32::try_from(group_start).expect("纠错目标数不超过 u32::MAX"));
            while cursor < all_rows.len() && all_rows[cursor].0 == key {
                let (_, _, syllable_index, type_bit) = all_rows[cursor];
                match targets[group_start..]
                    .iter_mut()
                    .find(|target| target.syllable_index == syllable_index)
                {
                    Some(existing) => existing.type_bits |= type_bit,
                    None => targets.push(CompactTarget {
                        syllable_index,
                        type_bits: type_bit,
                    }),
                }
                cursor += 1;
            }
        }
        offsets.push(u32::try_from(targets.len()).expect("纠错目标数不超过 u32::MAX"));
        drop(all_rows);

        keys.shrink_to_fit();
        offsets.shrink_to_fit();
        targets.shrink_to_fit();
        CompactCorrectionIndex {
            keys,
            offsets,
            targets,
        }
    })
}

const NO_PREDECESSOR: usize = usize::MAX;
const SMALL_FINALIZE_BEAM: usize = 36;

/// One propagated cut hypothesis, ranked by (edge_count, weight, arrival): fewest corrections, then summed correction weight, then generation order (positions ascending, pieces longest first, table order).
#[derive(Debug, Clone, Copy)]
struct Hypothesis {
    edge_count: usize,
    /// Index into the predecessor position's finalised list, which never changes once its out-edges are relaxed.
    prev_index: usize,
    arrival: usize,
    weight: i32,
    /// Typed letters the edge consumed: one fewer than the syllable for a deletion, one more for an insertion.
    raw_length: usize,
    syllable: &'static str,
    corrected: bool,
    /// Interned id of the syllable sequence so far; equal ids mean equal sequences. The C++ used a rolling hash.
    sequence: usize,
}

struct Search {
    best: Vec<Vec<Hypothesis>>,
    arrival: usize,
    /// `(parent sequence, syllable) -> sequence`; the seed's empty sequence is 0.
    sequences: HashMap<(usize, &'static str), usize>,
    k: usize,
}

impl Search {
    fn new(length: usize, k: usize) -> Self {
        Self {
            best: (0..=length).map(|_| Vec::new()).collect(),
            arrival: 0,
            sequences: HashMap::new(),
            k,
        }
    }

    fn finalize(&mut self, position: usize) {
        let list = &mut self.best[position];
        if list.len() < 2 {
            return;
        }
        let rank = |hypothesis: &Hypothesis| {
            (hypothesis.edge_count, hypothesis.weight, hypothesis.arrival)
        };
        if self.k == 1 {
            // 只取首选时直接扫描最低成本，省去排序和去重。
            list[0] = *list
                .iter()
                .min_by_key(|hypothesis| rank(hypothesis))
                .unwrap();
            list.truncate(1);
            return;
        }
        // arrival 全局唯一，完整排序键没有平局；原地排序保持原有排名且不分配。
        list.sort_unstable_by_key(rank);
        // 去重状态只保留最终需要的结果，常用 k=9 即使入束很大也无需哈希表。
        let mut seen = (list.len().min(self.k) > SMALL_FINALIZE_BEAM)
            .then(|| HashSet::with_capacity(list.len().min(self.k)));
        let mut write = 0;
        for read in 0..list.len() {
            let sequence = list[read].sequence;
            let duplicate = match &mut seen {
                Some(seen) => !seen.insert(sequence),
                None => list[..write]
                    .iter()
                    .any(|hypothesis| hypothesis.sequence == sequence),
            };
            if duplicate {
                continue;
            }
            if write != read {
                list.swap(write, read);
            }
            write += 1;
            if write == self.k {
                break;
            }
        }
        list.truncate(write);
    }

    /// 整条读法用到了两字母纠错键，却没有一个照原样打对的音节时为真。两个字母本身的证据太少：单独的 `hi`、`wi` 和 `wifi` 这类整串都要改的输入多半是英文或别的意思，只有旁边有打对的音节（`wiaini` 的 `ai`、`ni`）才说明这一段是拼音打错了。只在到达末尾时沿前驱链查一次，前面各位置的列表定稿后不再变化。
    fn short_keys_unsupported(
        &self,
        start: usize,
        parent_index: usize,
        raw_length: usize,
        corrected: bool,
    ) -> bool {
        let mut short_key = corrected && raw_length == 2;
        let mut literal = !corrected;
        let mut position = start;
        let mut current = self.best[position][parent_index];
        while current.prev_index != NO_PREDECESSOR {
            short_key |= current.corrected && current.raw_length == 2;
            literal |= !current.corrected;
            position -= current.raw_length;
            current = self.best[position][current.prev_index];
        }
        short_key && !literal
    }

    fn extend(
        &mut self,
        length: usize,
        start: usize,
        raw_length: usize,
        syllable: &'static str,
        corrected: bool,
        edge_weight: i32,
    ) {
        let end = start + raw_length;
        for parent_index in 0..self.best[start].len() {
            let parent = self.best[start][parent_index];
            let edge_count = parent.edge_count + usize::from(corrected);
            if edge_count > MAX_AUTOCORRECT_EDGES {
                continue;
            }
            // A legal-only reading of the whole input is the caller's plain segmentation; dropping it on arrival also keeps k = 1 consistent with larger k.
            if end == length && edge_count == 0 {
                continue;
            }
            if end == length
                && self.short_keys_unsupported(start, parent_index, raw_length, corrected)
            {
                continue;
            }
            if self.sequences.is_empty() {
                self.sequences.reserve(length.saturating_mul(self.k));
            }
            let next_sequence = self.sequences.len() + 1;
            let sequence = *self
                .sequences
                .entry((parent.sequence, syllable))
                .or_insert(next_sequence);
            let arrival = self.arrival;
            self.arrival += 1;
            if self.best[end].capacity() == 0 {
                self.best[end].reserve_exact(self.k);
            }
            self.best[end].push(Hypothesis {
                edge_count,
                prev_index: parent_index,
                arrival,
                weight: parent.weight + edge_weight,
                raw_length,
                syllable,
                corrected,
                sequence,
            });
        }
    }
}

/// The k best cuts that contain at least one and at most three corrections, sorted by (edges, weight, arrival) and deduplicated by syllable sequence (QU:683-848). Empty for `k == 0`, no types, empty input, more than 64 letters, or any `'`.
pub fn autocorrect_cut_kbest(
    pinyin: &str,
    autocorrect_types: u32,
    k: usize,
) -> Vec<AutocorrectCut> {
    if k == 0
        || autocorrect_types == 0
        || pinyin.is_empty()
        || pinyin.len() > MAX_AUTOCORRECT_INPUT_LENGTH
        || pinyin.contains('\'')
    {
        return Vec::new();
    }
    let index = correction_index();
    let bytes = pinyin.as_bytes();
    let length = bytes.len();
    let mut search = Search::new(length, k);
    search.best[0].push(Hypothesis {
        edge_count: 0,
        prev_index: NO_PREDECESSOR,
        arrival: 0,
        weight: 0,
        raw_length: 0,
        syllable: "",
        corrected: false,
        sequence: 0,
    });
    // Every edge consumes at least one letter, so one left-to-right sweep finalises each position before relaxing its out-edges.
    for start in 0..length {
        search.finalize(start);
        if search.best[start].is_empty() {
            continue;
        }
        for raw_length in (1..=(length - start).min(MAX_SYLLABLE_LENGTH)).rev() {
            let piece = &bytes[start..start + raw_length];
            // 合法音节片段不作为纠错键处理。
            if let Some(syllable) = intact_piece(piece) {
                search.extend(length, start, raw_length, syllable, false, 0);
                continue;
            }
            // 两字母错键落在输入末尾时，第二个字母若能开始音节（`hauz` 的 `uz`），它更像下一个音节的简拼开头，交给「纠错头 + 简拼尾」去读（hua'z），不读成 ha'zu。
            if raw_length == 2 && start + 2 == length && is_prefix_piece(&piece[1..]) {
                continue;
            }
            let Some(targets) = index.get(piece) else {
                continue;
            };
            for target in targets {
                let enabled_bits = autocorrect_types & target.type_bits();
                if enabled_bits == 0 {
                    continue;
                }
                let syllable = target.syllable();
                search.extend(
                    length,
                    start,
                    raw_length,
                    syllable,
                    true,
                    correction_weight_bytes(piece, syllable, enabled_bits),
                );
            }
        }
    }
    search.finalize(length);

    search.best[length]
        .iter()
        .map(|hypothesis| {
            let mut segments = Vec::with_capacity(length);
            let mut position = length;
            let mut current = *hypothesis;
            while current.prev_index != NO_PREDECESSOR {
                let start = position - current.raw_length;
                segments.push(AutocorrectCutSegment {
                    syllable: current.syllable.to_owned(),
                    raw_text: pinyin[start..position].to_owned(),
                    start,
                    corrected: current.corrected,
                });
                position = start;
                current = search.best[position][current.prev_index];
            }
            segments.reverse();
            AutocorrectCut {
                segments,
                edge_count: hypothesis.edge_count,
                weight: hypothesis.weight,
            }
        })
        .collect()
}

/// The best cut, or `None` (QU:850-856).
pub fn autocorrect_cut_detail(pinyin: &str, autocorrect_types: u32) -> Option<AutocorrectCut> {
    autocorrect_cut_kbest(pinyin, autocorrect_types, 1)
        .into_iter()
        .next()
}

/// Greedy intact syllables then at most one trailing consonant (QU:187-243): `zheg` is protected from correction, `gau` stays eligible for `gua`.
pub fn looks_like_syllable_with_jianpin_tail(pinyin: &str) -> bool {
    // Manual delimiters mark boundaries the user chose and never reach correction.
    if pinyin.is_empty() || pinyin.contains('\'') {
        return false;
    }
    let bytes = pinyin.as_bytes();
    let mut position = 0;
    while position < bytes.len() {
        let longest = MAX_SYLLABLE_LENGTH.min(bytes.len() - position);
        let Some(matched) = (1..=longest)
            .rev()
            .find(|&length| intact_piece(&bytes[position..position + length]).is_some())
        else {
            break;
        };
        position += matched;
    }
    // 全辅音串一个音节也匹配不上，这里有意让它保持可纠错：它可能是 `bqng`（bang）这种按偏了韵母的误触，也可能是 `qjn`、`zhr` 这种多字母简拼（含 zh/ch/sh 简拼单位）。两种读法都留着，先后由词典定：字面简拼读满全部按键的多字词条排在纠错读法前面，见 `quanpin::series::lead_literal_abbreviation_phrases`。
    if position == 0 || bytes.len() - position > 1 {
        // 贪心最长匹配在 `ren'gong` 这类边界上会误切出 `reng` 而卡住；回退到精确完整拼音切分，保护完整拼音后跟单个声母或 `zh`/`ch`/`sh` 声母前缀的正常输入。
        if super::segment::is_complete_pinyin_input(pinyin) {
            return true;
        }
        if bytes.len() >= 2
            && !matches!(
                bytes[bytes.len() - 1],
                b'a' | b'e' | b'i' | b'o' | b'u' | b'v'
            )
            && super::segment::is_complete_pinyin_input(&pinyin[..pinyin.len() - 1])
        {
            return true;
        }
        if bytes.len() >= 3
            && matches!(&bytes[bytes.len() - 2..], b"zh" | b"ch" | b"sh")
            && super::segment::is_complete_pinyin_input(&pinyin[..pinyin.len() - 2])
        {
            return true;
        }
        return false;
    }
    if position == bytes.len() {
        return true;
    }
    // One trailing letter is jianpin intent only as an initial (`zhe` + `g`); a lone vowel after a syllable (`ga` + `u`) is far likelier a transposition of `gua`.
    !matches!(bytes[position], b'a' | b'e' | b'i' | b'o' | b'u' | b'v')
}

/// The per-input key autocorrect suppression is recorded under: the helpcode-stripped raw input, lowercased, without `'` (TP:180-189).
pub fn autocorrect_suppression_key(raw_input: &str, raw_input_with_cases: &str) -> String {
    strip_active_helpcodes(raw_input, raw_input_with_cases)
        .chars()
        .filter(|&character| character != '\'')
        .map(|character| character.to_ascii_lowercase())
        .collect()
}



#[cfg(test)]
#[path = "autocorrect/finalize_tests.rs"]
mod finalize_tests;
