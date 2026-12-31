//! 双拼的纠错整句边。双拼每个音节两键，按错一个键多半仍是合法编码（小鹤 `hc` 是 hao，`hv` 是 hui），全拼那张按非法拼写生成的纠错表用不上，只能像全拼的纠错整句那样，让语言模型在合法音节之间比较。变体按当前方案的两键编码生成：一个键换成 QWERTY 邻键，或两键对调，再用同一方案解码成音节；之后的弱位置优先、跨度、预算、查词和罚分都走 `quanpin::typo_edges` 的同一套。
//!
//! 触屏宿主送来了触点时（`collect_priced_shuangpin_typo_edges`），每个变体按落点计价（`touch::KeyGeometry::penalty`）：平面表原有的邻键永不丢弃，只按罚分排先后；平面表里没有的键（真实布局下的斜邻键、`;`）罚分不超过 `P_CUT` 时也加进来；对调和没有触点的位置照旧付 20。用户接受过的那对两键码（`LearnedTypos`）再按接受次数打折，这只发生在触点路径上，平面表照旧不打折。

use std::collections::HashMap;
use std::sync::{Mutex, PoisonError};

use super::utils::cvt_single_sp_to_pinyin;
use super::ShuangpinProfile;
use crate::cache::FifoCache;
use crate::dictionary::pinyin::PinyinDatabase;
use crate::dictionary::DictRow;
use crate::lattice::{SentencePath, TypoEdge};
use crate::pinyin::syllables::normalized_syllable;
use crate::pinyin::typos::{
    discounted, keys_adjacent, SyllableTypo, SyllableTypoKind, NEIGHBOR_COST, TRANSPOSITION_COST,
};
use crate::quanpin::typo_edges::{
    collect_priced_span_typo_edges, collect_span_typo_edges, PricedTypo,
};
use crate::touch::{KeyGeometry, KeyTouch, TouchTuning};
use crate::types::{autocorrect_type, ShuangpinProfileKind};
use crate::user_dictionary::typo_profile::PersonalTypoProfile;

/// 双拼会生成的纠错类型。漏键和多键会让后面每一对键都错位，不在这里处理。
pub const SHUANGPIN_TYPO_TYPES: u32 = autocorrect_type::TRANSPOSITION | autocorrect_type::NEIGHBOR;

/// 编码表里出现的键：26 个字母，加上微软双拼的 `;`。
const CODE_KEYS: &[u8] = b"abcdefghijklmnopqrstuvwxyz;";

/// `codes[i]` 是 `segments[i]` 的两键编码。全拼的纠错档案是按全拼字母误触统计的，套到双拼的键位上没有意义；双拼按两键码学到的次数（`LearnedTypos`）只给触点路径打折，桌面没有触点，所以这里不打折，罚分就是基础价。
pub fn collect_shuangpin_typo_edges(
    database: &PinyinDatabase,
    span_cache: &mut FifoCache<String, Vec<DictRow>>,
    profile: &'static ShuangpinProfile,
    codes: &[&str],
    segments: &[String],
    literal_best: &SentencePath,
    autocorrect_types: u32,
) -> Vec<TypoEdge> {
    debug_assert_eq!(codes.len(), segments.len());
    let table = &profile_tables(profile).typos;
    collect_span_typo_edges(
        database,
        span_cache,
        segments,
        literal_best,
        autocorrect_types & SHUANGPIN_TYPO_TYPES,
        |position| table_typos(table, codes[position]),
        |_, _| 0,
    )
}

/// 用户在当前方案下接受过的双拼纠错次数，按两键码对查（`PersonalTypoProfile::shuangpin_counts`）。自定义方案、档案里一条双拼记录都没有时为空，计价不查也不打折。
#[derive(Clone, Copy, Default)]
pub struct LearnedTypos<'a> {
    source: Option<(&'a PersonalTypoProfile, ShuangpinProfileKind)>,
}

impl<'a> LearnedTypos<'a> {
    pub fn new(profile: &'a PersonalTypoProfile, kind: ShuangpinProfileKind) -> Self {
        let learnable = kind != ShuangpinProfileKind::Custom && profile.has_shuangpin_counts();
        Self {
            source: learnable.then_some((profile, kind)),
        }
    }

    fn accepted(&self, typed: [u8; 2], intended: [u8; 2]) -> i32 {
        self.source.map_or(0, |(profile, kind)| {
            profile.shuangpin_counts(kind, typed, intended).accepted
        })
    }
}

/// 一对两键码被接受过 `accepted` 次时罚分减去多少：与全拼按接受次数给邻键打的折相同，`NEIGHBOR_COST − discounted(NEIGHBOR_COST, n)`，接受 1 次约 2.8、3 次约 5.5，最多 12。
pub fn learned_discount(accepted: i32) -> f64 {
    NEIGHBOR_COST - discounted(NEIGHBOR_COST, accepted)
}

/// 打过折的罚分，不低于 `P_MIN`（本来就低于它的不往上抬）。没接受过时原样返回。
fn discounted_penalty(penalty: f64, accepted: i32, tuning: &TouchTuning) -> f64 {
    if accepted <= 0 {
        return penalty;
    }
    (penalty - learned_discount(accepted)).max(tuning.min_penalty.min(penalty))
}

/// 带触点时每个两键码按落点计过价的变体，`[i]` 对应 `codes[i]`。`touches` 与这段输入逐字节对齐：第 i 个两键码 `codes[i]` 是第 2i、2i+1 个按键。纠错边的规划（[`collect_priced_shuangpin_typo_edges`]）和落点支持的判断（[`touch_supports_correction`]）共用这一份，不重复计价。
pub(crate) fn priced_shuangpin_variants(
    profile: &'static ShuangpinProfile,
    codes: &[&str],
    touches: &[Option<KeyTouch>],
    geometry: &KeyGeometry,
    tuning: &TouchTuning,
    learned: LearnedTypos<'_>,
    autocorrect_types: u32,
) -> Vec<Vec<PricedTypo<'static>>> {
    debug_assert_eq!(touches.len(), codes.len() * 2);
    let decoded = &profile_tables(profile).decoded;
    let types = autocorrect_types & SHUANGPIN_TYPO_TYPES;
    codes
        .iter()
        .enumerate()
        .map(|(position, code)| {
            let touched = [touches[2 * position], touches[2 * position + 1]];
            priced_variants(
                decoded,
                code.as_bytes(),
                touched,
                geometry,
                tuning,
                learned,
                types,
            )
        })
        .collect()
}

/// 带触点时的纠错边。`variants` 是 [`priced_shuangpin_variants`] 给出的每个位置的变体，交给按罚分全局排序的规划（`collect_priced_span_typo_edges`）。
pub(crate) fn collect_priced_shuangpin_typo_edges(
    database: &PinyinDatabase,
    span_cache: &mut FifoCache<String, Vec<DictRow>>,
    variants: &[Vec<PricedTypo<'static>>],
    segments: &[String],
    literal_best: &SentencePath,
) -> Vec<TypoEdge> {
    debug_assert_eq!(variants.len(), segments.len());
    collect_priced_span_typo_edges(database, span_cache, segments, literal_best, |position| {
        variants[position].as_slice()
    })
}

/// 纠错整句改动过的每个音节，在这一键的落点下改过去的价都不超过 `TouchTuning::show_penalty`：落点本身支持这次改正。`variants` 是规划纠错边时算好的那一份（[`priced_shuangpin_variants`]）。`corrected_key` 是纠错整句的读音（逐音节以 `'` 相连），音节数与 `segments` 不同、或某个改动不在这个两键码的变体里时为假。
pub(crate) fn touch_supports_correction(
    variants: &[Vec<PricedTypo<'static>>],
    tuning: &TouchTuning,
    segments: &[String],
    corrected_key: &str,
) -> bool {
    let corrected: Vec<&str> = corrected_key.split('\'').collect();
    if corrected.len() != segments.len() || variants.len() != segments.len() {
        return false;
    }
    corrected
        .iter()
        .zip(segments)
        .zip(variants)
        .all(|((corrected, literal), variants)| {
            let corrected = normalized_syllable(corrected);
            if corrected == normalized_syllable(literal) {
                return true;
            }
            variants.iter().any(|variant| {
                variant.syllable == corrected && variant.penalty <= tuning.show_penalty
            })
        })
}

/// 首选规则 (c)：纠错整句改动过的每个音节，在这一键的落点下改过去的价都不超过 `TouchTuning::lead_penalty`，也就是触点本身支持这次改正。按不打学习折扣的原价算：接受过的改法分数更高、更容易留在座位上，但按在键心的字母（改到邻键的原价接近 B + s）永远不会被首选改掉。`codes[i]` 是第 i 个音节的两键码，`touches` 与它们逐字节对齐（第 2i、2i+1 个按键）；对调和没有触点的位置照平面表付 20。`corrected_key` 是纠错整句的读音（逐音节以 `'` 相连），音节数对不上、或某个改动不在这个两键码的变体里时为假。
pub(crate) fn touch_leads_correction(
    profile: &'static ShuangpinProfile,
    codes: &[&str],
    touches: &[Option<KeyTouch>],
    geometry: &KeyGeometry,
    tuning: &TouchTuning,
    corrected_key: &str,
    autocorrect_types: u32,
) -> bool {
    let corrected: Vec<&str> = corrected_key.split('\'').collect();
    if corrected.len() != codes.len() || touches.len() != codes.len() * 2 {
        return false;
    }
    let decoded = &profile_tables(profile).decoded;
    let types = autocorrect_types & SHUANGPIN_TYPO_TYPES;
    corrected
        .iter()
        .zip(codes)
        .enumerate()
        .all(|(position, (corrected, code))| {
            let &[first, second] = code.as_bytes() else {
                return false;
            };
            let Some(literal) = decoded_syllable(decoded, [first, second]) else {
                return false;
            };
            let corrected = normalized_syllable(corrected);
            if corrected == literal {
                return true;
            }
            let touched = [touches[2 * position], touches[2 * position + 1]];
            priced_code_variants(
                decoded,
                [first, second],
                touched,
                geometry,
                tuning,
                LearnedTypos::default(),
                types,
            )
            .iter()
            .any(|variant| variant.syllable == corrected && variant.penalty <= tuning.lead_penalty)
        })
}

/// 一条纠错在某个音节上的改动：第 `position` 个两键码 `typed` 被改成了 `intended`，解出 `syllable`。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CorrectionPair {
    pub position: usize,
    pub typed: [u8; 2],
    pub intended: [u8; 2],
    pub syllable: &'static str,
}

/// 用户接受或拒绝一条触点纠错时要记的键码对。`typed` 是这条纠错回答的按键（不含 `'`，每个音节两键），`touches` 与它逐字节对齐，`corrected_key` 是纠错的读音（逐音节以 `'` 相连）。每个改动过的音节取本次变体集里解码到纠正后音节、罚分最低的那个两键码，不从音节反推：零声母的一个音节在同一方案里可能有几个码。读音和按键对不上，或某个改动不在这个两键码的变体里（例如模糊音的替代拼写），整条不记，返回 `None`。
#[allow(clippy::too_many_arguments)]
pub fn touch_correction_pairs(
    profile: &'static ShuangpinProfile,
    typed: &str,
    touches: &[Option<KeyTouch>],
    geometry: &KeyGeometry,
    tuning: &TouchTuning,
    learned: LearnedTypos<'_>,
    corrected_key: &str,
    autocorrect_types: u32,
) -> Option<Vec<CorrectionPair>> {
    let corrected: Vec<&str> = corrected_key.split('\'').collect();
    if typed.len() != corrected.len() * 2 || touches.len() != typed.len() {
        return None;
    }
    let decoded = &profile_tables(profile).decoded;
    let types = autocorrect_types & SHUANGPIN_TYPO_TYPES;
    let mut pairs = Vec::new();
    for (position, (code, corrected)) in typed.as_bytes().chunks_exact(2).zip(corrected).enumerate()
    {
        let code = [code[0], code[1]];
        let literal = decoded_syllable(decoded, code);
        let corrected = normalized_syllable(corrected);
        if Some(corrected.as_str()) == literal {
            continue;
        }
        let touched = [touches[2 * position], touches[2 * position + 1]];
        let best = priced_code_variants(decoded, code, touched, geometry, tuning, learned, types)
            .into_iter()
            .filter(|variant| variant.syllable == corrected)
            .min_by(|left, right| left.penalty.total_cmp(&right.penalty))?;
        pairs.push(CorrectionPair {
            position,
            typed: code,
            intended: best.code,
            syllable: best.syllable,
        });
    }
    Some(pairs)
}

/// 一个两键码按触点计价的变体，罚分低的在前，同一个音节只留最低的那个价。
fn priced_variants(
    decoded: &'static DecodeTable,
    code: &[u8],
    touches: [Option<KeyTouch>; 2],
    geometry: &KeyGeometry,
    tuning: &TouchTuning,
    learned: LearnedTypos<'_>,
    types: u32,
) -> Vec<PricedTypo<'static>> {
    let [first, second] = *code else {
        return Vec::new();
    };
    let mut variants: Vec<PricedTypo<'static>> = Vec::new();
    for variant in priced_code_variants(
        decoded,
        [first, second],
        touches,
        geometry,
        tuning,
        learned,
        types,
    ) {
        if let Some(existing) = variants
            .iter_mut()
            .find(|existing| existing.syllable == variant.syllable)
        {
            existing.penalty = existing.penalty.min(variant.penalty);
            continue;
        }
        variants.push(PricedTypo {
            syllable: variant.syllable,
            penalty: variant.penalty,
        });
    }
    variants.sort_by(|left, right| left.penalty.total_cmp(&right.penalty));
    variants
}

/// 一个变体两键码、它解出的音节和它的价。
struct PricedCode {
    code: [u8; 2],
    syllable: &'static str,
    penalty: f64,
}

/// 一个两键码的每一种改法（对调在前，再按位置、按 `CODE_KEYS` 的次序换键），按触点计价、按学到的次数打折；解不出音节或与输入的音节相同的不算。同一个音节可能出现几次，由调用方取最低价。
fn priced_code_variants(
    decoded: &'static DecodeTable,
    code: [u8; 2],
    touches: [Option<KeyTouch>; 2],
    geometry: &KeyGeometry,
    tuning: &TouchTuning,
    learned: LearnedTypos<'_>,
    types: u32,
) -> Vec<PricedCode> {
    let [first, second] = code;
    let typed = decoded_syllable(decoded, code);
    let mut variants = Vec::new();
    let mut push = |substituted: [u8; 2], penalty: f64| {
        if let Some(syllable) = decoded_syllable(decoded, substituted).filter(|s| Some(*s) != typed)
        {
            variants.push(PricedCode {
                code: substituted,
                syllable,
                penalty,
            });
        }
    };
    if types & autocorrect_type::TRANSPOSITION != 0 && first != second {
        let swapped = [second, first];
        push(
            swapped,
            discounted_penalty(TRANSPOSITION_COST, learned.accepted(code, swapped), tuning),
        );
    }
    if types & autocorrect_type::NEIGHBOR != 0 {
        for (index, touch) in touches.into_iter().enumerate() {
            let pressed = code[index];
            for &key in CODE_KEYS {
                if key == pressed {
                    continue;
                }
                let mut substituted = code;
                substituted[index] = key;
                let flat = keys_adjacent(key, pressed);
                // 学到的折扣先打，再和 P_CUT 比：接受过的斜邻键也能进来。
                let learned_penalty = |penalty: f64| {
                    discounted_penalty(penalty, learned.accepted(code, substituted), tuning)
                };
                let penalty = match touch
                    .map(|touch| (touch, geometry.penalty(pressed, touch, key, tuning)))
                {
                    // 平面表的邻键永不丢弃，只按落点排先后；分离键盘上分在两半的那几对不算邻键。
                    Some((touch, Some(penalty))) if flat => {
                        if !geometry.adjacent(pressed, touch, key) {
                            continue;
                        }
                        learned_penalty(penalty)
                    }
                    // 平面表里没有的键，落点足够近才加。
                    Some((_, Some(penalty))) => {
                        let penalty = learned_penalty(penalty);
                        if penalty > tuning.cut {
                            continue;
                        }
                        penalty
                    }
                    // 这一键没有触点，或这个键不在几何里：照平面表。
                    _ if flat => learned_penalty(NEIGHBOR_COST),
                    _ => continue,
                };
                push(substituted, penalty);
            }
        }
    }
    variants
}

/// 方案下每个两键码解成的音节（词库拼写），按 `CODE_KEYS` 的下标排成 27×27 的表；解不出时为 `None`。
type DecodeTable = Vec<Option<String>>;

fn code_index(key: u8) -> Option<usize> {
    CODE_KEYS.iter().position(|&candidate| candidate == key)
}

fn decoded_syllable(table: &'static DecodeTable, [first, second]: [u8; 2]) -> Option<&'static str> {
    let index = code_index(first)? * CODE_KEYS.len() + code_index(second)?;
    table[index].as_deref()
}

type TypoTable = HashMap<String, Vec<SyllableTypo>>;

/// 一个两键编码在方案下可能想打的音节，便宜的类型在前；不是合法编码时为空。
fn table_typos(table: &'static TypoTable, code: &str) -> &'static [SyllableTypo] {
    table.get(code).map_or(&[], Vec::as_slice)
}

/// 一个方案的两张表：平面变体表（没有触点时用）和两键码解码表（按触点计价时用）。
struct ProfileTables {
    typos: TypoTable,
    decoded: DecodeTable,
}

/// 方案的变体表和解码表，第一次用到时整表算好，同一个条目、同一把锁。按方案的地址区分而不是按 `kind`：自定义方案的 `kind` 都是 `Custom`，键位却各不相同；`custom::custom_profile` 让同一张表总是同一个地址、换了键位就是另一个地址，所以每张表只算一次，改了键位也不会拿到旧键位算出的变体。表和自定义方案一样留到进程结束，数量不超过进程里实际用来打字的方案数。
fn profile_tables(profile: &'static ShuangpinProfile) -> &'static ProfileTables {
    static TABLES: Mutex<Vec<(&'static ShuangpinProfile, &'static ProfileTables)>> =
        Mutex::new(Vec::new());
    let mut tables = TABLES.lock().unwrap_or_else(PoisonError::into_inner);
    if let Some(&(_, entry)) = tables
        .iter()
        .find(|(known, _)| std::ptr::eq(*known, profile))
    {
        return entry;
    }
    let mut typos = HashMap::new();
    let mut decoded = Vec::with_capacity(CODE_KEYS.len() * CODE_KEYS.len());
    for &first in CODE_KEYS {
        for &second in CODE_KEYS {
            let code = [first, second];
            let code_typos = compute_code_typos(profile, &code);
            if !code_typos.is_empty() {
                typos.insert(String::from_utf8_lossy(&code).into_owned(), code_typos);
            }
            decoded.push(decode(profile, &code));
        }
    }
    let entry: &'static ProfileTables = Box::leak(Box::new(ProfileTables { typos, decoded }));
    tables.push((profile, entry));
    entry
}

fn compute_code_typos(profile: &ShuangpinProfile, code: &[u8; 2]) -> Vec<SyllableTypo> {
    let Some(typed) = decode(profile, code) else {
        return Vec::new();
    };
    let mut variants = Vec::new();
    if code[0] != code[1] {
        add_variant(
            &mut variants,
            profile,
            &typed,
            [code[1], code[0]],
            SyllableTypoKind::Transposition,
        );
    }
    for index in 0..2 {
        for key in b'a'..=b'z' {
            if !keys_adjacent(key, code[index]) {
                continue;
            }
            let mut substituted = *code;
            substituted[index] = key;
            add_variant(
                &mut variants,
                profile,
                &typed,
                substituted,
                SyllableTypoKind::Neighbor,
            );
        }
    }
    variants.sort_by_key(|variant| variant.kind);
    variants
}

/// 词库键用的规范拼写（`lve`、`ju`），解不出合法音节时为 `None`。
fn decode(profile: &ShuangpinProfile, code: &[u8; 2]) -> Option<String> {
    let code = std::str::from_utf8(code).ok()?;
    let syllable = cvt_single_sp_to_pinyin(code, profile);
    (!syllable.is_empty()).then(|| normalized_syllable(&syllable))
}

/// 同一个音节由两种改动得到时只留便宜的那种。
fn add_variant(
    variants: &mut Vec<SyllableTypo>,
    profile: &ShuangpinProfile,
    typed: &str,
    candidate: [u8; 2],
    kind: SyllableTypoKind,
) {
    let Some(intended) = decode(profile, &candidate) else {
        return;
    };
    if intended == typed {
        return;
    }
    if let Some(existing) = variants
        .iter_mut()
        .find(|variant| variant.syllable == intended)
    {
        existing.kind = existing.kind.min(kind);
        return;
    }
    variants.push(SyllableTypo {
        syllable: intended,
        kind,
    });
}


