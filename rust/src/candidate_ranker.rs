//! v0.9.148：Kotlin CandidateRanker + CandidateSources.enforceQuota 的 Rust 迁移版本。
//!
//! 迁移顺序：在 Rust 候选卫生过滤（candidate_policy）之后、Kotlin 纠错合并/记忆提升之前执行，
//! 与旧 Kotlin 产品管线 `filter → ranker + quota → corrections → remembered` 保持等价。
//! 依赖的本机预测候选由 JNI `setContextPredictions` 同步到引擎线程。

use std::borrow::Cow;
use std::collections::HashSet;

pub const EXACT: u8 = 0;
pub const JIANPIN: u8 = 1;
pub const FUZZY: u8 = 2;
pub const CORRECTION: u8 = 3;
pub const MIXED: u8 = 4;
pub const PREDICTION: u8 = 5;
pub const DYNAMIC: u8 = 6;
pub const COMPLETION: u8 = 7;
pub const INLINE: u8 = 8;
pub const PREFIX: u8 = 9;

const CORRECTION_CAP: usize = 4;
const MIXED_CAP: usize = 4;
const DYNAMIC_CAP: usize = 48;
const INTERJECTION_CHARS: &str = "哦噢喔嗯呃啊呀哈嘿喂哎诶唉";

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Plan<'a> {
    pub total_syllables: i32,
    pub double_tail: bool,
    pub lower: Cow<'a, str>,
    pub raw: Cow<'a, str>,
    pub collapsed_syllables: i32,
}

pub fn is_pure_han(text: &str) -> bool {
    if text.is_empty() {
        return false;
    }
    text.chars().all(|ch| ('\u{4e00}'..='\u{9fff}').contains(&ch))
}

/// v0.9.205：用户学习采用「Dirichlet–多项后验 + 贝叶斯证据」融合。
///
/// 系统分是离线写入 `.qj` 的定点对数概率 `weight / 1000`（`log1p_milli_v1`），
/// 热路径不再对静态词频做 `ln` 二次压缩；用户只选 1 次时对数似然比
/// 为 0，只保留有界对数增益（约 1.4×，防止误触一次就压过常用词）；随着累计/衰减后
/// 的有效次数增长，按 Dirichlet 先验（Jeffreys α=0.5）对系统先验的边际似然比
/// （Bayes factor）连续增加证据项，稀有词重复选择获得的证据大于本来已高频的词。
/// 次数越高证据越强，但对数证据封顶，且由调用方按时间衰减有效次数。
pub const USER_BOOST_PER_LN: f64 = 0.8;
pub const USER_BOOST_MAX: f64 = 1.8;
/// Jeffreys 先验：Dirichlet 集中度 α=1/2。
pub const USER_DIRICHLET_ALPHA: f64 = 0.5;
/// 用户累计证据最多贡献的自然对数增益，避免单个词永久压过强上下文。
pub const USER_EVIDENCE_MAX: f64 = 8.0;

#[inline]
pub fn static_log_score(weight: i64) -> f64 {
    msime_engine::weight_codec::log_score(weight)
}

/// 静态权重对应的线性概率质量 `1 + raw_weight = exp(q / 1000)`，用于归一化先验。
#[inline]
pub fn static_prior_mass(weight: i64) -> f64 {
    msime_engine::weight_codec::weight_mass(weight)
}

#[inline]
pub fn user_boost(count: u32) -> f64 {
    if count == 0 {
        0.0
    } else {
        (USER_BOOST_PER_LN * (1.0 + count as f64).ln()).min(USER_BOOST_MAX)
    }
}

/// ln Γ(x) 的 Lanczos 近似（g=7, n=9），用于 Dirichlet–多项边际似然。
/// 参数在 (0, +∞)，这里先做递推把 x 抬到 1 以上以保证小 α 下稳定。
fn ln_gamma(x: f64) -> f64 {
    const G: f64 = 7.0;
    const COEFFS: [f64; 9] = [
        0.999_999_999_999_809_9,
        676.520_368_121_885_1,
        -1_259.139_216_722_402_8,
        771.323_428_777_653_1,
        -176.615_029_162_140_6,
        12.507_343_278_686_905,
        -0.138_571_095_265_720_12,
        9.984_369_578_019_572e-6,
        1.505_632_735_149_311_6e-7,
    ];
    let mut z = x.max(1e-12);
    let mut shift = 1.0;
    while z < 1.0 {
        shift *= z;
        z += 1.0;
    }
    let z_minus_1 = z - 1.0;
    let mut series = COEFFS[0];
    for (i, &c) in COEFFS.iter().enumerate().skip(1) {
        series += c / (z_minus_1 + i as f64);
    }
    let t = z_minus_1 + G + 0.5;
    0.5 * (2.0 * std::f64::consts::PI).ln() + (z_minus_1 + 0.5) * t.ln() - t + series.ln() - shift.ln()
}

/// 用户证据增益（自然对数域）。
///
/// `prior_prob` 是系统先验在当前候选池中的归一化概率；`effective_count` 是经
/// 时间半衰期衰减后的有效选择次数。无用户证据时返回 0；只选一次似然比为 0、
/// 只给有界增益；n>1 时连续加入 Dirichlet–多项边际似然比（截断到非负且封顶），
/// 避免把“2 次”做成受秒级衰减影响的硬阈值。
#[inline]
pub fn user_evidence_bonus(prior_prob: f64, effective_count: f64) -> f64 {
    if !effective_count.is_finite() || effective_count <= 0.0 {
        return 0.0;
    }
    let n = effective_count;
    let p = prior_prob.clamp(1e-12, 1.0 - 1e-12);
    let base = (USER_BOOST_PER_LN * (1.0 + n).ln()).min(USER_BOOST_MAX);
    let alpha = USER_DIRICHLET_ALPHA;
    // 仅有该词被观察 n 次，其余候选观察 0 次：
    // BF = Γ(α)/Γ(α+n) * Γ(α p+n)/Γ(α p) / p^n
    let log_bf = ln_gamma(alpha) - ln_gamma(alpha + n) + ln_gamma(alpha * p + n)
        - ln_gamma(alpha * p)
        - n * p.ln();
    base + log_bf.clamp(0.0, USER_EVIDENCE_MAX)
}

/// 静态词频 + 有界一次选择增益（用于最近上屏记忆等单次证据）。
#[inline]
pub fn blended_log_score(weight: i64, count: u32) -> f64 {
    static_log_score(weight) + user_boost(count)
}

/// 累计频率排序分：静态对数先验 + 贝叶斯用户证据，始终不低于静态分。
#[inline]
pub fn usage_rank_score(weight: i64, prior_prob: f64, effective_count: f64) -> f64 {
    static_log_score(weight) + user_evidence_bonus(prior_prob, effective_count)
}

pub fn layer_of(source: u8) -> u8 {
    match source {
        EXACT | JIANPIN | FUZZY | INLINE => 0,
        COMPLETION => 1,
        CORRECTION => 2,
        _ => 3,
    }
}

/// 最少拼音音节数；无法完整切分为合法音节时返回 -1。
pub fn segment_count(s: &str) -> i32 {
    let bytes = s.as_bytes();
    let n = bytes.len();
    if n == 0 {
        return 0;
    }
    let inf = 99i32;
    // 热路径不分配：长度不超过 128 的输入在栈上做 DP，超长输入才回退堆。
    const STACK_DP: usize = 128;
    let mut stack = [inf; STACK_DP + 1];
    let mut heap: Vec<i32> = Vec::new();
    let dp: &mut [i32] = if n < STACK_DP {
        &mut stack[..=n]
    } else {
        heap.resize(n + 1, inf);
        &mut heap
    };
    dp[0] = 0;
    for j in 0..n {
        let cur = dp[j];
        if cur >= inf {
            continue;
        }
        let limit = (j + 6).min(n);
        for k in (j + 1)..=limit {
            if !bytes[j..k].iter().all(|b| b.is_ascii_lowercase()) {
                break;
            }
            if let Ok(seg) = std::str::from_utf8(&bytes[j..k]) {
                if crate::engine::is_complete_pinyin_syllable(seg) {
                    let v = cur + 1;
                    if v < dp[k] {
                        dp[k] = v;
                    }
                }
            }
        }
    }
    if dp[n] >= inf { -1 } else { dp[n] }
}

/// 返回 (最少音节数, 所有可完整切分音节数的位掩码)。
/// 例如 raw="shujuanquan" 既有 3 音节切分 shu'juan'quan，也有 4 音节切分 shu'ju'an'quan；
/// 位掩码第 k 位为 1 表示存在 k 音节的完整切分。用于长度治理时放行合法的零声母重切词。
fn segment_length_mask(s: &str) -> (i32, u64) {
    let bytes = s.as_bytes();
    let n = bytes.len();
    if n == 0 {
        return (0, 1);
    }
    let mut masks = [0u64; 129];
    let mut heap: Vec<u64> = Vec::new();
    let dp: &mut [u64] = if n < 128 {
        &mut masks[..=n]
    } else {
        heap.resize(n + 1, 0);
        &mut heap
    };
    dp[0] = 1; // 第 0 位表示 0 个音节
    for j in 0..n {
        if dp[j] == 0 {
            continue;
        }
        let limit = (j + 6).min(n);
        for k in (j + 1)..=limit {
            if !bytes[j..k].iter().all(|b| b.is_ascii_lowercase()) {
                break;
            }
            if let Ok(seg) = std::str::from_utf8(&bytes[j..k]) {
                if crate::engine::is_complete_pinyin_syllable(seg) {
                    let shifted = dp[j] << 1;
                    if shifted != 0 {
                        dp[k] |= shifted;
                    }
                }
            }
        }
    }
    let mask = dp[n];
    if mask == 0 {
        (-1, 0)
    } else {
        (mask.trailing_zeros() as i32, mask)
    }
}

fn length_in_mask(mask: u64, len: usize) -> bool {
    len > 0 && len < 64 && ((mask >> len) & 1) != 0
}

fn letter_count(s: &str) -> usize {
    s.chars().filter(|ch| ch.is_ascii_lowercase()).count()
}

pub fn plan(preedit: &str) -> Plan<'_> {
    let needs_lower = preedit.chars().any(|ch| ch.is_uppercase());
    let lower: Cow<'_, str> = if needs_lower {
        Cow::Owned(preedit.to_lowercase())
    } else {
        Cow::Borrowed(preedit)
    };
    let lower_ref = lower.as_ref();
    let mut count = 0i32;
    let mut seg = 0i32;
    let mut ok = true;
    for ch in lower_ref.chars() {
        match ch {
            '\'' => {
                if seg > 0 {
                    count += 1;
                }
                seg = 0;
            }
            'a'..='z' => seg += 1,
            _ => {
                ok = false;
                break;
            }
        }
    }
    if ok && seg > 0 {
        count += 1;
    }
    let mut total = if ok { count } else { 0 };
    if total <= 1 && letter_count(lower_ref) > 6 {
        total = 0;
    }
    let raw: Cow<'_, str> = if lower_ref.contains('\'') {
        Cow::Owned(lower_ref.replace('\'', ""))
    } else {
        lower.clone()
    };
    let raw_ref = raw.as_ref();
    let double_tail = ok
        && raw_ref.len() >= 2
        && raw_ref.as_bytes()[raw_ref.len() - 1] == raw_ref.as_bytes()[raw_ref.len() - 2];
    let mut has_dup = false;
    for i in 1..raw_ref.len() {
        if raw_ref.as_bytes()[i] == raw_ref.as_bytes()[i - 1] {
            has_dup = true;
            break;
        }
    }
    let mut collapsed_syllables = 0i32;
    if has_dup {
        let mut collapsed = String::with_capacity(raw_ref.len());
        let mut last = '\0';
        for ch in raw_ref.chars() {
            if ch != last {
                collapsed.push(ch);
                last = ch;
            }
        }
        let c = segment_count(&collapsed);
        if c > 1 {
            collapsed_syllables = c;
        }
    }
    Plan {
        total_syllables: total,
        double_tail,
        lower: lower.clone(),
        raw,
        collapsed_syllables,
    }
}

/// 补全层噪声治理：长补全短语常混入影视标题、口号与低俗玩梗（如 ni'hao →
/// 你好李焕英 / 你好我好大家好 / 你好骚啊），会把真正常用的续接词挤到后面。
/// 规则只作用于来源为补全（COMPLETION）的真实词库行，不影响精确词/用户词与
/// 长词整句匹配：
/// 1. 补全最多保留 4 个汉字；5 字以上短语只应由覆盖全拼的精确/词库词出现；
/// 2. 丢弃前后半重复的补全词（你好你好）与低俗字补全；
/// 3. 丢弃是另一个更长补全词前缀的碎片（你好好学 → 你好好学习、你好我好 → 你好我好大家好）。
const COMPLETION_MAX_HAN: usize = 4;
const VULGAR_COMPLETION_CHARS: &[char] = &['骚', '贱', '婊', '屌', '操', '肏', '逼', '妓', '娼', '嫖'];

fn is_repeated_phrase(w: &str) -> bool {
    let chars: Vec<char> = w.chars().collect();
    let len = chars.len();
    if len < 2 || len % 2 != 0 || chars[..len / 2] != chars[len / 2..] {
        return false;
    }
    // 「一个一个 / 一天一天 / 一步一步」是合法高频量词/副词重叠，保留；
    // 「你好你好」这类问候语机械重复才是补全噪声。
    !matches!(chars[0], '一' | '二' | '三' | '四' | '五' | '六' | '七' | '八' | '九' | '十' | '两' | '半' | '每' | '几')
}

fn is_vulgar_completion(w: &str) -> bool {
    w.chars().any(|c| VULGAR_COMPLETION_CHARS.contains(&c))
}

fn is_interjection_spam(w: &str) -> bool {
    let mut chars = w.chars();
    let Some(c) = chars.next() else {
        return false;
    };
    let Some(c2) = chars.next() else {
        return false;
    };
    if c != c2 || w.chars().count() < 3 || !is_pure_han(w) {
        return false;
    }
    // 「哈哈哈 / 呵呵呵 / 嘿嘿嘿 / 呜呜呜」是真实高频输入，不是叠字噪声；
    // 仅过滤「啊啊啊 / 哦哦哦 / 嗯嗯嗯」这类无词价值的重复语气词。
    if matches!(c, '哈' | '呵' | '嘿' | '呜') {
        return false;
    }
    INTERJECTION_CHARS.contains(c)
}

fn needs_quality_pass(
    words: &[String],
    exact_len: i32,
    sources: Option<&[u8]>,
    allowed_mask: u64,
) -> bool {
    if exact_len <= 0 {
        return false;
    }
    if exact_len == 1 {
        let mut seen_non_exact_single = false;
        for (i, w) in words.iter().enumerate() {
            if is_interjection_spam(w) {
                return true;
            }
            if !is_pure_han(w) {
                continue;
            }
            if w.chars().count() != 1 {
                return true;
            }
            let exact = sources
                .and_then(|src| src.get(i).copied())
                .unwrap_or(EXACT)
                == EXACT;
            if exact {
                if seen_non_exact_single {
                    return true;
                }
            } else {
                seen_non_exact_single = true;
            }
        }
        return false;
    }
    for w in words {
        if is_interjection_spam(w) {
            return true;
        }
        if is_pure_han(w) {
            let len = w.chars().count();
            let allowed = if allowed_mask != 0 {
                length_in_mask(allowed_mask, len)
            } else {
                len == exact_len as usize
            };
            if !allowed {
                return true;
            }
        }
    }
    false
}

/// 稳定硬分层 + 来源配额；仅当顺序/内容发生变化时原地写回并返回 true。
pub fn enforce_quota(words: &mut Vec<String>, sources: &mut Vec<u8>) -> bool {
    let n = words.len();
    if n <= 1 || sources.len() != n {
        return false;
    }
    let mut primary = 0usize;
    let mut corr = 0usize;
    let mut mixed = 0usize;
    let mut dynamic = 0usize;
    let mut quota_overflow = false;
    let mut ordered = true;
    let mut prev_layer: i32 = -1;
    for &s in sources.iter() {
        let layer = layer_of(s) as i32;
        if layer <= 1 {
            primary += 1;
        }
        match s {
            CORRECTION => {
                corr += 1;
                if corr > CORRECTION_CAP {
                    quota_overflow = true;
                }
            }
            MIXED => {
                mixed += 1;
                if mixed > MIXED_CAP {
                    quota_overflow = true;
                }
            }
            DYNAMIC => {
                dynamic += 1;
                if dynamic > DYNAMIC_CAP {
                    quota_overflow = true;
                }
            }
            _ => {}
        }
        if layer < prev_layer {
            ordered = false;
        }
        prev_layer = layer;
    }
    if ordered && (primary == 0 || !quota_overflow) {
        return false;
    }

    let mut keep = vec![true; n];
    if primary > 0 && quota_overflow {
        corr = 0;
        mixed = 0;
        dynamic = 0;
        for i in 0..n {
            match sources[i] {
                CORRECTION => {
                    corr += 1;
                    if corr > CORRECTION_CAP {
                        keep[i] = false;
                    }
                }
                MIXED => {
                    mixed += 1;
                    if mixed > MIXED_CAP {
                        keep[i] = false;
                    }
                }
                DYNAMIC => {
                    dynamic += 1;
                    if dynamic > DYNAMIC_CAP {
                        keep[i] = false;
                    }
                }
                _ => {}
            }
        }
    }
    let key_count = 12usize;
    let mut counts = [0usize; 12];
    let key_at = |i: usize| -> usize {
        layer_of(sources[i]) as usize + if keep[i] { 0 } else { 8 }
    };
    for i in 0..n {
        counts[key_at(i)] += 1;
    }
    let mut cursor = [0usize; 12];
    for k in 1..key_count {
        cursor[k] = cursor[k - 1] + counts[k - 1];
    }
    let mut order = vec![0usize; n];
    for i in 0..n {
        let k = key_at(i);
        order[cursor[k]] = i;
        cursor[k] += 1;
    }
    let mut changed = false;
    for i in 0..n {
        if order[i] != i {
            changed = true;
            break;
        }
    }
    if !changed {
        return false;
    }
    let out_words: Vec<String> = order.iter().map(|&i| words[i].clone()).collect();
    let out_sources: Vec<u8> = order.iter().map(|&i| sources[i]).collect();
    *words = out_words;
    *sources = out_sources;
    true
}

/// 组字态候选重排 + 来源配额；与原 Kotlin CandidateRanker.rerank 及 enforceQuota 等价。
/// 返回是否修改了 words/sources。
pub fn rerank_in_place(
    preedit: &str,
    words: &mut Vec<String>,
    sources: &mut Vec<u8>,
    predicted: &[String],
) -> bool {
    let n = words.len();
    if n == 0 {
        return false;
    }
    let plan = plan(preedit);
    let lower = if !plan.lower.is_empty() {
        plan.lower.as_ref()
    } else {
        preedit
    };
    let lower_owned;
    let lower = if lower.chars().any(|c| c.is_uppercase()) {
        lower_owned = lower.to_lowercase();
        &lower_owned
    } else {
        lower
    };
    let raw_buf;
    let raw = if !plan.raw.is_empty() {
        plan.raw.as_ref()
    } else if lower.contains('\'') {
        raw_buf = lower.replace('\'', "");
        raw_buf.as_str()
    } else {
        lower
    };
    let valid_src = sources.len() == n;
    let exact_ascii_index = if !lower.is_empty()
        && lower.chars().all(|c| c.is_ascii_lowercase())
        && raw.len() >= 2
    {
        let mut found = None;
        for (i, w) in words.iter().enumerate() {
            if !w.is_empty()
                && w.chars().all(|c| c.is_ascii_alphabetic())
                && w.eq_ignore_ascii_case(raw)
            {
                found = Some(i);
                break;
            }
        }
        found
    } else {
        None
    };
    let total_for_typo = if plan.double_tail {
        if plan.total_syllables > 0 {
            plan.total_syllables
        } else {
            segment_count(raw)
        }
    } else {
        0
    };
    let (raw_syllables, raw_length_mask) = if !raw.is_empty() {
        segment_length_mask(raw)
    } else {
        (0, 0)
    };
    // 多音节输入里放行合法重切长度（如 shu'ju'an'quan 的 4 字词），单音节仍单独治理。
    let allowed_mask = if raw_syllables >= 2 && raw_length_mask != 0 {
        raw_length_mask
    } else if raw_syllables >= 1 {
        1u64 << (raw_syllables as u32).min(62)
    } else {
        0
    };
    let has_double_tail = plan.double_tail && total_for_typo > 1 && raw_syllables > 0;
    // 只有折叠后音节数不增加时才视为重复字母笔误：避免 nian'nian'you'yu 这类
    // 相邻音节边界重复字母（nian+nian 的 nn）被误判为多打一字母，从而抢走四字词首选。
    let duplicate_typo_syllables = if plan.collapsed_syllables > 1
        && !(raw_syllables > 0 && plan.collapsed_syllables > raw_syllables)
    {
        plan.collapsed_syllables
    } else {
        0
    };
    let target_syllables = if raw_syllables > 0 {
        raw_syllables
    } else if !raw.is_empty() {
        0
    } else if plan.total_syllables > 1 {
        plan.total_syllables
    } else {
        0
    };
    let src_opt = if valid_src { Some(&sources[..]) } else { None };

    // 热路径快速返回：常见逐键刷新不分配 ArrayList/BooleanArray/HashSet。
    if exact_ascii_index.is_none() && !has_double_tail && duplicate_typo_syllables == 0 {
        let mut pred_hit = false;
        if !predicted.is_empty() {
            'outer: for p in predicted {
                for w in words.iter() {
                    if w == p {
                        pred_hit = true;
                        break 'outer;
                    }
                }
            }
        }
        if !pred_hit {
            let mut dup = false;
            'dup: for i in 1..n {
                let w = &words[i];
                for j in 0..i {
                    if words[j] == *w {
                        dup = true;
                        break 'dup;
                    }
                }
            }
            if !dup && !needs_quality_pass(words, target_syllables, src_opt, allowed_mask) {
                if valid_src {
                    return enforce_quota(words, sources);
                }
                return false;
            }
        }
    }

    struct OutBuilder<'a> {
        words: &'a [String],
        sources: &'a [u8],
        valid_src: bool,
        used_idx: Vec<bool>,
        used_words: HashSet<&'a str>,
        out_words: Vec<String>,
        out_sources: Vec<u8>,
        changed: bool,
    }
    impl<'a> OutBuilder<'a> {
        fn add(&mut self, i: usize) {
            if self.used_idx[i] {
                return;
            }
            self.used_idx[i] = true;
            let w = self.words[i].as_str();
            if !self.used_words.insert(w) {
                self.changed = true;
                return;
            }
            self.out_words.push(self.words[i].clone());
            self.out_sources.push(if self.valid_src { self.sources[i] } else { EXACT });
        }
    }
    let mut out = OutBuilder {
        words,
        sources,
        valid_src,
        used_idx: vec![false; n],
        used_words: HashSet::with_capacity(n * 2),
        out_words: Vec::with_capacity(n + 2),
        out_sources: Vec::with_capacity(n + 2),
        changed: false,
    };
    if let Some(i) = exact_ascii_index {
        if i != 0 {
            out.changed = true;
        }
        out.add(i);
    }
    if has_double_tail || duplicate_typo_syllables > 0 {
        let target_len = if duplicate_typo_syllables > 0 {
            duplicate_typo_syllables as usize
        } else {
            let corrected = if raw.len() > 1 {
                &raw[..raw.len() - 1]
            } else {
                raw
            };
            let segmented = segment_count(corrected);
            if segmented > 0 {
                segmented as usize
            } else {
                (total_for_typo - 1).max(0) as usize
            }
        };
        let mut pick: Option<usize> = None;
        if valid_src {
            for i in 0..n {
                let w = &words[i];
                if is_pure_han(w)
                    && w.chars().count() == target_len
                    && sources[i] == CORRECTION
                {
                    pick = Some(i);
                    break;
                }
            }
        }
        if pick.is_none() {
            for i in 0..n {
                let w = &words[i];
                if is_pure_han(w) && w.chars().count() == target_len {
                    pick = Some(i);
                    break;
                }
            }
        }
        if let Some(i) = pick {
            if i != 0 {
                out.changed = true;
            }
            out.add(i);
        }
    }
    if !predicted.is_empty() {
        for p in predicted {
            for i in 0..n {
                if !out.used_idx[i] && words[i] == *p {
                    out.add(i);
                    break;
                }
            }
        }
    }
    let exact_len = target_syllables;
    let quality_managed = exact_len >= 1
        && exact_ascii_index.is_none()
        && !has_double_tail
        && duplicate_typo_syllables == 0;
    if quality_managed && exact_len == 1 {
        // v0.9.125 约定：完整单音节里精确/模糊单字同属主层，按引擎原词频顺序竞争；
        // 这里只做「单字优先于重切多字词」的稳定治理，不再强行让精确单字压过高频模糊字
        // （例如 si 应让 sh 模糊召回的高频「是」压过低频精确「四」）。
        for pass in 0..2 {
            for i in 0..n {
                if out.used_idx[i] {
                    continue;
                }
                let w = &words[i];
                let single = is_pure_han(w)
                    && w.chars().count() == 1
                    && !is_interjection_spam(w);
                let bucket = if single { 0 } else { 1 };
                if bucket == pass {
                    out.add(i);
                }
            }
        }
    } else if quality_managed {
        let mut exact_count = 0usize;
        for i in 0..n {
            if out.used_idx[i] {
                continue;
            }
            let w = &words[i];
            let len = w.chars().count();
            if is_pure_han(w)
                && (len == exact_len as usize || length_in_mask(allowed_mask, len))
                && !is_interjection_spam(w)
            {
                exact_count += 1;
            }
        }
        let mut drop = vec![false; n];
        if exact_count > 0 {
            for i in 0..n {
                if out.used_idx[i] {
                    continue;
                }
                let w = &words[i];
                let w_len = w.chars().count();
                if !is_pure_han(w)
                    || w_len <= exact_len as usize
                    || length_in_mask(allowed_mask, w_len)
                {
                    continue;
                }
                let w_chars: Vec<char> = w.chars().collect();
                let mut plausible = false;
                for j in 0..n {
                    if out.used_idx[j] || j == i {
                        continue;
                    }
                    let p = &words[j];
                    if !is_pure_han(p)
                        || p.chars().count() != exact_len as usize
                        || is_interjection_spam(p)
                    {
                        continue;
                    }
                    let p_chars: Vec<char> = p.chars().collect();
                    if w_chars.starts_with(&p_chars)
                        && (w_chars[p_chars.len()] != p_chars[p_chars.len() - 1]
                            // 「你好好学/你好好休息」这类 AAB 式真实短语：前缀末字重复但后面还有内容，不应被误删；
                            // 仅保留对三字 AAB（如「你好好」）的原过滤，避免把生成噪声放进来。
                            || w_chars.len() >= p_chars.len() + 2)
                    {
                        plausible = true;
                        break;
                    }
                }
                if !plausible {
                    drop[i] = true;
                }
            }
        }
        // v0.9.267：补全层噪声治理（仅作用于来源 COMPLETION 的纯汉字词）。
        let completion_src = |i: usize| valid_src && sources[i] == COMPLETION;
        for i in 0..n {
            if out.used_idx[i] || drop[i] || !completion_src(i) {
                continue;
            }
            let w = &words[i];
            if !is_pure_han(w) {
                continue;
            }
            let len = w.chars().count();
            if len > COMPLETION_MAX_HAN || is_repeated_phrase(w) || is_vulgar_completion(w) {
                drop[i] = true;
                continue;
            }
            // 三字自然词（手机号 / 一个人）即使恰好是更长补全的前缀也必须保留；
            // 仅 4 字以上碎片或 ABB 式未完成短语（你好好）跟随更长补全一并去重。
            let w_chars: Vec<char> = w.chars().collect();
            let prefix_fragment = len >= 4 || (len == 3 && w_chars[1] == w_chars[2]);
            if !prefix_fragment {
                continue;
            }
            for j in 0..n {
                if i == j || out.used_idx[j] || !completion_src(j) || !is_pure_han(&words[j]) {
                    continue;
                }
                if words[j].chars().count() > len && words[j].starts_with(w.as_str()) {
                    drop[i] = true;
                    break;
                }
            }
        }
        let mut non_spam = 0usize;
        for i in 0..n {
            if !out.used_idx[i] && !drop[i] && !is_interjection_spam(&words[i]) {
                non_spam += 1;
            }
        }
        if non_spam > 0 {
            for i in 0..n {
                if !out.used_idx[i] && !drop[i] && is_interjection_spam(&words[i]) {
                    drop[i] = true;
                }
            }
        }
        for pass in 0..2 {
            for i in 0..n {
                if out.used_idx[i] || drop[i] {
                    continue;
                }
                let w = &words[i];
                let w_len = w.chars().count();
                let exact = is_pure_han(w)
                    && (w_len == exact_len as usize || length_in_mask(allowed_mask, w_len))
                    && !is_interjection_spam(w);
                if (pass == 0) == exact {
                    out.add(i);
                }
            }
        }
    } else {
        for i in 0..n {
            out.add(i);
        }
    }
    let OutBuilder {
        out_words,
        out_sources,
        mut changed,
        ..
    } = out;
    let mut identity = out_words.len() == n && valid_src;
    if identity {
        for i in 0..n {
            if out_words[i] != words[i] || out_sources[i] != sources[i] {
                identity = false;
                break;
            }
        }
    }
    if !identity {
        changed = true;
    }
    let mut final_words = out_words;
    let mut final_sources = out_sources;
    let quota_changed = enforce_quota(&mut final_words, &mut final_sources);
    if !changed && !quota_changed {
        return false;
    }
    *words = final_words;
    *sources = final_sources;
    true
}


#[cfg(test)]
mod tests {
    use super::*;

    fn run(preedit: &str, items: &[&str], src: &[u8], predicted: &[&str]) -> (Vec<String>, Vec<u8>) {
        let mut words: Vec<String> = items.iter().map(|s| (*s).to_owned()).collect();
        let mut sources = src.to_vec();
        let pred: Vec<String> = predicted.iter().map(|s| (*s).to_owned()).collect();
        rerank_in_place(preedit, &mut words, &mut sources, &pred);
        (words, sources)
    }

    #[test]
    fn single_syllable_ranks_exact_singles_before_fuzzy_singles_and_resegmented_words() {
        let (w, _) = run(
            "liang",
            &["里昂", "年", "连", "两", "亮", "量", "良", "西安"],
            &[0, 2, 2, 0, 0, 0, 0, 0],
            &[],
        );
        assert_eq!(w, vec!["年", "连", "两", "亮", "量", "良", "里昂", "西安"]);
    }

    #[test]
    fn single_syllable_keeps_common_resegmented_word_behind_singles() {
        let (w, _) = run(
            "xian",
            &["西安", "先", "现", "线", "县", "限", "显", "仙"],
            &[0, 0, 0, 0, 0, 0, 0, 0],
            &[],
        );
        assert_eq!(w, vec!["先", "现", "线", "县", "限", "显", "仙", "西安"]);
    }

    #[test]
    fn rerank_keeps_zero_initial_alternative_segmentation_word() {
        // shu'juan'quan 最少 3 音节，但 shu'ju'an'quan 是合法 4 音节重切，数据安全不得被长度治理删掉。
        let (w, _) = run(
            "shu'juan'quan",
            &["数据安全", "书卷全", "书卷", "数据"],
            &[0, 0, 0, 0],
            &[],
        );
        assert_eq!(w[0], "数据安全");
        assert!(w.iter().any(|x| x == "书卷全"));
    }

    #[test]
    fn rerank_keeps_zero_initial_four_syllable_word_yue() {
        let (w, _) = run(
            "yue'zhi'fu",
            &["余额支付", "月支付", "月之父"],
            &[0, 0, 0],
            &[],
        );
        assert_eq!(w[0], "余额支付");
    }

    #[test]
    fn rerank_corrects_repeated_letter_typo() {
        let (w, s) = run("zhong'guoo", &["中规局", "中国"], &[0, 1], &[]);
        assert_eq!(w, vec!["中国", "中规局"]);
        assert_eq!(s, vec![1, 0]);
    }

    #[test]
    fn keeps_common_reduplicated_interjections_and_filters_pure_filler() {
        let (w, s) = run("ha'ha'ha", &["哈哈哈", "啊啊啊", "哦哦哦"], &[0, 0, 0], &[]);
        assert_eq!(w[0], "哈哈哈");
        assert_eq!(s[0], 0);
        assert!(!w.iter().any(|x| x == "啊啊啊"));
        assert!(!w.iter().any(|x| x == "哦哦哦"));
    }

    #[test]
    fn rerank_tidies_noisy_completion_bucket() {
        // COMPLETION 来源标签由引擎 classify_candidate 分类为 7，这里直接用常量避免魔数。
        let (w, s) = run(
            "ni'hao",
            &[
                "你好", "拟好", "你好像", "你好漂亮", "你好骚啊", "你好你好",
                "你好我好", "你好我好大家好", "你好好学", "你好好学习", "你好李焕英",
            ],
            &[0, 0, COMPLETION, COMPLETION, COMPLETION, COMPLETION, COMPLETION, COMPLETION, COMPLETION, COMPLETION, COMPLETION],
            &[],
        );
        assert_eq!(w[0], "你好");
        assert_eq!(s[0], 0);
        for noisy in ["你好骚啊", "你好你好", "你好我好", "你好我好大家好", "你好好学", "你好好学习", "你好李焕英"] {
            assert!(!w.iter().any(|x| x == noisy), "补全噪声 {noisy} 应被剔除: {w:?}");
        }
        for good in ["拟好", "你好像", "你好漂亮"] {
            assert!(w.iter().any(|x| x == good), "常用候选 {good} 应保留: {w:?}");
        }
        assert_eq!(s.iter().filter(|&&x| x == COMPLETION).count(), 2);
    }

    #[test]
    fn rerank_drops_duplicate_candidates() {
        let (w, s) = run("ni'hao", &["你好", "你好", "拟好"], &[0, 1, 2], &[]);
        assert_eq!(w, vec!["你好", "拟好"]);
        assert_eq!(s, vec![0, 2]);
    }

    #[test]
    fn rerank_keeps_input_for_mixed_english_tail() {
        let (w, _) = run("woyaowifi", &["我要", "窝腰"], &[0, 1], &[]);
        assert_eq!(w, vec!["我要", "窝腰"]);
    }

    #[test]
    fn rerank_promotes_exact_ascii_match_keeping_case() {
        let (w, _) = run("ai", &["AI"], &[0], &[]);
        assert_eq!(w[0], "AI");
    }

    #[test]
    fn adjacent_boundary_repeat_letters_do_not_hijack_exact_dictionary_word() {
        // niannianyouyu 合法切分有 4/5/6 音节；超过合法音节数的 7 字噪声必须被删掉，
        // 不能因为 nn 边界重复把更长句抬到「年年有余」前面。
        let (w, s) = run(
            "niannianyouyu",
            &["念你按由于的吧", "年年有余", "念念有词"],
            &[0, 0, 0],
            &[],
        );
        assert_eq!(w[0], "年年有余");
        assert_eq!(s[0], 0);
        assert!(!w.iter().any(|x| x == "念你按由于的吧"));
    }

    #[test]
    fn quota_keeps_primary_and_moves_overflow_candidates_to_tail() {
        let mut words: Vec<String> = vec![
            "纠1", "纠2", "纠3", "纠4", "纠5", "混1", "混2", "混3", "混4", "混5", "精确",
        ]
        .into_iter()
        .map(String::from)
        .collect();
        let mut src = vec![3, 3, 3, 3, 3, 4, 4, 4, 4, 4, 0];
        assert!(enforce_quota(&mut words, &mut src));
        assert_eq!(words.first().map(String::as_str), Some("精确"));
        assert_eq!(src[0], 0);
        // 超出配额的纠错/混输候选稳定移到全表尾部，不丢候选。
        assert_eq!(words.last().map(String::as_str), Some("混5"));
        assert_eq!(src[10], 4);
        assert_eq!(src.iter().filter(|&&x| x == 3).count(), 5);
        assert_eq!(src.iter().filter(|&&x| x == 4).count(), 5);
    }

    #[test]
    fn ln_gamma_matches_known_values_and_user_evidence_is_monotone() {
        assert!((super::ln_gamma(0.5) - 0.572_364_942_924_700_1).abs() < 1e-9);
        assert!(super::ln_gamma(1.0).abs() < 1e-9);
        assert!(super::ln_gamma(2.0).abs() < 1e-9);
        assert!((super::ln_gamma(5.0) - 24f64.ln()).abs() < 1e-9);

        assert_eq!(super::user_evidence_bonus(0.1, 0.0), 0.0);
        let one_click = super::user_evidence_bonus(0.1, 1.0);
        assert!((one_click - super::user_boost(1)).abs() < 1e-12);
        let rare_two = super::user_evidence_bonus(0.001, 2.0);
        let common_two = super::user_evidence_bonus(0.4, 2.0);
        assert!(rare_two > common_two, "稀有词重复选择的证据应强于本来高频词: {rare_two} vs {common_two}");
        assert!(super::user_evidence_bonus(0.001, 3.0) > rare_two);
        let capped = super::user_evidence_bonus(1e-12, 50.0);
        assert!(capped <= super::USER_BOOST_MAX + super::USER_EVIDENCE_MAX + 1e-9);
        // 衰减略低于 2.0 时证据必须连续（不能因 1e-9 的衰减丢掉贝叶斯项）；
        // 恰好 1 次时似然比为 0，与有界增益一致。
        let decayed_two = super::user_evidence_bonus(0.001, 1.999);
        assert!((decayed_two - rare_two).abs() < 0.02, "2 次附近应连续: {decayed_two} vs {rare_two}");
        assert!(decayed_two > common_two);
        assert!((super::user_evidence_bonus(0.4, 1.0) - super::user_boost(1)).abs() < 1e-12);
    }
}
