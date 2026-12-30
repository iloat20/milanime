//! 拼音纠错变体生成与加权编辑代价模型（参考青简 correction 的「一处编辑 + 代价排序」思路独立实现）。
//!
//! 输入是当前预编辑串（字母与可选撇号）；只有完整拼音不合法，或属于末尾重复字母 / 同音节数相邻换位
//! 两类可恢复笔误时，才生成一处编辑变体。变体按启发式代价与加权编辑距离排序，最多 8 条；
//! 真正的候选选择仍由 `engine::probe_corrections` 用词典词频与上下文裁决。

use std::collections::HashSet;

include!("correction_common_keys.rs");

pub const MAX_VARIANTS: usize = 24;
pub const MIN_LETTERS: usize = 4;
pub const MAX_LETTERS: usize = 24;

/// 宿主纠错规则位与引擎 `SessionOptions::autocorrect_types` 共用同一组位移定义。
///
/// 注意“删/插”的命名方向相反：宿主 `RULE_DELETION` 指从用户输入里删掉一个多打的字母
/// （修复多打），对应引擎 `INSERTION` 位（引擎按“正确音节被多按了一个键”生成错误串）；
/// 宿主 `RULE_INSERTION` 指给用户输入补进一个漏打的字母（修复漏打），对应引擎 `DELETION` 位
/// （引擎按“正确音节少了一个字母”生成错误串）。直接复用引擎常量，避免两处规则位漂移。
pub const RULE_TRANSPOSITION: u32 = msime_engine::autocorrect_type::TRANSPOSITION;
pub const RULE_NEIGHBOR: u32 = msime_engine::autocorrect_type::NEIGHBOR;
pub const RULE_DELETION: u32 = msime_engine::autocorrect_type::INSERTION;
pub const RULE_INSERTION: u32 = msime_engine::autocorrect_type::DELETION;
/// 模糊音只在宿主变体生成器里单独扩写，引擎没有对应的 autocorrect 位，保留宿主的独立位。
pub const RULE_FUZZY: u32 = 1 << 4;
pub const RULE_ALL: u32 =
    RULE_TRANSPOSITION | RULE_NEIGHBOR | RULE_DELETION | RULE_INSERTION | RULE_FUZZY;

/// 把引擎会话的 `autocorrect_types` 掩码映射成宿主纠错规则位（不含模糊位）。
/// 四个位按语义一一映射，其中删/插位按上文说明互换。
pub fn rules_from_engine_mask(engine_mask: u32) -> u32 {
    use msime_engine::autocorrect_type as engine;
    let mut rules = 0u32;
    if engine_mask & engine::TRANSPOSITION != 0 {
        rules |= RULE_TRANSPOSITION;
    }
    if engine_mask & engine::NEIGHBOR != 0 {
        rules |= RULE_NEIGHBOR;
    }
    if engine_mask & engine::INSERTION != 0 {
        rules |= RULE_DELETION;
    }
    if engine_mask & engine::DELETION != 0 {
        rules |= RULE_INSERTION;
    }
    rules
}

const INSERT_LETTERS: &str = "aeiounhg";
const INITIALS: &str = "bpmfdtnlgkhjqxrzcsyw";

const FUZZY_MULTI: &[(&str, &str)] = &[
    ("zh", "z"), ("ch", "c"), ("sh", "s"),
    ("iang", "ian"), ("uang", "uan"), ("ang", "an"),
    ("eng", "en"), ("ing", "in"), ("ong", "un"),
];
// v0.9.228 起取消 n/l 模糊音，v0.9.229 起取消 f/h；保留 r/l。
const FUZZY_SINGLE: &[(char, char)] = &[('r', 'l')];

/// 高频词表召回用的无分配加权编辑距离（纯 ASCII，不含邻键/模糊特判）。
/// 与 `edit_distance` 的替换/删/插/换位代价一致，只用于 6000 词键粗筛，避免每格临时分配。
fn plain_edit_distance(a: &str, b: &str) -> f32 {
    const SUB: f32 = 1.0;
    const DEL: f32 = 0.6;
    const INS: f32 = 0.7;
    const TRANS: f32 = 0.4;
    let a = a.as_bytes();
    let b = b.as_bytes();
    let (n, m) = (a.len(), b.len());
    if n > 15 || m > 15 {
        return f32::INFINITY;
    }
    let mut dp = [[0.0f32; 16]; 16];
    for i in 0..=n { dp[i][0] = i as f32 * DEL; }
    for j in 0..=m { dp[0][j] = j as f32 * INS; }
    for i in 1..=n {
        for j in 1..=m {
            let x = a[i - 1];
            let y = b[j - 1];
            let subst = if x == y { 0.0 } else { SUB };
            let mut best = dp[i - 1][j - 1] + subst;
            best = best.min(dp[i - 1][j] + DEL);
            best = best.min(dp[i][j - 1] + INS);
            if i >= 2 && j >= 2 && x == b[j - 2] && a[i - 2] == y {
                best = best.min(dp[i - 2][j - 2] + TRANS);
            }
            dp[i][j] = best;
        }
    }
    dp[n][m]
}

fn is_valid(raw: &str) -> bool {
    msime_engine::is_complete_pinyin_input(raw)
}

/// 完整拼音的最少音节数；不合法返回 None。用于相邻换位只接受音节数不变的候选。
fn syllable_count(raw: &str) -> Option<usize> {
    if raw.is_empty() || !raw.bytes().all(|b| b.is_ascii_lowercase()) {
        return None;
    }
    let n = raw.len();
    let mut dp = vec![usize::MAX / 4; n + 1];
    dp[0] = 0;
    for i in 0..n {
        if dp[i] >= usize::MAX / 4 { continue; }
        for len in 1..=6.min(n - i) {
            let piece = &raw[i..i + len];
            if crate::engine::pinyin_syllables().binary_search(&piece).is_ok()
                && dp[i] + 1 < dp[i + len]
            {
                dp[i + len] = dp[i] + 1;
            }
        }
    }
    (dp[n] < usize::MAX / 4).then_some(dp[n])
}

/// 标准 QWERTY 字母坐标（行偏移 0 / 0.5 / 1.0），用于几何邻键。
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

fn neighbor_letters(c: char) -> Vec<char> {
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
    out.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal));
    out.into_iter().map(|(_, ch)| ch).collect()
}

fn single_fuzzy_cost(a: char, b: char) -> f32 {
    for &(x, y) in FUZZY_SINGLE {
        if (a == x && b == y) || (a == y && b == x) { return 0.3; }
    }
    1.0
}

/// 加权编辑距离：模糊音 0.2~0.3，邻键 0.45，换位 0.4，删 0.6，插 0.7，普通替换 1.0。
pub fn edit_distance(typed: &str, candidate: &str, rules: u32) -> f32 {
    const INF: f32 = 1e9;
    const COST_SUBSTITUTE: f32 = 1.0;
    const COST_NEIGHBOR: f32 = 0.45;
    const COST_TRANSPOSE: f32 = 0.4;
    const COST_DELETE: f32 = 0.6;
    const COST_INSERT: f32 = 0.7;
    let a: Vec<char> = typed.chars().collect();
    let b: Vec<char> = candidate.chars().collect();
    let (n, m) = (a.len(), b.len());
    if n == 0 {
        return if rules & RULE_INSERTION != 0 { m as f32 * COST_INSERT } else if m == 0 { 0.0 } else { INF };
    }
    if m == 0 {
        return if rules & RULE_DELETION != 0 { n as f32 * COST_DELETE } else { INF };
    }
    let w = m + 1;
    let mut dp = vec![INF; (n + 1) * w];
    dp[0] = 0.0;
    for j in 1..=m {
        if rules & RULE_INSERTION != 0 { dp[j] = j as f32 * COST_INSERT; }
    }
    for i in 1..=n {
        let row = i * w;
        let prev = (i - 1) * w;
        if rules & RULE_DELETION != 0 { dp[row] = i as f32 * COST_DELETE; }
        for j in 1..=m {
            let (x, y) = (a[i - 1], b[j - 1]);
            let subst = if x == y {
                0.0
            } else {
                let mut c = COST_SUBSTITUTE;
                if rules & RULE_FUZZY != 0 {
                    let f = single_fuzzy_cost(x, y);
                    if f < c { c = f; }
                }
                if rules & RULE_NEIGHBOR != 0 && neighbor_letters(x).contains(&y) {
                    c = c.min(COST_NEIGHBOR);
                }
                c
            };
            let mut best = dp[prev + j - 1] + subst;
            if rules & RULE_DELETION != 0 {
                best = best.min(dp[prev + j] + COST_DELETE);
            }
            if rules & RULE_INSERTION != 0 {
                best = best.min(dp[row + j - 1] + COST_INSERT);
            }
            if rules & RULE_TRANSPOSITION != 0 && i >= 2 && j >= 2 && x == b[j - 2] && a[i - 2] == y {
                best = best.min(dp[(i - 2) * w + (j - 2)] + COST_TRANSPOSE);
            }
            if rules & RULE_FUZZY != 0 {
                for &(p, q) in FUZZY_MULTI {
                    for (left, right) in [(p, q), (q, p)] {
                        let lc: Vec<char> = left.chars().collect();
                        let rc: Vec<char> = right.chars().collect();
                        if i >= lc.len() && j >= rc.len()
                            && a[i - lc.len()..i] == lc[..]
                            && b[j - rc.len()..j] == rc[..]
                        {
                            let cost = match left {
                                "zh" | "ch" | "sh" => 0.3,
                                "un" | "ong" => 0.25,
                                _ => 0.2,
                            };
                            best = best.min(dp[(i - lc.len()) * w + (j - rc.len())] + cost);
                        }
                    }
                }
            }
            dp[row + j] = best;
        }
    }
    dp[n * w + m]
}

fn valid_variant(candidate: &str, raw: &str) -> bool {
    candidate.len() >= 2 && candidate != raw && candidate.bytes().all(|b| b.is_ascii_lowercase()) && is_valid(candidate)
}

fn offer(
    ranked: &mut Vec<(String, u32)>,
    seen: &mut HashSet<String>,
    raw: &str,
    candidate: String,
    cost: u32,
) {
    if valid_variant(&candidate, raw) && seen.insert(candidate.clone()) {
        ranked.push((candidate, cost));
    }
}

fn apply_fuzzy_multi(s: &str, raw: &str, cost: u32, ranked: &mut Vec<(String, u32)>, seen: &mut HashSet<String>) {
    for &(a, b) in FUZZY_MULTI {
        for (left, right) in [(a, b), (b, a)] {
            let mut start = 0;
            while let Some(pos) = s[start..].find(left) {
                let i = start + pos;
                let mut cand = String::with_capacity(s.len() + right.len());
                cand.push_str(&s[..i]);
                cand.push_str(right);
                cand.push_str(&s[i + left.len()..]);
                offer(ranked, seen, raw, cand, cost);
                start = i + 1;
                if start >= s.len() { break; }
            }
        }
    }
}

fn apply_fuzzy_single(s: &str, raw: &str, cost: u32, ranked: &mut Vec<(String, u32)>, seen: &mut HashSet<String>) {
    let chars: Vec<char> = s.chars().collect();
    for &(a, b) in FUZZY_SINGLE {
        for (left, right) in [(a, b), (b, a)] {
            for i in 0..chars.len() {
                if chars[i] == left {
                    let mut cand: String = chars[..i].iter().collect();
                    cand.push(right);
                    cand.extend(chars[i + 1..].iter());
                    offer(ranked, seen, raw, cand, cost);
                }
            }
        }
    }
}

/// 只修复供应商切分出的无效片段，合法音节一律原样保留；避免把 guo 之类正常音节改成 gou。
/// 单字母声母片段按「换一个声母 / 补成两字母音节」尝试，如 zhon'n'guo → zhong'guo、pen'd'you → peng'you。
fn repair_invalid_segments(
    segments: &[String],
    raw: &str,
    rules: u32,
    ranked: &mut Vec<(String, u32)>,
    seen: &mut HashSet<String>,
) {
    if segments.len() < 2 {
        return;
    }
    let replace_segment = |idx: usize, alt: &str, cost: u32, ranked: &mut Vec<(String, u32)>, seen: &mut HashSet<String>| {
        let mut cand = String::with_capacity(raw.len() + alt.len());
        for (j, seg) in segments.iter().enumerate() {
            if j > 0 {
                // 拼接后不保留撇号，候选串始终是纯字母，与 raw 口径一致。
            }
            cand.push_str(if j == idx { alt } else { seg.as_str() });
        }
        offer(ranked, seen, raw, cand, cost);
    };
    for (idx, seg) in segments.iter().enumerate() {
        // 合法音节永远不碰：guo/you/xie 等被误当错拼改掉，是 zhonnguo→zhongnuo 的根因。
        if is_valid(seg) {
            continue;
        }
        if rules & RULE_DELETION != 0 {
            // 跨片段多打字母：无效片段旁边是合法片段时，尝试删掉相邻片段首/尾字母后重拼，
            // 修复 nih'kao → nihao 这类错误切分（原逻辑只在片段内部删字，永远找不到跨边界的多余字母）。
            if idx + 1 < segments.len() && !segments[idx + 1].is_empty() {
                let next = &segments[idx + 1];
                let mut cand = String::with_capacity(raw.len());
                for (j, s) in segments.iter().enumerate() {
                    if j == idx {
                        cand.push_str(s);
                        cand.push_str(&next[1..]);
                    } else if j != idx + 1 {
                        cand.push_str(s);
                    }
                }
                offer(ranked, seen, raw, cand, 2);
            }
            if idx > 0 && !segments[idx - 1].is_empty() {
                let prev = &segments[idx - 1];
                let mut cand = String::with_capacity(raw.len());
                for (j, s) in segments.iter().enumerate() {
                    if j == idx - 1 {
                        let keep = prev.len().saturating_sub(1);
                        cand.push_str(&prev[..keep]);
                        cand.push_str(s);
                    } else if j != idx {
                        cand.push_str(s);
                    }
                }
                offer(ranked, seen, raw, cand, 2);
            }
        }
        if seg.len() == 1 {
            if rules & RULE_NEIGHBOR != 0 {
                let b = seg.as_bytes()[0];
                for ch in b'a'..=b'z' {
                    if ch == b {
                        continue;
                    }
                    replace_segment(idx, &(ch as char).to_string(), 2, ranked, seen);
                }
            }
            if rules & RULE_INSERTION != 0 {
                for ch in INSERT_LETTERS.chars() {
                    for pos in 0..=1usize {
                        let mut alt = String::with_capacity(2);
                        if pos == 0 {
                            alt.push(ch);
                            alt.push_str(seg);
                        } else {
                            alt.push_str(seg);
                            alt.push(ch);
                        }
                        replace_segment(idx, &alt, 3, ranked, seen);
                    }
                }
            }
            continue;
        }
        let chars: Vec<char> = seg.chars().collect();
        if rules & RULE_TRANSPOSITION != 0 {
            for i in 0..chars.len().saturating_sub(1) {
                if chars[i] == chars[i + 1] {
                    continue;
                }
                let mut alt = chars.clone();
                alt.swap(i, i + 1);
                let alt: String = alt.into_iter().collect();
                if is_valid(&alt) {
                    replace_segment(idx, &alt, 2, ranked, seen);
                }
            }
        }
        if rules & RULE_DELETION != 0 {
            for i in 0..chars.len() {
                let alt: String = chars
                    .iter()
                    .enumerate()
                    .filter(|(j, _)| *j != i)
                    .map(|(_, c)| *c)
                    .collect();
                if is_valid(&alt) {
                    replace_segment(idx, &alt, 2, ranked, seen);
                }
            }
        }
        if rules & RULE_NEIGHBOR != 0 {
            for i in 0..chars.len() {
                for ch in b'a'..=b'z' {
                    if ch == chars[i] as u8 {
                        continue;
                    }
                    let mut alt = chars.clone();
                    alt[i] = ch as char;
                    let alt: String = alt.into_iter().collect();
                    if is_valid(&alt) {
                        replace_segment(idx, &alt, 3, ranked, seen);
                    }
                    if rules & RULE_INSERTION == 0 {
                        continue;
                    }
                }
            }
        }
        if rules & RULE_INSERTION != 0 {
            for i in 0..=chars.len() {
                for ch in INSERT_LETTERS.chars() {
                    let mut alt = String::with_capacity(seg.len() + 1);
                    alt.extend(chars[..i].iter());
                    alt.push(ch);
                    alt.extend(chars[i..].iter());
                    if is_valid(&alt) {
                        replace_segment(idx, &alt, 4, ranked, seen);
                    }
                }
            }
        }
    }
}

/// 从预编辑串生成按代价排序的纠错候选串（最多 8 条）。
pub fn generate_variants(preedit: &str, rules: u32) -> Vec<String> {
    if preedit.is_empty() { return Vec::new(); }
    let lower = preedit.to_ascii_lowercase();
    let mut raw = String::with_capacity(lower.len());
    let mut has_separator = false;
    for ch in lower.chars() {
        match ch {
            'a'..='z' => raw.push(ch),
            '\'' => has_separator = true,
            _ => return Vec::new(),
        }
    }
    if raw.len() < 3 || raw.len() > MAX_LETTERS { return Vec::new(); }
    let segments: Vec<String> = if has_separator {
        lower.split('\'').filter(|s| !s.is_empty()).map(str::to_owned).collect()
    } else {
        vec![raw.clone()]
    };
    if has_separator && segments.len() > 1
        && segments.iter().all(|s| s.len() == 1 && s.chars().all(|c| INITIALS.contains(c)))
    {
        return Vec::new();
    }

    let mut ranked: Vec<(String, u32)> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    if is_valid(&raw) {
        // 正常完整拼音只允许两类可恢复笔误：末尾重复字母删一、6+ 字母同音节数相邻换位。
        if rules & RULE_DELETION != 0 && raw.len() >= 4 {
            let b = raw.as_bytes();
            if b[b.len() - 1] == b[b.len() - 2] {
                let cand = raw[..raw.len() - 1].to_owned();
                if is_valid(&cand) { offer(&mut ranked, &mut seen, &raw, cand, 1); }
            }
        }
        if rules & RULE_TRANSPOSITION != 0 && raw.len() >= 6 {
            if let Some(raw_count) = syllable_count(&raw) {
                let bytes = raw.as_bytes();
                for i in 0..bytes.len() - 1 {
                    if bytes[i] == bytes[i + 1] { continue; }
                    let mut cand = raw.clone();
                    cand.replace_range(i..i + 2, &format!("{}{}", bytes[i + 1] as char, bytes[i] as char));
                    if syllable_count(&cand) == Some(raw_count) || is_valid(&cand) {
                        offer(&mut ranked, &mut seen, &raw, cand, 4);
                    }
                }
            }
        }
        ranked.sort_by_key(|(_, cost)| *cost);
        return ranked.into_iter().take(MAX_VARIANTS).map(|(s, _)| s).collect();
    }

    let n = raw.len();
    let bytes = raw.as_bytes();
    if has_separator && segments.len() > 1 {
        repair_invalid_segments(&segments, &raw, rules, &mut ranked, &mut seen);
    }
    if rules & RULE_FUZZY != 0 {
        apply_fuzzy_multi(&raw, &raw, 2, &mut ranked, &mut seen);
        apply_fuzzy_single(&raw, &raw, 2, &mut ranked, &mut seen);
    }
    if rules & RULE_TRANSPOSITION != 0 {
        for i in 0..n.saturating_sub(1) {
            if bytes[i] == bytes[i + 1] { continue; }
            let mut cand = raw.clone();
            cand.replace_range(i..i + 2, &format!("{}{}", bytes[i + 1] as char, bytes[i] as char));
            offer(&mut ranked, &mut seen, &raw, cand, 4);
        }
    }
    if rules & RULE_DELETION != 0 {
        for i in 0..n {
            let mut cand = raw.clone();
            cand.replace_range(i..i + 1, "");
            offer(&mut ranked, &mut seen, &raw, cand, 5);
        }
    }
    if rules & RULE_NEIGHBOR != 0 {
        for i in 0..n {
            for alt in neighbor_letters(bytes[i] as char) {
                let mut cand = raw.clone();
                cand.replace_range(i..i + 1, &alt.to_string());
                offer(&mut ranked, &mut seen, &raw, cand, 6);
            }
        }
    }
    if rules & RULE_INSERTION != 0 {
        for i in 0..=n {
            for ch in INSERT_LETTERS.chars() {
                let mut cand = raw.clone();
                cand.insert(i, ch);
                offer(&mut ranked, &mut seen, &raw, cand, 8);
            }
        }
    }
    // 一处编辑候选先按原规则排满前 8 席，保证 nihao/xiexie 等既有修复不被高频表挤掉。
    ranked.sort_by(|a, b| {
        a.1.cmp(&b.1)
            .then_with(|| edit_distance(&raw, &a.0, rules)
                .partial_cmp(&edit_distance(&raw, &b.0, rules))
                .unwrap_or(std::cmp::Ordering::Equal))
    });
    ranked.truncate(8);
    // v0.9.245：高频词表两处编辑召回。短非法串（如 niko）的一处编辑候选常被
    // nikao/nikou 等低权同码串占满，而目标「你好」(nihao) 需要替换+补漏两个编辑；
    // 直接用离线高频词键表按加权编辑距离召回（≤1.8），不枚举数百万组合。
    if rules & (RULE_TRANSPOSITION | RULE_NEIGHBOR | RULE_DELETION | RULE_INSERTION) != 0
        && raw.len() >= 3
        && raw.len() <= 12
    {
        let mut extra: Vec<(String, u32, f32)> = Vec::new();
        let mut extra_seen: HashSet<String> = ranked.iter().map(|(s, _)| s.clone()).collect();
        for &key in COMMON_TYPING_KEYS {
            if key.len() + 2 < raw.len() || key.len() > raw.len() + 2 {
                continue;
            }
            if extra_seen.contains(key) {
                continue;
            }
            let d = plain_edit_distance(&raw, key);
            if d > 0.0 && d <= 1.8 {
                extra_seen.insert(key.to_owned());
                extra.push((key.to_owned(), (5.0 + d).round() as u32, d));
            }
        }
        extra.sort_by(|a, b| {
            a.1.cmp(&b.1)
                .then_with(|| a.2.partial_cmp(&b.2).unwrap_or(std::cmp::Ordering::Equal))
        });
        for (s, cost, _) in extra {
            if ranked.len() >= MAX_VARIANTS { break; }
            ranked.push((s, cost));
        }
    }
    let _ = seen;
    ranked.truncate(MAX_VARIANTS);
    ranked.into_iter().map(|(s, _)| s).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_expected_one_edit_variants() {
        assert!(generate_variants("nihkao", RULE_ALL).iter().any(|v| v == "nihao"));
        assert!(generate_variants("nih'kao", RULE_ALL).iter().any(|v| v == "nihao"),
            "跨片段删字应修复 nih'kao → nihao: {:?}", generate_variants("nih'kao", RULE_ALL));
        assert!(generate_variants("nihoa", RULE_ALL).iter().any(|v| v == "nihao"));
        assert!(generate_variants("xiexe", RULE_ALL).iter().any(|v| v == "xiexie"));
        assert!(generate_variants("zhonggou", RULE_ALL).iter().any(|v| v == "zhongguo"));
        assert!(generate_variants("jintiantianqizhenhaoo", RULE_ALL).iter().any(|v| v == "jintiantianqizhenhao"));
        let nv = generate_variants("niko", RULE_ALL);
        eprintln!("NIKO VARIANTS({}): {:?}", nv.len(), nv);
        assert!(nv.iter().any(|v| v == "nihao"), "两处编辑短串 niko → nihao: {:?}", nv);
    }

    #[test]
    fn repairs_invalid_segments_without_touching_valid_syllables() {
        // 单字母声母片段的整键替换：n→g、d→g 必须进入变体，且合法音节 guo/you 不被改动。
        let zhonnguo = generate_variants("zhon'n'guo", RULE_ALL);
        assert!(zhonnguo.iter().any(|v| v == "zhongguo"), "zhonnguo variants: {zhonnguo:?}");
        assert!(!zhonnguo.iter().any(|v| v == "zhonggou"), "合法 guo 不应被改成 gou");
        let pendyou = generate_variants("pen'd'you", RULE_ALL);
        assert!(pendyou.iter().any(|v| v == "pengyou"), "pendyou variants: {pendyou:?}");
        // 无效片段本身的一处编辑：guu→guo、aii→ai。
        let zhongguu = generate_variants("zhong'guu", RULE_ALL);
        assert!(zhongguu.iter().any(|v| v == "zhongguo"), "zhongguu variants: {zhongguu:?}");
        let woaiini = generate_variants("wo'aii'ni", RULE_ALL);
        assert!(woaiini.iter().any(|v| v == "woaini"), "woaiini variants: {woaiini:?}");
    }

    #[test]
    fn host_rule_bits_share_engine_autocorrect_mask() {
        use msime_engine::autocorrect_type as engine;
        assert_eq!(rules_from_engine_mask(engine::TRANSPOSITION), RULE_TRANSPOSITION);
        assert_eq!(rules_from_engine_mask(engine::NEIGHBOR), RULE_NEIGHBOR);
        // 引擎 DELETION（正确音节少一字母）→ 宿主补字母；引擎 INSERTION（错误串多一字母）→ 宿主删字母。
        assert_eq!(rules_from_engine_mask(engine::DELETION), RULE_INSERTION);
        assert_eq!(rules_from_engine_mask(engine::INSERTION), RULE_DELETION);
        assert_eq!(
            rules_from_engine_mask(engine::TRANSPOSITION | engine::NEIGHBOR | engine::DELETION | engine::INSERTION),
            RULE_TRANSPOSITION | RULE_NEIGHBOR | RULE_DELETION | RULE_INSERTION
        );
        assert!(generate_variants("shng", rules_from_engine_mask(engine::DELETION)).iter().any(|v| v == "shang"));
        assert!(generate_variants("shangg", rules_from_engine_mask(engine::INSERTION)).iter().any(|v| v == "shang"));
    }

    #[test]
    fn clean_pinyin_has_no_variants_and_rules_respected() {
        assert!(generate_variants("nihao", RULE_ALL).is_empty());
        let no_transpose = generate_variants("zhonggou", RULE_TRANSPOSITION & !RULE_TRANSPOSITION);
        assert!(no_transpose.is_empty());
        assert!(edit_distance("nihkao", "nihao", RULE_ALL) < 1.0);
        assert!(edit_distance("nihao", "nihao", RULE_ALL) == 0.0);
    }
}
