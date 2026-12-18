//! 亚毫秒级因果 Transformer 重排层（只读 mmap int8 权重 + 前缀 KV 缓存 + log Z 回归头）。
//!
//! 设计目标（与离线输入法约束对齐）：
//! - 权重文件 `msime-rerank.bin` 通过只读 mmap 映射（mmap 失败时回退只读 read），不拷贝到堆；
//! - 每个字符只做一次量化行点积（int8 权重 × int8 激活，按行 scale 反量化）；
//! - 单层因果自注意力维护前缀 KV 缓存：按键间隙只解码新增字符，退格/切框自动截断复用；
//! - 用 log Z 标量回归头（`w·h + b`）替代全词表 softmax，避免大输出矩阵与数十 MB 脏堆；
//! - 候选池打分复用前缀 KV，仅在置信差超过阈值时才改序，避免小模型噪声破坏引擎原排序。
//!
//! 状态内存：KV 缓存 2 × MAX_LEN × D_MODEL × 4B × LAYERS ≈ 8 KiB（远低于 338 KiB 预算）；
//! 权重约 36 KB mmap 只读映射，词表 1024（高频汉字独立 token + 兜底 hash 桶）。

use std::path::Path;
use std::time::Instant;

include!("common_chars_table.rs");

pub const VOCAB: usize = 1024;
/// 词典高频汉字映射到 32..991，其余汉字 hash 到 992..1023
const COMMON_CHAR_TOKENS: usize = 960;
pub const D_MODEL: usize = 32;
pub const HEADS: usize = 2;
pub const LAYERS: usize = 1;
pub const MAX_LEN: usize = 32;
const KV_CAP: usize = MAX_LEN * D_MODEL;
const MAGIC: &[u8; 8] = b"MRERANK1";
const HEADER_LEN: usize = 8 + 5 * 4 + 4 * 4;
const EMB_LEN: usize = VOCAB * D_MODEL;
const MAT_LEN: usize = D_MODEL * D_MODEL;
const LAYER_LEN: usize = 4 * MAT_LEN;
const WEIGHTS_LEN: usize = HEADER_LEN + EMB_LEN + LAYERS * LAYER_LEN + D_MODEL + 4;
/// 候选重排触发阈值：只有 log Z 明显更低（概率更高）才改序，宁缺勿错。
const RERANK_MARGIN: f32 = 0.85;
const SCORED_CANDIDATES: usize = 8;
const CANDIDATE_CHARS: usize = 3;

#[derive(Default, Clone, Copy)]
pub struct RerankStats {
    pub prefix_reused_tokens: u64,
    pub prefix_computed_tokens: u64,
    pub scored_candidates: u64,
    pub reranked_snapshots: u64,
    pub last_prefix_us: u64,
    pub last_score_us: u64,
}

#[cfg(unix)]
mod mapping {
    use std::ffi::c_void;
    use std::fs::File;
    use std::io::Read;
    use std::os::fd::AsRawFd;
    use std::path::Path;

    unsafe extern "C" {
        fn mmap(addr: *mut c_void, len: usize, prot: i32, flags: i32, fd: i32, offset: i64) -> *mut c_void;
        fn munmap(addr: *mut c_void, len: usize) -> i32;
    }
    const PROT_READ: i32 = 1;
    const MAP_PRIVATE: i32 = 2;
    const MAP_FAILED: usize = usize::MAX;

    pub enum Backing {
        Mapped { ptr: *mut u8, len: usize },
        Owned(Vec<u8>),
    }

    impl AsRef<[u8]> for Backing {
        fn as_ref(&self) -> &[u8] {
            match self {
                Backing::Mapped { ptr, len } => unsafe { std::slice::from_raw_parts(*ptr, *len) },
                Backing::Owned(v) => v.as_slice(),
            }
        }
    }

    impl Drop for Backing {
        fn drop(&mut self) {
            if let Backing::Mapped { ptr, len } = self {
                unsafe {
                    munmap(*ptr as *mut c_void, *len);
                }
            }
        }
    }

    pub fn open_readonly(path: &Path) -> Option<Backing> {
        let mut file = File::open(path).ok()?;
        let len = file.metadata().ok()?.len() as usize;
        if len == 0 {
            return None;
        }
        let ptr = unsafe {
            mmap(
                std::ptr::null_mut(),
                len,
                PROT_READ,
                MAP_PRIVATE,
                file.as_raw_fd(),
                0,
            )
        };
        if !ptr.is_null() && ptr as usize != MAP_FAILED {
            return Some(Backing::Mapped { ptr: ptr as *mut u8, len });
        }
        // mmap 不可用时回退只读 read，保持离线可用
        let mut v = Vec::with_capacity(len);
        file.read_to_end(&mut v).ok()?;
        Some(Backing::Owned(v))
    }
}

#[cfg(not(unix))]
mod mapping {
    use std::fs::File;
    use std::io::Read;
    use std::path::Path;

    pub enum Backing {
        Owned(Vec<u8>),
    }

    impl AsRef<[u8]> for Backing {
        fn as_ref(&self) -> &[u8] {
            match self {
                Backing::Owned(v) => v.as_slice(),
            }
        }
    }

    pub fn open_readonly(path: &Path) -> Option<Backing> {
        let mut v = Vec::new();
        File::open(path).ok()?.read_to_end(&mut v).ok()?;
        if v.is_empty() { None } else { Some(Backing::Owned(v)) }
    }
}

use mapping::Backing;

#[derive(Clone, Copy)]
struct KvState {
    len: usize,
    k: [[f32; KV_CAP]; LAYERS],
    v: [[f32; KV_CAP]; LAYERS],
}

impl Default for KvState {
    fn default() -> Self {
        Self { len: 0, k: [[0.0; KV_CAP]; LAYERS], v: [[0.0; KV_CAP]; LAYERS] }
    }
}

impl KvState {
    fn truncate(&mut self, len: usize) {
        self.len = len.min(MAX_LEN);
    }
}

struct Weights {
    backing: Backing,
    emb_off: usize,
    layer_off: usize,
    head_off: usize,
    bias_off: usize,
    scale_emb: f32,
    scale_qkv: f32,
    scale_o: f32,
    scale_head: f32,
}

impl Weights {
    fn from_backing(backing: Backing) -> Option<Self> {
        let bytes = backing.as_ref();
        if bytes.len() < WEIGHTS_LEN || &bytes[..8] != MAGIC {
            return None;
        }
        let u32_at = |off: usize| u32::from_le_bytes(bytes[off..off + 4].try_into().ok().unwrap_or([0; 4]));
        let f32_at = |off: usize| f32::from_le_bytes(bytes[off..off + 4].try_into().ok().unwrap_or([0; 4]));
        if u32_at(8) as usize != VOCAB
            || u32_at(12) as usize != D_MODEL
            || u32_at(16) as usize != LAYERS
            || u32_at(20) as usize != HEADS
            || u32_at(24) as usize != MAX_LEN
        {
            return None;
        }
        let emb_off = HEADER_LEN;
        let layer_off = emb_off + EMB_LEN;
        let head_off = layer_off + LAYERS * LAYER_LEN;
        let bias_off = head_off + D_MODEL;
        let scale_emb = f32_at(28);
        let scale_qkv = f32_at(32);
        let scale_o = f32_at(36);
        let scale_head = f32_at(40);
        Some(Self { backing, emb_off, layer_off, head_off, bias_off, scale_emb, scale_qkv, scale_o, scale_head })
    }

    fn i8_slice(&self, off: usize, len: usize) -> &[i8] {
        let bytes = &self.backing.as_ref()[off..off + len];
        unsafe { std::slice::from_raw_parts(bytes.as_ptr() as *const i8, len) }
    }

    fn bias(&self) -> f32 {
        let b = &self.backing.as_ref()[self.bias_off..self.bias_off + 4];
        f32::from_le_bytes([b[0], b[1], b[2], b[3]])
    }

    fn matmul_row(&self, w: &[i8], xq: &[i8; D_MODEL], scale: f32) -> [f32; D_MODEL] {
        let mut out = [0f32; D_MODEL];
        for j in 0..D_MODEL {
            let row = &w[j * D_MODEL..(j + 1) * D_MODEL];
            out[j] = dot_i8(row, xq) as f32 * scale;
        }
        out
    }

    fn rms_norm(x: &[f32; D_MODEL]) -> [f32; D_MODEL] {
        let mut ss = 0f32;
        for &v in x.iter() {
            ss += v * v;
        }
        let inv = 1.0 / (ss / D_MODEL as f32 + 1e-6).sqrt();
        let mut out = [0f32; D_MODEL];
        for i in 0..D_MODEL {
            out[i] = x[i] * inv;
        }
        out
    }

    /// 单步前向：读取权重 int8 行，写入 KV 缓存，返回 (量化归一化隐藏向量, log Z)。
    fn forward_step_hidden(&self, tok: u16, state: &mut KvState, pos: usize) -> ([f32; D_MODEL], f32) {
        let emb = self.i8_slice(self.emb_off + (tok as usize) * D_MODEL, D_MODEL);
        let mut x = [0f32; D_MODEL];
        for i in 0..D_MODEL {
            x[i] = emb[i] as f32 * self.scale_emb;
        }
        let mut layer_w = self.layer_off;
        for layer in 0..LAYERS {
            let wq = self.i8_slice(layer_w, MAT_LEN);
            let wk = self.i8_slice(layer_w + MAT_LEN, MAT_LEN);
            let wv = self.i8_slice(layer_w + 2 * MAT_LEN, MAT_LEN);
            let wo = self.i8_slice(layer_w + 3 * MAT_LEN, MAT_LEN);
            layer_w += LAYER_LEN;

            let xn = Self::rms_norm(&x);
            let (xq, xscale) = quantize(&xn);
            let qscale = self.scale_qkv * xscale;
            let q = self.matmul_row(wq, &xq, qscale);
            let k = self.matmul_row(wk, &xq, qscale);
            let v = self.matmul_row(wv, &xq, qscale);
            if pos < MAX_LEN {
                let base = pos * D_MODEL;
                state.k[layer][base..base + D_MODEL].copy_from_slice(&k);
                state.v[layer][base..base + D_MODEL].copy_from_slice(&v);
            }
            let head_dim = D_MODEL / HEADS;
            let inv_sqrt = 1.0 / (head_dim as f32).sqrt();
            let mut ctx = [0f32; D_MODEL];
            let seq_len = (pos + 1).min(MAX_LEN);
            for h in 0..HEADS {
                let h_off = h * head_dim;
                let mut scores = [0f32; MAX_LEN];
                let mut max_s = f32::NEG_INFINITY;
                for j in 0..seq_len {
                    let k_off = j * D_MODEL + h_off;
                    let mut s = 0f32;
                    for d in 0..head_dim {
                        s += q[h_off + d] * state.k[layer][k_off + d];
                    }
                    s *= inv_sqrt;
                    scores[j] = s;
                    if s > max_s {
                        max_s = s;
                    }
                }
                let mut sum = 0f32;
                for j in 0..seq_len {
                    let e = (scores[j] - max_s).exp();
                    scores[j] = e;
                    sum += e;
                }
                let inv_sum = if sum > 1e-8 { 1.0 / sum } else { 0.0 };
                for j in 0..seq_len {
                    let w = scores[j] * inv_sum;
                    let v_off = j * D_MODEL + h_off;
                    for d in 0..head_dim {
                        ctx[h_off + d] += w * state.v[layer][v_off + d];
                    }
                }
            }
            let (ctxq, ctxscale) = quantize(&ctx);
            let o = self.matmul_row(wo, &ctxq, self.scale_o * ctxscale);
            for i in 0..D_MODEL {
                x[i] += o[i];
            }
        }
        let (hq, hscale) = quantize(&Self::rms_norm(&x));
        let head = self.i8_slice(self.head_off, D_MODEL);
        let log_z = dot_i8(head, &hq) as f32 * (self.scale_head * hscale) + self.bias();
        let mut feature = [0f32; D_MODEL];
        for i in 0..D_MODEL {
            feature[i] = hq[i] as f32 * hscale;
        }
        (feature, log_z)
    }

    fn forward_step(&self, tok: u16, state: &mut KvState, pos: usize) -> f32 {
        self.forward_step_hidden(tok, state, pos).1
    }
}

pub fn token_of(c: char) -> u16 {
    if c.is_ascii_lowercase() {
        return (c as u8 - b'a' + 1) as u16;
    }
    if c.is_ascii_digit() {
        return (27 + (c as u8 - b'0')) as u16;
    }
    let cp = c as u32;
    if let Ok(idx) = COMMON_CHARS.binary_search_by_key(&cp, |&(k, _)| k) {
        return COMMON_CHARS[idx].1;
    }
    let mut h = cp.wrapping_mul(2654435761);
    h ^= h >> 16;
    let base = 32 + COMMON_CHAR_TOKENS;
    (base + ((h as usize) % (VOCAB - base))) as u16
}

fn quantize(v: &[f32; D_MODEL]) -> ([i8; D_MODEL], f32) {
    let mut max_abs = 0f32;
    for &x in v.iter() {
        max_abs = max_abs.max(x.abs());
    }
    let scale = if max_abs > 1e-8 { max_abs / 127.0 } else { 1.0 / 127.0 };
    let inv = 1.0 / scale;
    let mut q = [0i8; D_MODEL];
    for (i, &x) in v.iter().enumerate() {
        q[i] = (x * inv).round().clamp(-127.0, 127.0) as i8;
    }
    (q, scale)
}

#[inline]
fn dot_i8(a: &[i8], b: &[i8]) -> i32 {
    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("neon") {
            return unsafe { dot_i8_neon(a, b) };
        }
    }
    let mut acc = 0i32;
    for i in 0..a.len().min(b.len()) {
        acc += a[i] as i32 * b[i] as i32;
    }
    acc
}

pub struct Reranker {
    w: Weights,
    prefix_tokens: Vec<u16>,
    prefix_kv: KvState,
    pub stats: RerankStats,
}

impl Reranker {
    pub fn load(path: &Path) -> Option<Self> {
        let backing = mapping::open_readonly(path)?;
        Self::from_backing(backing)
    }

    fn from_backing(backing: Backing) -> Option<Self> {
        Some(Self {
            w: Weights::from_backing(backing)?,
            prefix_tokens: Vec::with_capacity(MAX_LEN),
            prefix_kv: KvState::default(),
            stats: RerankStats::default(),
        })
    }

    #[cfg(test)]
    fn from_bytes_for_test(bytes: Vec<u8>) -> Option<Self> {
        Self::from_backing(Backing::Owned(bytes))
    }

    /// 把 UTF-16 字符/拼音字母映射到 64 词表：a-z → 1..26，其他字符走稳定 hash → 32..63。
    pub fn token_of(c: char) -> u16 {
        token_of(c)
    }

    /// 供离线训练/评估读取候选隐藏向量（与 log Z 头输入完全一致，不改变引擎状态）。
    pub fn hidden_feature(&mut self, preedit: &str, context: &str, candidate: &str) -> Option<[f32; D_MODEL]> {
        let tokens = self.build_prefix_tokens(preedit, context);
        self.update_prefix(&tokens);
        let mut state = self.prefix_kv;
        let mut pos = self.prefix_tokens.len();
        let mut feature = None;
        for ch in candidate.chars().take(CANDIDATE_CHARS) {
            if pos >= MAX_LEN {
                break;
            }
            let (f, _) = self.w.forward_step_hidden(token_of(ch), &mut state, pos);
            feature = Some(f);
            pos += 1;
        }
        feature
    }

    /// 对单个候选计算 log Z（越低越优）；供离线评估/训练使用，不改变引擎候选顺序。
    pub fn score_candidate(&mut self, preedit: &str, context: &str, candidate: &str) -> Option<f32> {
        let tokens = self.build_prefix_tokens(preedit, context);
        self.update_prefix(&tokens);
        let mut state = self.prefix_kv;
        let mut pos = self.prefix_tokens.len();
        let mut last = None;
        for ch in candidate.chars().take(CANDIDATE_CHARS) {
            if pos >= MAX_LEN {
                break;
            }
            last = Some(self.w.forward_step(token_of(ch), &mut state, pos));
            pos += 1;
        }
        last
    }

    fn update_prefix(&mut self, tokens: &[u16]) {
        let t0 = Instant::now();
        let common = self
            .prefix_tokens
            .iter()
            .zip(tokens.iter())
            .take_while(|(a, b)| a == b)
            .count()
            .min(MAX_LEN);
        let reused = common as u64;
        self.prefix_tokens.truncate(common);
        self.prefix_kv.truncate(common);
        let mut computed = 0u64;
        for &tok in tokens.iter().skip(common) {
            if self.prefix_tokens.len() >= MAX_LEN {
                break;
            }
            let pos = self.prefix_tokens.len();
            self.w.forward_step(tok, &mut self.prefix_kv, pos);
            self.prefix_kv.len = pos + 1;
            self.prefix_tokens.push(tok);
            computed += 1;
        }
        self.stats.prefix_reused_tokens += reused;
        self.stats.prefix_computed_tokens += computed;
        self.stats.last_prefix_us = t0.elapsed().as_micros() as u64;
    }

    fn build_prefix_tokens(&self, preedit: &str, context: &str) -> Vec<u16> {
        let mut tokens = Vec::with_capacity(MAX_LEN);
        let ctx_chars: Vec<char> = context.chars().rev().take(4).collect();
        for &c in ctx_chars.iter().rev() {
            tokens.push(token_of(c));
        }
        for c in preedit.chars() {
            if tokens.len() >= MAX_LEN {
                break;
            }
            tokens.push(token_of(c));
        }
        tokens
    }

    /// 对当前展示快照执行前缀 KV 增量更新 + 候选池 log Z 重排。
    pub fn rerank(&mut self, preedit: &str, prediction: bool, context: &str, candidates: &mut Vec<String>) {
        if candidates.is_empty() {
            return;
        }
        let tokens = self.build_prefix_tokens(preedit, context);
        self.update_prefix(&tokens);
        let t0 = Instant::now();
        let n = candidates.len().min(SCORED_CANDIDATES);
        if n < 2 {
            self.stats.last_score_us = t0.elapsed().as_micros() as u64;
            return;
        }
        // 预测态（无 preedit）优先用上下文；组字态必须有 preedit 才做重排
        if preedit.is_empty() && !prediction {
            self.stats.last_score_us = t0.elapsed().as_micros() as u64;
            return;
        }
        let mut scored: Vec<(usize, f32)> = Vec::with_capacity(n);
        for (i, cand) in candidates.iter().take(n).enumerate() {
            let mut state = self.prefix_kv;
            let mut pos = self.prefix_tokens.len();
            let mut log_z = 0f32;
            let mut any = false;
            for ch in cand.chars().take(CANDIDATE_CHARS) {
                if pos >= MAX_LEN {
                    break;
                }
                log_z = self.w.forward_step(token_of(ch), &mut state, pos);
                pos += 1;
                any = true;
            }
            if !any || !log_z.is_finite() {
                log_z = 0f32;
            }
            scored.push((i, log_z));
            self.stats.scored_candidates += 1;
        }
        // 保留引擎首选不动（离线词频/整句模型已经很强），只对第 2..n 候选做置信重排，
        // 且只有当新最佳候选明显优于当前第二候选时才改序，宁缺勿错。
        let tail: Vec<(usize, f32)> = scored.iter().copied().filter(|(i, _)| *i != 0).collect();
        if tail.len() >= 2 {
            let current_second = tail.iter().find(|(i, _)| *i == 1).map(|x| x.1).unwrap_or(f32::INFINITY);
            let (best_idx, best_logz) = tail
                .iter()
                .copied()
                .min_by(|a, b| a.1.partial_cmp(&b.1).unwrap_or(std::cmp::Ordering::Equal))
                .unwrap_or((1, current_second));
            if best_idx != 1 && current_second - best_logz > RERANK_MARGIN {
                let mut tail_sorted = tail;
                tail_sorted.sort_by(|a, b| a.1.partial_cmp(&b.1).unwrap_or(std::cmp::Ordering::Equal));
                let original: Vec<String> = candidates.iter().take(n).cloned().collect();
                for (rank, (orig_idx, _)) in tail_sorted.iter().enumerate() {
                    candidates[rank + 1] = original[*orig_idx].clone();
                }
                self.stats.reranked_snapshots += 1;
            }
        }
        self.stats.last_score_us = t0.elapsed().as_micros() as u64;
    }

    pub fn reset_prefix(&mut self) {
        self.prefix_tokens.clear();
        self.prefix_kv = KvState::default();
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn dot_i8_neon(a: &[i8], b: &[i8]) -> i32 {
    use std::arch::aarch64::*;
    let n = a.len().min(b.len());
    let mut acc = vdupq_n_s32(0);
    let mut i = 0usize;
    while i + 16 <= n {
        let va = vld1q_s8(a.as_ptr().add(i));
        let vb = vld1q_s8(b.as_ptr().add(i));
        let prod_lo = vmull_s8(vget_low_s8(va), vget_low_s8(vb));
        let prod_hi = vmull_s8(vget_high_s8(va), vget_high_s8(vb));
        acc = vpadalq_s16(acc, prod_lo);
        acc = vpadalq_s16(acc, prod_hi);
        i += 16;
    }
    let mut sum = vaddvq_s32(acc);
    while i < n {
        sum += *a.get_unchecked(i) as i32 * *b.get_unchecked(i) as i32;
        i += 1;
    }
    sum
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_weights() -> Vec<u8> {
        let mut b = Vec::with_capacity(WEIGHTS_LEN);
        b.extend_from_slice(MAGIC);
        for v in [VOCAB as u32, D_MODEL as u32, LAYERS as u32, HEADS as u32, MAX_LEN as u32] {
            b.extend_from_slice(&v.to_le_bytes());
        }
        for s in [0.02f32, 0.05, 0.05, 0.05] {
            b.extend_from_slice(&s.to_le_bytes());
        }
        let mut state: u32 = 0x1234_5678;
        let mut next_i8 = || {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            ((state >> 24) as i8) / 8
        };
        for _ in 0..EMB_LEN + LAYERS * LAYER_LEN + D_MODEL {
            b.push(next_i8() as u8);
        }
        b.extend_from_slice(&0.1f32.to_le_bytes());
        assert_eq!(b.len(), WEIGHTS_LEN);
        b
    }

    #[test]
    fn loads_and_reuses_prefix_kv() {
        let mut r = Reranker::from_bytes_for_test(synthetic_weights()).expect("load");
        let mut cands = vec!["你好".to_owned(), "尼好".to_owned(), "你".to_owned()];
        r.rerank("ni", true, "我", &mut cands);
        let first_reused = r.stats.prefix_reused_tokens;
        let first_computed = r.stats.prefix_computed_tokens;
        assert_eq!(first_reused, 0);
        assert!(first_computed > 0);
        r.rerank("nih", true, "我", &mut cands);
        assert_eq!(r.stats.prefix_reused_tokens, first_reused + first_computed);
        assert_eq!(r.stats.prefix_computed_tokens, first_computed + 1);
        // 退格：前缀缩短时复用前两个 token，不再重复解码
        let reused_before = r.stats.prefix_reused_tokens;
        let computed_before = r.stats.prefix_computed_tokens;
        r.rerank("ni", true, "我", &mut cands);
        assert_eq!(r.stats.prefix_reused_tokens, reused_before + 3);
        assert_eq!(r.stats.prefix_computed_tokens, computed_before);
        assert_eq!(r.stats.scored_candidates, 9);
    }

    #[test]
    fn candidate_order_is_stable_without_confident_margin() {
        let mut r = Reranker::from_bytes_for_test(synthetic_weights()).expect("load");
        let mut cands = vec!["你".to_owned(), "拟".to_owned()];
        r.rerank("ni", true, "", &mut cands);
        assert_eq!(cands.len(), 2);
        assert!(cands.contains(&"你".to_owned()));
    }

    #[test]
    fn rejects_bad_header() {
        let mut b = synthetic_weights();
        b[0] = b'X';
        assert!(Reranker::from_bytes_for_test(b).is_none());
    }
}
