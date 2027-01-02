//! 统一纠错解码器：直接在 `.qj` 词典键的排序索引上做带权编辑距离搜索，
//! 用「词典对数权重 − λ × 编辑代价」一次选出纠错词，不再枚举有限变体或依赖高频词表。
//!
//! 搜索空间是 `.qj` 的 34 万条规范拼音键；通过归一化键（去空格）的排序数组做
//! 隐式 Trie 前缀区间收窄，只展开与输入编辑距离 ≤ 1.8 的路径。

use std::cmp::Ordering;
use std::collections::{BinaryHeap, HashMap};
use std::sync::OnceLock;

use msime_engine::dictionary::qj_index::QjIndex;

pub const MIN_LETTERS: usize = 4;
pub const MAX_LETTERS: usize = 24;

pub const RULE_TRANSPOSITION: u32 = msime_engine::autocorrect_type::TRANSPOSITION;
pub const RULE_NEIGHBOR: u32 = msime_engine::autocorrect_type::NEIGHBOR;
/// 宿主 `RULE_DELETION`：从用户输入里删掉一个多打的字母（修复多打），对应引擎 `INSERTION`。
pub const RULE_DELETION: u32 = msime_engine::autocorrect_type::INSERTION;
/// 宿主 `RULE_INSERTION`：给用户输入补一个漏打的字母，对应引擎 `DELETION`。
pub const RULE_INSERTION: u32 = msime_engine::autocorrect_type::DELETION;
pub const RULE_FUZZY: u32 = 1 << 4;
pub const RULE_ALL: u32 =
    RULE_TRANSPOSITION | RULE_NEIGHBOR | RULE_DELETION | RULE_INSERTION | RULE_FUZZY;

pub fn rules_from_engine_mask(engine_mask: u32) -> u32 {
    use msime_engine::autocorrect_type as engine;
    let mut rules = 0u32;
    if engine_mask & engine::TRANSPOSITION != 0 { rules |= RULE_TRANSPOSITION; }
    if engine_mask & engine::NEIGHBOR != 0 { rules |= RULE_NEIGHBOR; }
    if engine_mask & engine::INSERTION != 0 { rules |= RULE_DELETION; }
    if engine_mask & engine::DELETION != 0 { rules |= RULE_INSERTION; }
    rules
}

/// 与旧加权编辑代价保持同一量纲（1.0 为一次普通替换）。
const COST_SUB: u32 = 1000;
const COST_NEIGHBOR: u32 = 450;
const COST_TRANSPOSE: u32 = 400;
const COST_DELETE: u32 = 600;
const COST_INSERT: u32 = 700;
const COST_FUZZY: u32 = 250;
const MAX_COST: u32 = 1800;
const MAX_OPS: u8 = 2;
/// 词典权重是对数域（ln freq × 1000）：每 1.0 编辑代价折算 2500 权重单位。
const EDIT_PENALTY_PER_COST: i64 = 2500;
/// 词长与期望词长不符时的额外对数惩罚。
const LEN_MISMATCH_PENALTY: i64 = 1500;
/// 候选首音节与输入首音节不一致时的额外惩罚（优先保留已打对的首音节）。
const FIRST_SYLLABLE_PENALTY: i64 = 900;
const MAX_POPS: usize = 4000;

const FUZZY_MULTI: &[(&str, &str)] = &[
    ("zh", "z"), ("ch", "c"), ("sh", "s"),
    ("iang", "ian"), ("uang", "uan"), ("ang", "an"),
    ("eng", "en"), ("ing", "in"), ("ong", "un"),
];
const FUZZY_SINGLE: &[(char, char)] = &[('r', 'l')];
const MISSING_CHARS: &str = "aeioungvh";

fn key_pos(c: char) -> Option<(f32, f32)> {
    const ROWS: [(&str, f32); 3] = [("qwertyuiop", 0.0), ("asdfghjkl", 0.5), ("zxcvbnm", 1.0)];
    let lower = c.to_ascii_lowercase();
    for (y, (row, offset)) in ROWS.iter().enumerate() {
        if let Some(i) = row.find(lower) {
            return Some((offset + i as f32, y as f32));
        }
    }
    None
}

/// 键位混淆代价（v0.9.279）：由 QWERTY 平面几何距离映射为概率化编辑代价。
/// 同列上下邻键（d≈0.5）≈390，同行邻键（d=1.0）≈450，斜向邻键（d≈1.118）≈464；
/// 相比 v0.9.246 的固定 450，越近的键越便宜，且对全部邻键保持单调偏序。
fn neighbor_letters_with_cost(c: char) -> Vec<(char, u32)> {
    let Some((x, y)) = key_pos(c) else { return Vec::new(); };
    let mut out: Vec<(f32, char)> = Vec::new();
    for row in ["qwertyuiop", "asdfghjkl", "zxcvbnm"] {
        for ch in row.chars() {
            if ch == c.to_ascii_lowercase() { continue; }
            let Some((nx, ny)) = key_pos(ch) else { continue; };
            let d = ((nx - x).powi(2) + (ny - y).powi(2)).sqrt();
            if d <= 1.22 { out.push((d, ch)); }
        }
    }
    out.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(Ordering::Equal));
    out.into_iter()
        .map(|(d, ch)| (ch, 330 + (120.0 * d).round() as u32))
        .collect()
}

#[derive(Debug, Clone)]
pub struct DecodedWord {
    pub word: String,
    pub key: String,
    pub score: i64,
    pub cost: u32,
}

/// 纠错候选所属桶：`Exact` 是原样输入键上的精确命中；`FaultTolerant` 是经过编辑/邻键/模糊操作后的容错读法。
/// 与论文的两桶词格一致，调用方据此只允许容错桶在明确领先时覆盖精确桶。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CorrectionBucket {
    #[default]
    Exact,
    FaultTolerant,
}

#[derive(Debug, Clone, Default)]
pub struct DecodeResult {
    pub key: String,
    pub words: Vec<String>,
    pub top_score: i64,
    /// 首选纠错词的编辑代价（0 表示精确桶）。
    pub top_cost: u32,
    pub bucket: CorrectionBucket,
}

struct CorrectionIndexInner {
    qj: QjIndex,
    /// `.qj` 键下标按去空格后的字母串升序排序（首次纠错时构建，约 1.4MB）。
    sorted: OnceLock<Vec<u32>>,
}

pub struct CorrectionIndex {
    inner: CorrectionIndexInner,
}

impl CorrectionIndex {
    pub fn load(path: &std::path::Path) -> Option<Self> {
        let qj = QjIndex::load(path)?;
        Some(Self { inner: CorrectionIndexInner { qj, sorted: OnceLock::new() } })
    }

    fn sorted_len(&self) -> usize {
        if let Some(len) = self.inner.qj.precomputed_norm_len() {
            len
        } else {
            self.sorted().len()
        }
    }

    fn sorted_entry(&self, index: usize) -> u32 {
        if let Some(entry) = self.inner.qj.precomputed_norm_entry(index) {
            entry
        } else {
            self.sorted()[index]
        }
    }

    fn sorted(&self) -> &[u32] {
        self.inner.sorted.get_or_init(|| {
            let mut entries: Vec<u32> = (0..self.inner.qj.key_count() as u32).collect();
            entries.sort_unstable_by(|&a, &b| {
                let ka = self.inner.qj.key_at(a as usize).as_bytes();
                let kb = self.inner.qj.key_at(b as usize).as_bytes();
                cmp_norm_keys(ka, kb)
            });
            entries
        })
    }

    /// 归一化键与探针的字典序比较；用于 lower_bound（key < probe）。
    fn cmp_norm_probe(&self, entry: u32, probe: &[u8]) -> Ordering {
        let mut i = 0usize;
        for &b in self.inner.qj.key_at(entry as usize).as_bytes() {
            if b == b' ' { continue; }
            if i >= probe.len() { return Ordering::Greater; }
            match b.cmp(&probe[i]) {
                Ordering::Equal => i += 1,
                other => return other,
            }
        }
        if i < probe.len() { Ordering::Less } else { Ordering::Equal }
    }

    fn lower_bound(&self, lo: usize, hi: usize, probe: &[u8]) -> usize {
        let (mut lo, mut hi) = (lo, hi);
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if self.cmp_norm_probe(self.sorted_entry(mid), probe) == Ordering::Less {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo
    }

    fn norm_starts_with(&self, entry: u32, probe: &[u8]) -> bool {
        let mut i = 0usize;
        for &b in self.inner.qj.key_at(entry as usize).as_bytes() {
            if b == b' ' { continue; }
            if i >= probe.len() { return true; }
            if b != probe[i] { return false; }
            i += 1;
        }
        i == probe.len()
    }

    fn child_range(&self, lo: usize, hi: usize, prefix: &[u8], suffix: &[u8]) -> Option<(usize, usize)> {
        let mut probe = Vec::with_capacity(prefix.len() + suffix.len() + 1);
        probe.extend_from_slice(prefix);
        probe.extend_from_slice(suffix);
        let start = self.lower_bound(lo, hi, &probe);
        if start >= hi { return None; }
        let entry = self.sorted_entry(start);
        if !self.norm_starts_with(entry, &probe) { return None; }
        let mut upper = probe;
        upper.push(b'{');
        let end = self.lower_bound(start, hi, &upper);
        Some((start, end))
    }

    fn exact_entries(&self, lo: usize, hi: usize, prefix: &str) -> Vec<u32> {
        let start = self.lower_bound(lo, hi, prefix.as_bytes());
        let total = self.sorted_len();
        let mut out = Vec::new();
        let mut idx = start;
        while idx < hi && idx < total {
            let entry = self.sorted_entry(idx);
            if self.inner.qj.key_at(entry as usize).bytes().filter(|&b| b != b' ').count() != prefix.len() {
                break;
            }
            out.push(entry);
            idx += 1;
            if out.len() >= 4 { break; }
        }
        out
    }

    fn rows_for_entry(&self, entry: u32, limit: usize) -> Vec<(String, i64)> {
        self.inner.qj.top_rows_at(entry as usize, limit)
            .into_iter()
            .filter(|(w, _)| is_han_word(w))
            .collect()
    }

    /// v0.9.279：Seq2Seq 融合用的精确键查词（模型已把拼音纠成规范串，无需再搜编辑距离）。
    /// 按 QJ 归一化索引二分命中后，用同一套静态对数词频打分，供上层与解码器后验分融合。
    pub fn exact_lookup(&self, corrected: &str, max_words: usize) -> DecodeResult {
        let normalized: String = corrected.chars().filter(|c| c.is_ascii_lowercase()).collect();
        if normalized.len() < MIN_LETTERS || normalized.len() > MAX_LETTERS || max_words == 0 {
            return DecodeResult::default();
        }
        let entries = self.exact_entries_global(&normalized);
        if entries.is_empty() {
            return DecodeResult::default();
        }
        let mut scored: Vec<DecodedWord> = Vec::new();
        let mut best_by_word: HashMap<String, usize> = HashMap::new();
        for entry in entries {
            let key = self.inner.qj.key_at(entry as usize).replace(' ', "");
            for (word, weight) in self.rows_for_entry(entry, 6) {
                let score = weight;
                if let Some(&idx) = best_by_word.get(&word) {
                    if score > scored[idx].score {
                        scored[idx] = DecodedWord { word, key: key.clone(), score, cost: 0 };
                    }
                } else {
                    best_by_word.insert(word.clone(), scored.len());
                    scored.push(DecodedWord { word, key: key.clone(), score, cost: 0 });
                }
            }
        }
        scored.sort_by(|a, b| b.score.cmp(&a.score).then_with(|| a.word.cmp(&b.word)));
        scored.truncate(max_words);
        let key = scored.first().map(|w| w.key.clone()).unwrap_or_default();
        let top_score = scored.first().map(|w| w.score).unwrap_or(i64::MIN / 2);
        DecodeResult { key, words: scored.into_iter().map(|w| w.word).collect(), top_score, top_cost: 0, bucket: CorrectionBucket::Exact }
    }

    /// 对 `preedit` 做一次带权编辑距离搜索，返回按统一后验分排序的纠错词。
    pub fn decode(&self, preedit: &str, rules: u32, expected_len: Option<usize>, max_words: usize) -> DecodeResult {
        let mut raw = String::with_capacity(preedit.len());
        for ch in preedit.chars() {
            match ch {
                'a'..='z' => raw.push(ch),
                '\'' => {}
                _ => return DecodeResult::default(),
            }
        }
        if raw.len() < MIN_LETTERS || raw.len() > MAX_LETTERS {
            return DecodeResult::default();
        }
        let bytes = raw.as_bytes();
        let max_cost = MAX_COST;
        let mut query_first_syllable = "";
        for len in (1..=6.min(raw.len())).rev() {
            let piece = &raw[..len];
            if crate::engine::pinyin_syllables().binary_search(&piece).is_ok() {
                query_first_syllable = piece;
                break;
            }
        }

        #[derive(Clone, Eq, PartialEq)]
        struct Node {
            cost: u32,
            ops: u8,
            qpos: usize,
            prefix: String,
            lo: usize,
            hi: usize,
        }
        #[derive(Clone, Eq, PartialEq)]
        struct HeapItem {
            cost: u32,
            seq: u64,
            node: Node,
        }
        impl Ord for HeapItem {
            fn cmp(&self, other: &Self) -> Ordering {
                other.cost.cmp(&self.cost).then_with(|| other.seq.cmp(&self.seq))
            }
        }
        impl PartialOrd for HeapItem {
            fn partial_cmp(&self, other: &Self) -> Option<Ordering> { Some(self.cmp(other)) }
        }

        let total = self.sorted_len();
        let mut heap = BinaryHeap::new();
        let mut visited: HashMap<(String, usize), u32> = HashMap::new();
        let mut seq = 0u64;
        heap.push(HeapItem {
            cost: 0,
            seq: 0,
            node: Node { cost: 0, ops: 0, qpos: 0, prefix: String::new(), lo: 0, hi: total },
        });
        visited.insert((String::new(), 0), 0);
        let mut found: HashMap<String, (u32, String)> = HashMap::new();
        let mut pops = 0usize;

        while let Some(item) = heap.pop() {
            let node = item.node;
            if node.cost > max_cost { break; }
            pops += 1;
            if pops > MAX_POPS { break; }

            // 终止：当前前缀恰好是一个词典键，剩余输入字母可全部按「多打」删除。
            if !node.prefix.is_empty() {
                let plen = node.prefix.len();
                if plen + 1 >= bytes.len() && plen <= bytes.len() + 1 {
                    let remaining = bytes.len().saturating_sub(node.qpos);
                    let final_cost = if remaining == 0 {
                        node.cost
                    } else if rules & RULE_DELETION != 0 {
                        node.cost + remaining as u32 * COST_DELETE
                    } else {
                        u32::MAX
                    };
                    if final_cost <= max_cost && node.ops + remaining as u8 <= MAX_OPS {
                        let entries = self.exact_entries(node.lo, node.hi, &node.prefix);
                        for entry in entries {
                            if let Some((_, w)) = self.rows_for_entry(entry, 1).into_iter().next() {
                                let score = w - (final_cost as i64) * EDIT_PENALTY_PER_COST / 1000;
                                found.entry(node.prefix.clone())
                                    .and_modify(|(c, _)| { if final_cost < *c { *c = final_cost; } })
                                    .or_insert((final_cost, node.prefix.clone()));
                                let _ = score;
                            }
                        }
                    }
                }
            }

            if node.prefix.len() >= bytes.len() + 1 { continue; }
            macro_rules! push_child {
                ($suffix:expr, $qpos:expr, $cost:expr, $ops:expr) => {{
                    let suffix: &[u8] = $suffix;
                    let next_qpos: usize = $qpos;
                    let next_cost: u32 = $cost;
                    let next_ops: u8 = $ops;
                    if next_cost <= max_cost && next_ops <= MAX_OPS {
                        if let Some((lo, hi)) = self.child_range(node.lo, node.hi, node.prefix.as_bytes(), suffix) {
                            let mut prefix = node.prefix.clone();
                            prefix.push_str(std::str::from_utf8(suffix).unwrap_or(""));
                            if prefix.len() <= bytes.len() + 1 {
                                let key = (prefix.clone(), next_qpos);
                                if !visited.get(&key).is_some_and(|&c| c <= next_cost) {
                                    visited.insert(key, next_cost);
                                    seq += 1;
                                    heap.push(HeapItem {
                                        cost: next_cost,
                                        seq,
                                        node: Node { cost: next_cost, ops: next_ops, qpos: next_qpos, prefix, lo, hi },
                                    });
                                }
                            }
                        }
                    }
                }};
            }

            let qpos = node.qpos;
            if qpos < bytes.len() {
                let qc = bytes[qpos];
                // 1) 精确匹配
                push_child!(&[qc], qpos + 1, node.cost, node.ops);
                // 2) 替换：任意字母代价 1.0；邻键/模糊更低。
                if node.ops < MAX_OPS && node.cost + COST_NEIGHBOR.min(COST_FUZZY) <= max_cost {
                    let mut alts: HashMap<u8, u32> = HashMap::new();
                    if rules & RULE_NEIGHBOR != 0 {
                        for (alt, cost) in neighbor_letters_with_cost(qc as char) {
                            if alt.is_ascii_lowercase() {
                                let slot = alts.entry(alt as u8).or_insert(cost);
                                if cost < *slot { *slot = cost; }
                            }
                        }
                    }
                    if rules & RULE_FUZZY != 0 {
                        for &(a, b) in FUZZY_SINGLE {
                            let other = if (qc as char) == a { Some(b) } else if (qc as char) == b { Some(a) } else { None };
                            if let Some(o) = other { alts.insert(o as u8, COST_FUZZY); }
                        }
                    }
                    if node.cost + COST_SUB <= max_cost {
                        for ch in b'a'..=b'z' {
                            if ch != qc {
                                alts.entry(ch).or_insert(COST_SUB);
                            }
                        }
                    }
                    for (alt, cost) in alts {
                        push_child!(&[alt], qpos + 1, node.cost + cost, node.ops + 1);
                    }
                }
                // 3) 相邻换位：匹配 q[pos+1], q[pos]
                if rules & RULE_TRANSPOSITION != 0 && qpos + 1 < bytes.len() && bytes[qpos] != bytes[qpos + 1]
                    && node.ops < MAX_OPS && node.cost + COST_TRANSPOSE <= max_cost
                {
                    let pair = [bytes[qpos + 1], bytes[qpos]];
                    push_child!(&pair, qpos + 2, node.cost + COST_TRANSPOSE, node.ops + 1);
                }
                // 4) 模糊多字母整段替换（zh↔z 等）
                if rules & RULE_FUZZY != 0 && node.ops < MAX_OPS {
                    for &(a, b) in FUZZY_MULTI {
                        for (from, to) in [(a, b), (b, a)] {
                            if bytes[qpos..].starts_with(from.as_bytes()) {
                                let cost = if from == "zh" || from == "ch" || from == "sh" { 300 } else { COST_FUZZY };
                                if node.cost + cost <= max_cost {
                                    push_child!(to.as_bytes(), qpos + from.len(), node.cost + cost, node.ops + 1);
                                }
                            }
                        }
                    }
                }
            }
            // 5) 多打了一个字母：跳过输入字母（宿主删除方向）
            if rules & RULE_DELETION != 0 && qpos < bytes.len() && node.ops < MAX_OPS
                && node.cost + COST_DELETE <= max_cost
            {
                let key = (node.prefix.clone(), qpos + 1);
                let cost = node.cost + COST_DELETE;
                if !visited.get(&key).is_some_and(|&c| c <= cost) {
                    visited.insert(key, cost);
                    seq += 1;
                    heap.push(HeapItem {
                        cost,
                        seq,
                        node: Node { cost, ops: node.ops + 1, qpos: qpos + 1, prefix: node.prefix.clone(), lo: node.lo, hi: node.hi },
                    });
                }
            }
            // 6) 漏打了字母：向词典键补一个字母（宿主插入方向）
            if rules & RULE_INSERTION != 0 && node.ops < MAX_OPS && node.cost + COST_INSERT <= max_cost {
                for ch in MISSING_CHARS.bytes() {
                    push_child!(&[ch], qpos, node.cost + COST_INSERT, node.ops + 1);
                }
            }
        }

        // 对找到的键取词典词并按统一后验分排序。
        let mut scored: Vec<DecodedWord> = Vec::new();
        let mut best_by_word: HashMap<String, usize> = HashMap::new();
        for (key, (cost, _)) in found {
            let entries = self.exact_entries_global(&key);
            for entry in entries {
                let first_syllable = self.inner.qj.key_at(entry as usize).split(' ').next().unwrap_or("");
                let syllable_penalty = if !query_first_syllable.is_empty() && first_syllable != query_first_syllable {
                    FIRST_SYLLABLE_PENALTY
                } else {
                    0
                };
                for (word, weight) in self.rows_for_entry(entry, 6) {
                    let length_penalty = expected_len
                        .map(|n| (word.chars().count() as i64 - n as i64).unsigned_abs() as i64 * LEN_MISMATCH_PENALTY)
                        .unwrap_or(0);
                    let score = weight - (cost as i64) * EDIT_PENALTY_PER_COST / 1000
                        - length_penalty - syllable_penalty;
                    if let Some(&idx) = best_by_word.get(&word) {
                        if score > scored[idx].score {
                            scored[idx] = DecodedWord { word, key: key.clone(), score, cost };
                        }
                    } else {
                        best_by_word.insert(word.clone(), scored.len());
                        scored.push(DecodedWord { word, key: key.clone(), score, cost });
                    }
                }
            }
        }
        scored.sort_by(|a, b| b.score.cmp(&a.score).then_with(|| a.cost.cmp(&b.cost)).then_with(|| a.word.cmp(&b.word)));
        scored.truncate(max_words);
        let key = scored.first().map(|w| w.key.clone()).unwrap_or_default();
        let top_score = scored.first().map(|w| w.score).unwrap_or(i64::MIN / 2);
        let top_cost = scored.first().map(|w| w.cost).unwrap_or(0);
        let bucket = if top_cost == 0 { CorrectionBucket::Exact } else { CorrectionBucket::FaultTolerant };
        DecodeResult { key, words: scored.into_iter().map(|w| w.word).collect(), top_score, top_cost, bucket }
    }

    fn exact_entries_global(&self, normalized: &str) -> Vec<u32> {
        let total = self.sorted_len();
        let start = self.lower_bound(0, total, normalized.as_bytes());
        let mut out = Vec::new();
        let mut idx = start;
        while idx < total {
            let entry = self.sorted_entry(idx);
            if self.inner.qj.key_at(entry as usize).bytes().filter(|&b| b != b' ').count() != normalized.len() {
                break;
            }
            out.push(entry);
            idx += 1;
            if out.len() >= 4 { break; }
        }
        out
    }
}

/// 双桶纠错门控（v0.9.282）：精确桶（cost=0）不拦截；容错桶在短输入上限制为一次编辑，
/// 精确词库命中存在时必须给出明确分数优势，避免干净输入被二次编辑/低频词误纠。
pub fn fault_tolerant_gate(
    original_len: usize,
    top_cost: u32,
    invalid_input: bool,
    orig_is_strong_dict: bool,
    collapsed: bool,
    orig_score: i64,
    best_score: i64,
) -> bool {
    if top_cost == 0 || !invalid_input || collapsed {
        return true;
    }
    // 4 字母内只接受一次廉价编辑（邻键/换位/模糊/单删）；两处编辑只有在高收益
    // 且明显压过原精确词库候选（如 niko → nihao）时才放行，避免短串误纠。
    if original_len <= 4 && top_cost > 1000 {
        return !orig_is_strong_dict || best_score >= orig_score.saturating_add(2000);
    }
    // 原输入已是强精确词库命中时，容错桶需要比原候选多出至少 150 分（约 e^0.15 词频容差）才允许改判。
    if orig_is_strong_dict && best_score <= orig_score.saturating_add(150) {
        return false;
    }
    true
}

/// 容错桶与精确桶同时存在时的最小领先分：非法输入 250、合法可恢复笔误 500。
pub fn tolerant_bucket_lead_margin(invalid_input: bool) -> i64 {
    if invalid_input { 250 } else { 500 }
}

fn is_han_word(w: &str) -> bool {
    !w.is_empty() && w.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
}

fn cmp_norm_keys(a: &[u8], b: &[u8]) -> Ordering {
    let mut ia = 0usize;
    let mut ib = 0usize;
    loop {
        while ia < a.len() && a[ia] == b' ' { ia += 1; }
        while ib < b.len() && b[ib] == b' ' { ib += 1; }
        match (ia < a.len(), ib < b.len()) {
            (false, false) => return Ordering::Equal,
            (false, true) => return Ordering::Less,
            (true, false) => return Ordering::Greater,
            (true, true) => {
                match a[ia].cmp(&b[ib]) {
                    Ordering::Equal => { ia += 1; ib += 1; }
                    other => return other,
                }
            }
        }
    }
}
