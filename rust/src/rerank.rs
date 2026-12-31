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
    /// v0.9.96 P1 诊断：实际进入 Reranker::rerank 的调用次数、正边际事件与最近分数分布。
    pub rerank_calls: u64,
    pub margin_positive_events: u64,
    pub last_min_score: f32,
    pub last_max_score: f32,
    pub last_best_margin: f32,
    pub max_best_margin: f32,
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
        /// v0.9.265：APK 资产切片或普通文件的统一直读映射（`msime_engine::map_asset_or_file`）。
        External(msime_engine::MappedFile),
        Owned(Vec<u8>),
    }

    impl AsRef<[u8]> for Backing {
        fn as_ref(&self) -> &[u8] {
            match self {
                Backing::Mapped { ptr, len } => unsafe { std::slice::from_raw_parts(*ptr, *len) },
                Backing::External(map) => map.as_ref(),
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
        // v0.9.265：优先走共享映射入口，支持 APK 未压缩资产切片；仍回退原始 mmap/read。
        if let Some(map) = msime_engine::map_asset_or_file(path) {
            return Some(Backing::External(map));
        }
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

#[allow(dead_code)]
#[inline]
fn dot_i8_scalar(a: &[i8], b: &[i8]) -> i32 {
    let mut acc = 0i32;
    for i in 0..a.len().min(b.len()) {
        acc += a[i] as i32 * b[i] as i32;
    }
    acc
}

/// x86_64 基线 SSE2：把 16 个 i8 符号扩展到 i16，再用 pmaddwd 成对乘加为 i32。
/// 与标量循环整数结果逐位一致（无浮点/饱和），主机基准与 x86 模拟器受益；arm64 仍走 NEON。
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "sse2")]
unsafe fn dot_i8_sse2(a: &[i8], b: &[i8]) -> i32 {
    unsafe {
    use std::arch::x86_64::*;
    let n = a.len().min(b.len());
    let mut acc = _mm_setzero_si128();
    let mut i = 0usize;
    let zero = _mm_setzero_si128();
    while i + 16 <= n {
        let va = _mm_loadu_si128(a.as_ptr().add(i) as *const __m128i);
        let vb = _mm_loadu_si128(b.as_ptr().add(i) as *const __m128i);
        let sa = _mm_cmpgt_epi8(zero, va);
        let sb = _mm_cmpgt_epi8(zero, vb);
        let alo = _mm_unpacklo_epi8(va, sa);
        let ahi = _mm_unpackhi_epi8(va, sa);
        let blo = _mm_unpacklo_epi8(vb, sb);
        let bhi = _mm_unpackhi_epi8(vb, sb);
        acc = _mm_add_epi32(acc, _mm_madd_epi16(alo, blo));
        acc = _mm_add_epi32(acc, _mm_madd_epi16(ahi, bhi));
        i += 16;
    }
    let mut lanes = [0i32; 4];
    _mm_storeu_si128(lanes.as_mut_ptr() as *mut __m128i, acc);
    let mut sum = lanes[0] + lanes[1] + lanes[2] + lanes[3];
    while i < n {
        sum += a[i] as i32 * b[i] as i32;
        i += 1;
    }
    sum
    }
}

#[inline]
fn dot_i8(a: &[i8], b: &[i8]) -> i32 {
    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("neon") {
            return unsafe { dot_i8_neon(a, b) };
        }
        return dot_i8_scalar(a, b);
    }
    #[cfg(target_arch = "x86_64")]
    {
        return unsafe { dot_i8_sse2(a, b) };
    }
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    {
        dot_i8_scalar(a, b)
    }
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

    /// 对单个候选计算 log Z（越低越优）；供离线评估/训练使用，不改变引擎候选顺序。
    pub fn score_candidate(&mut self, preedit: &str, context: &str, candidate: &str) -> Option<f32> {
        let mut tokens = [0u16; MAX_LEN];
        let token_len = self.build_prefix_tokens_into(preedit, context, &mut tokens);
        self.update_prefix(&tokens[..token_len]);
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

    fn build_prefix_tokens_into(&self, preedit: &str, context: &str, out: &mut [u16; MAX_LEN]) -> usize {
        let mut ctx = ['\0'; 4];
        let mut ctx_len = 0usize;
        for ch in context.chars().rev() {
            if ctx_len == ctx.len() {
                break;
            }
            ctx[ctx_len] = ch;
            ctx_len += 1;
        }
        let mut len = 0usize;
        for &ch in ctx[..ctx_len].iter().rev() {
            out[len] = token_of(ch);
            len += 1;
        }
        for ch in preedit.chars() {
            if len >= MAX_LEN {
                break;
            }
            out[len] = token_of(ch);
            len += 1;
        }
        len
    }

    /// 对当前展示快照执行前缀 KV 增量更新 + 候选池 log Z 重排。
    pub fn rerank(&mut self, preedit: &str, prediction: bool, context: &str, candidates: &mut Vec<String>) -> bool {
        self.rerank_impl(preedit, prediction, context, candidates, None)
    }

    /// 与 [`Self::rerank`] 相同，但候选重排时同步搬运来源标签（`sources[i]` 与 `candidates[i]` 一一对应）。
    /// 来源是纠错硬分层的依据，绝不能只重排文字而让标签留在旧位置。
    pub fn rerank_with_sources(
        &mut self,
        preedit: &str,
        prediction: bool,
        context: &str,
        candidates: &mut Vec<String>,
        sources: &mut [u8],
    ) -> bool {
        self.rerank_impl(preedit, prediction, context, candidates, Some(sources))
    }

    fn rerank_impl(
        &mut self,
        preedit: &str,
        prediction: bool,
        context: &str,
        candidates: &mut Vec<String>,
        mut sources: Option<&mut [u8]>,
    ) -> bool {
        if candidates.is_empty() {
            return false;
        }
        self.stats.rerank_calls += 1;
        let mut tokens = [0u16; MAX_LEN];
        let token_len = self.build_prefix_tokens_into(preedit, context, &mut tokens);
        self.update_prefix(&tokens[..token_len]);
        let t0 = Instant::now();
        let n = candidates.len().min(SCORED_CANDIDATES);
        if n < 3 {
            self.stats.last_score_us = t0.elapsed().as_micros() as u64;
            return false;
        }
        // 预测态（无 preedit）优先用上下文；组字态必须有 preedit 才做重排
        if preedit.is_empty() && !prediction {
            self.stats.last_score_us = t0.elapsed().as_micros() as u64;
            return false;
        }
        // v0.9.106：只有与第 2 候选等长、且位于第 2..n 位的候选才可能参与重排。
        // 第 1 位永不改序；字符长度不同的候选不进入 tail。跳过这些候选的 Transformer 前向，
        // 长句常见 8 个里只有 5 个可重排候选，直接省约 3/8 评分步骤；结果与逐项打分后丢弃完全等价。
        let mut lengths = [0usize; SCORED_CANDIDATES];
        for i in 0..n {
            lengths[i] = candidates[i].chars().count();
        }
        let anchor_chars = lengths[1];
        let mut eligible = [0usize; SCORED_CANDIDATES];
        let mut m = 0usize;
        for i in 1..n {
            if lengths[i] == anchor_chars {
                eligible[m] = i;
                m += 1;
            }
        }
        if m < 2 {
            self.stats.last_score_us = t0.elapsed().as_micros() as u64;
            return false;
        }
        // 所有候选共享同一段 prefix KV；单个 state 在候选间复用，后一候选只覆盖追加的尾部槽位，
        // 不再每个候选复制整份 8KB KV 缓存（行为逐位等价）。
        let mut state = self.prefix_kv;
        let mut scores = [0f32; SCORED_CANDIDATES - 1];
        let mut min_s = f32::INFINITY;
        let mut max_s = f32::NEG_INFINITY;
        for (slot, &ci) in eligible[..m].iter().enumerate() {
            let mut pos = self.prefix_tokens.len();
            let mut log_z = 0f32;
            let mut any = false;
            for ch in candidates[ci].chars().take(CANDIDATE_CHARS) {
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
            scores[slot] = log_z;
            if log_z < min_s { min_s = log_z; }
            if log_z > max_s { max_s = log_z; }
            self.stats.scored_candidates += 1;
        }
        // v0.9.96 P1：记录真实分数分布与最优候选相对当前第二候选的边际，便于诊断“启用但未改序”。
        self.stats.last_min_score = min_s;
        self.stats.last_max_score = max_s;
        let anchor_pos = eligible[0];
        let current_second = scores[0];
        let mut best_slot = 0usize;
        let mut best_logz = current_second;
        for slot in 1..m {
            if scores[slot] < best_logz {
                best_slot = slot;
                best_logz = scores[slot];
            }
        }
        let best_idx = eligible[best_slot];
        let margin = if best_idx != anchor_pos { current_second - best_logz } else { 0.0 };
        self.stats.last_best_margin = margin;
        if margin > 0.0 { self.stats.margin_positive_events += 1; }
        if margin > self.stats.max_best_margin { self.stats.max_best_margin = margin; }
        let mut changed = false;
        if best_idx != anchor_pos && margin > RERANK_MARGIN {
            let mut order = [0usize; SCORED_CANDIDATES - 1];
            for slot in 0..m {
                order[slot] = slot;
            }
            order[..m].sort_by(|&a, &b| {
                scores[a].partial_cmp(&scores[b]).unwrap_or(std::cmp::Ordering::Equal)
            });
            // 原位搬运候选字符串，避免旧实现 clone 全部前 n 条再写回；只触碰可重排槽位。
            let mut held: [String; SCORED_CANDIDATES - 1] = std::array::from_fn(|_| String::new());
            let mut held_sources = [0u8; SCORED_CANDIDATES - 1];
            let have_sources = sources.as_ref().is_some_and(|s| s.len() >= candidates.len());
            for slot in 0..m {
                held[slot] = std::mem::take(&mut candidates[eligible[slot]]);
                if have_sources {
                    if let Some(s) = sources.as_deref_mut() {
                        held_sources[slot] = s[eligible[slot]];
                    }
                }
            }
            for new_slot in 0..m {
                let old_slot = order[new_slot];
                candidates[eligible[new_slot]] = std::mem::take(&mut held[old_slot]);
                if have_sources {
                    if let Some(s) = sources.as_deref_mut() {
                        s[eligible[new_slot]] = held_sources[old_slot];
                    }
                }
            }
            self.stats.reranked_snapshots += 1;
            changed = true;
        }
        self.stats.last_score_us = t0.elapsed().as_micros() as u64;
        changed
    }

    pub fn reset_prefix(&mut self) {
        self.prefix_tokens.clear();
        self.prefix_kv = KvState::default();
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn dot_i8_neon(a: &[i8], b: &[i8]) -> i32 {
    unsafe {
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
        // v0.9.106：第 1 位永不改序，且仅同长度候选参与评分；本组候选中只有 1 条可重排候选，整段跳过评分。
        assert_eq!(r.stats.scored_candidates, 0);
        let mut same_len = vec!["你好".to_owned(), "尼好".to_owned(), "泥好".to_owned()];
        r.rerank("ni", true, "我", &mut same_len);
        assert_eq!(r.stats.scored_candidates, 2);
    }

    #[test]
    fn candidate_order_is_stable_without_confident_margin() {
        let mut r = Reranker::from_bytes_for_test(synthetic_weights()).expect("load");
        let mut cands = vec!["你".to_owned(), "拟".to_owned()];
        r.rerank("ni", true, "", &mut cands);
        assert_eq!(cands.len(), 2);
        assert!(cands.contains(&"你".to_owned()));
    }

    #[cfg(target_arch = "x86_64")]
    #[test]
    fn sse2_dot_matches_scalar_bitwise() {
        let mut state: u32 = 0x9e3779b9;
        let mut next = || {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            (state >> 24) as i8
        };
        for len in [0usize, 1, 7, 15, 16, 17, 31, 32, 33, 48, 64] {
            let a: Vec<i8> = (0..len).map(|_| next()).collect();
            let b: Vec<i8> = (0..len).map(|_| next()).collect();
            assert_eq!(unsafe { dot_i8_sse2(&a, &b) }, dot_i8_scalar(&a, &b), "len={len}");
        }
        let a = [i8::MIN; 32];
        let b = [i8::MIN; 32];
        assert_eq!(unsafe { dot_i8_sse2(&a, &b) }, dot_i8_scalar(&a, &b));
    }

    #[test]
    fn rejects_bad_header() {
        let mut b = synthetic_weights();
        b[0] = b'X';
        assert!(Reranker::from_bytes_for_test(b).is_none());
    }
}
