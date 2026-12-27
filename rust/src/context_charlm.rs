//! v0.9.192–v0.9.222：轻量字符 bigram 上下文语言模型（纯 CLM1 资产，只读加载）。
//!
//! 数据来自文章级 train 划分的中文维基语料，仅作为上下文重排器的二级回退特征：
//! 不生成候选、不改拼音召回；运行时不引入神经网络或在线服务。
//! v0.9.222 起移除 WFQ1 词频尾段：不再加载或叠加维基语料词频先验，只保留字符 bigram 与 unigram。
//! 资产格式与构建器见 `tools/lexicon/build_context_charlm.py`。

use std::path::Path;

const MAGIC: &[u8; 4] = b"CLM1";
const VERSION: u32 = 1;
const HEADER_SIZE: usize = 48;
const CTX_RECORD: usize = 16;
const ENTRY_RECORD: usize = 8;
const UNI_RECORD: usize = 8;
/// 上下文尾部最多保留 4 个汉字（与离线评估口径一致）。
pub const CONTEXT_TAIL_CHARS: usize = 4;
const MAX_ASSET_BYTES: u64 = 16 * 1024 * 1024;
const ALPHA: f64 = 0.2;
const UNIGRAM_SMOOTH: f64 = 0.5;
const MISSING_DISCOUNT: f64 = 0.35;
const UNIGRAM_MIX: f64 = 0.1;

#[derive(Debug, Clone)]
pub struct CharLm {
    data: Vec<u8>,
    ctx_count: usize,
    entry_count: usize,
    uni_count: usize,
    ctx_off: usize,
    entry_off: usize,
    uni_off: usize,
    unigram_total: f64,
}

impl CharLm {
    pub fn load(path: &Path) -> Option<Self> {
        let meta = std::fs::metadata(path).ok()?;
        if !meta.is_file() || meta.len() < HEADER_SIZE as u64 || meta.len() > MAX_ASSET_BYTES {
            return None;
        }
        let data = std::fs::read(path).ok()?;
        Self::from_bytes(data)
    }

    pub fn from_bytes(data: Vec<u8>) -> Option<Self> {
        if data.len() < HEADER_SIZE || &data[0..4] != MAGIC {
            return None;
        }
        let u32_at = |off: usize| -> Option<u32> {
            Some(u32::from_le_bytes(data.get(off..off + 4)?.try_into().ok()?))
        };
        if u32_at(4)? != VERSION {
            return None;
        }
        let ctx_count = u32_at(8)? as usize;
        let entry_count = u32_at(12)? as usize;
        let uni_count = u32_at(16)? as usize;
        let ctx_off = u32_at(20)? as usize;
        let ctx_size = u32_at(24)? as usize;
        let entry_off = u32_at(28)? as usize;
        let entry_size = u32_at(32)? as usize;
        let uni_off = u32_at(36)? as usize;
        let uni_size = u32_at(40)? as usize;
        let unigram_total = u32_at(44)? as f64;
        if ctx_size != ctx_count.checked_mul(CTX_RECORD)?
            || entry_size != entry_count.checked_mul(ENTRY_RECORD)?
            || uni_size != uni_count.checked_mul(UNI_RECORD)?
            || ctx_off != HEADER_SIZE
            || entry_off.checked_add(entry_size)? != uni_off
            || entry_off.checked_add(entry_size)? > data.len()
            || unigram_total <= 0.0
        {
            return None;
        }
        let uni_end = uni_off.checked_add(uni_size)?;
        // v0.9.222：纯 CLM1 资产必须恰好结束于 unigram 段；旧 WFQ1 词频尾段不再接受。
        if uni_end != data.len() {
            return None;
        }
        let cps = |base: usize, n: usize, stride: usize| -> Option<Vec<u32>> {
            let mut out = Vec::with_capacity(n);
            for i in 0..n {
                let p = base + i * stride;
                out.push(u32::from_le_bytes(data.get(p..p + 4)?.try_into().ok()?));
            }
            Some(out)
        };
        // 只校验排序与边界，损坏资产直接禁用该层，不影响主候选管线。
        let ctx_cps = cps(ctx_off, ctx_count, CTX_RECORD)?;
        if ctx_cps.windows(2).any(|w| w[0] >= w[1]) {
            return None;
        }
        for i in 0..ctx_count {
            let p = ctx_off + i * CTX_RECORD;
            let start = u32::from_le_bytes(data.get(p + 4..p + 8)?.try_into().ok()?) as usize;
            let len = u16::from_le_bytes(data.get(p + 8..p + 10)?.try_into().ok()?) as usize;
            if len == 0 || start.checked_add(len)? > entry_count {
                return None;
            }
        }
        let uni_cps = cps(uni_off, uni_count, UNI_RECORD)?;
        if uni_cps.windows(2).any(|w| w[0] >= w[1]) {
            return None;
        }
        Some(Self {
            data,
            ctx_count,
            entry_count,
            uni_count,
            ctx_off,
            entry_off,
            uni_off,
            unigram_total,
        })
    }

    #[inline]
    fn u32_at(&self, off: usize) -> u32 {
        u32::from_le_bytes(self.data[off..off + 4].try_into().unwrap())
    }

    #[inline]
    fn u16_at(&self, off: usize) -> u16 {
        u16::from_le_bytes(self.data[off..off + 2].try_into().unwrap())
    }

    fn unigram_count(&self, ch: char) -> u32 {
        let target = ch as u32;
        let (mut lo, mut hi) = (0usize, self.uni_count);
        while lo < hi {
            let mid = (lo + hi) / 2;
            let cp = self.u32_at(self.uni_off + mid * UNI_RECORD);
            if cp == target {
                return self.u32_at(self.uni_off + mid * UNI_RECORD + 4);
            } else if cp < target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        0
    }

    /// 返回 (起始条目下标, 条目数, 该前字总计数)。
    fn context_record(&self, prev: char) -> Option<(usize, usize, u32)> {
        let target = prev as u32;
        let (mut lo, mut hi) = (0usize, self.ctx_count);
        while lo < hi {
            let mid = (lo + hi) / 2;
            let p = self.ctx_off + mid * CTX_RECORD;
            let cp = self.u32_at(p);
            if cp == target {
                let start = self.u32_at(p + 4) as usize;
                let len = self.u16_at(p + 8) as usize;
                let total = self.u32_at(p + 12);
                return Some((start.min(self.entry_count), len, total));
            } else if cp < target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        None
    }

    #[inline]
    fn unigram_prob(&self, ch: char) -> f64 {
        let vocab = self.uni_count.max(1) as f64;
        (self.unigram_count(ch) as f64 + UNIGRAM_SMOOTH)
            / (self.unigram_total + UNIGRAM_SMOOTH * vocab)
    }

    /// 单个字符在给定前字下的概率（bigram 平滑 + unigram 插值）。
    pub fn char_prob(&self, prev: Option<char>, ch: char) -> f64 {
        let pu = self.unigram_prob(ch);
        let p = match prev.and_then(|p| self.context_record(p)) {
            Some((start, len, total)) => {
                let mut count = 0u32;
                for i in 0..len {
                    let p = self.entry_off + (start + i) * ENTRY_RECORD;
                    if self.u32_at(p) == ch as u32 {
                        count = self.u32_at(p + 4);
                        break;
                    }
                }
                let vocab = self.uni_count.max(1) as f64;
                let mut pb = (count as f64 + ALPHA) / (total as f64 + ALPHA * vocab);
                if count == 0 {
                    pb *= MISSING_DISCOUNT;
                }
                (1.0 - UNIGRAM_MIX) * pb + UNIGRAM_MIX * pu
            }
            None => pu,
        };
        p.max(1e-12)
    }

    /// 前字 `prev` 是否直接观察到续字 `ch`（top-K 内计数 > 0）。
    /// 用于字符模型的门控：只让有真实字符 bigram 证据的候选参与跨词提升。
    pub fn observes(&self, prev: char, ch: char) -> bool {
        let Some((start, len, _)) = self.context_record(prev) else { return false; };
        for i in 0..len {
            let p = self.entry_off + (start + i) * ENTRY_RECORD;
            if self.u32_at(p) == ch as u32 {
                return self.u32_at(p + 4) > 0;
            }
        }
        false
    }

    /// 候选词在给定上下文尾部是否至少有一段字符 bigram 被语料 top-K 直接观察到。
    /// 用于门控：只有含真实观察到字符搭配的候选才允许被二级模型提升，避免在没有上下文证据时改写首选。
    pub fn has_observed_transition(&self, context: &str, word: &str) -> bool {
        let mut tail: [char; CONTEXT_TAIL_CHARS] = ['\0'; CONTEXT_TAIL_CHARS];
        let mut n = 0usize;
        for ch in context.chars().rev() {
            if !is_han(ch) {
                break;
            }
            tail[n] = ch;
            n += 1;
            if n == CONTEXT_TAIL_CHARS {
                break;
            }
        }
        let mut buf: [char; CONTEXT_TAIL_CHARS] = ['\0'; CONTEXT_TAIL_CHARS];
        for i in 0..n {
            buf[n - 1 - i] = tail[i];
        }
        let mut hist_len = n;
        for ch in word.chars() {
            if hist_len > 0 && self.observes(buf[hist_len - 1], ch) {
                return true;
            }
            if hist_len == CONTEXT_TAIL_CHARS {
                buf.copy_within(1.., 0);
                hist_len -= 1;
            }
            buf[hist_len] = ch;
            hist_len += 1;
        }
        false
    }

    /// 对候选词逐字打分（已上屏上下文只取尾部最多 4 个汉字）。
    pub fn score(&self, context: &str, word: &str) -> f64 {
        let mut tail: [char; CONTEXT_TAIL_CHARS] = ['\0'; CONTEXT_TAIL_CHARS];
        let mut n = 0usize;
        for ch in context.chars().rev() {
            if !is_han(ch) {
                break;
            }
            tail[n] = ch;
            n += 1;
            if n == CONTEXT_TAIL_CHARS {
                break;
            }
        }
        let mut buf: [char; CONTEXT_TAIL_CHARS] = ['\0'; CONTEXT_TAIL_CHARS];
        for i in 0..n {
            buf[n - 1 - i] = tail[i];
        }
        let mut hist_len = n;
        let mut sum = 0.0;
        for ch in word.chars() {
            let prev = if hist_len > 0 { Some(buf[hist_len - 1]) } else { None };
            sum += self.char_prob(prev, ch).ln();
            if hist_len == CONTEXT_TAIL_CHARS {
                buf.copy_within(1.., 0);
                hist_len -= 1;
            }
            buf[hist_len] = ch;
            hist_len += 1;
        }
        sum
    }
}

#[inline]
fn is_han(c: char) -> bool {
    ('\u{4E00}'..='\u{9FFF}').contains(&c)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tiny_asset() -> Vec<u8> {
        // 前字 '你': 好=8, 们=2；'好': 的=4；unigram: 你=10, 好=9, 们=2, 的=20
        let mut ctxs: Vec<(u32, Vec<(u32, u32)>, u32)> = vec![
            ('你' as u32, vec![('好' as u32, 8), ('们' as u32, 2)], 10),
            ('好' as u32, vec![('的' as u32, 4), ('好' as u32, 6)], 10),
        ];
        ctxs.sort_by_key(|x| x.0);
        let mut unis: Vec<(u32, u32)> = vec![
            ('你' as u32, 10),
            ('好' as u32, 9),
            ('们' as u32, 2),
            ('的' as u32, 20),
        ];
        unis.sort_by_key(|x| x.0);
        let entries: usize = ctxs.iter().map(|x| x.1.len()).sum();
        let ctx_off = HEADER_SIZE;
        let ctx_size = ctxs.len() * CTX_RECORD;
        let entry_off = ctx_off + ctx_size;
        let entry_size = entries * ENTRY_RECORD;
        let uni_off = entry_off + entry_size;
        let uni_size = unis.len() * UNI_RECORD;
        let mut out = Vec::new();
        out.extend_from_slice(MAGIC);
        for v in [
            VERSION,
            ctxs.len() as u32,
            entries as u32,
            unis.len() as u32,
            ctx_off as u32,
            ctx_size as u32,
            entry_off as u32,
            entry_size as u32,
            uni_off as u32,
            uni_size as u32,
            unis.iter().map(|x| x.1).sum::<u32>(),
        ] {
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
        out
    }

    #[test]
    fn charlm_scores_contextual_continuation_higher() {
        let lm = CharLm::from_bytes(tiny_asset()).expect("parse tiny CLM1");
        assert!(lm.char_prob(Some('你'), '好') > lm.char_prob(Some('你'), '们'));
        // 上下文「你好」后，候选「的」明显优于「的们」一类的背离 bigram 组合
        assert!(lm.score("你好", "的") > lm.score("你好", "们"));
        assert!(lm.score("你好", "们") < lm.score("你好", "的") - 2.0);
    }

    #[test]
    fn charlm_keeps_observed_transitions_and_rejects_legacy_wfq_trailer() {
        let lm = CharLm::from_bytes(tiny_asset()).expect("parse pure CLM1");
        // 你好→好 是观察到的高频 bigram；未登录词没有任何观察到的字符搭配。
        assert!(lm.has_observed_transition("你好", "好的"));
        assert!(!lm.has_observed_transition("你好", "未登录词"));
        // v0.9.222：旧 CLM1+WFQ1 尾段不再接受，避免运行时继续依赖维基词频先验。
        let mut legacy = tiny_asset();
        legacy.extend_from_slice(b"WFQ1");
        legacy.extend_from_slice(&1u32.to_le_bytes());
        assert!(CharLm::from_bytes(legacy).is_none());
    }

    #[test]
    fn charlm_rejects_corrupt_header_or_missing_magic() {
        let mut bad = tiny_asset();
        bad[0] = b'X';
        assert!(CharLm::from_bytes(bad).is_none());
        let mut trunc = tiny_asset();
        trunc.truncate(HEADER_SIZE + 3);
        assert!(CharLm::from_bytes(trunc).is_none());
    }
}
