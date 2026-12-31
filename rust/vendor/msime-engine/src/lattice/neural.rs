//! Neural reranking of the lattice's n-best (overlays.md §1.6.2-§1.6.3) on the `chinese-ime-lm` crate. The model never generates sentences; it only reorders lattice paths and contributes one row. Only the keyboard model runs here, synchronously on the session's own `Reranker` on every keystroke, whose prefix cache keeps it cheap. The desktop model, whose p95 of 153 ms does not fit a keystroke, is not the engine's: the input runtime runs it as its settled reranker once typing pauses.

use std::io::Read;
use std::num::NonZeroUsize;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, PoisonError};

use chinese_ime_lm::{Reranker, SentenceModel};
use lru::LruCache;

use super::decode::SentencePath;
use crate::ordering::apply_order;
use crate::text::last_characters;
use crate::types::CandidateSource;

pub const RERANK_LAMBDA: f64 = 0.5;
pub const MAX_RERANK_PATHS: usize = 12;
pub const CONTEXT_CHARACTERS: usize = 64;
/// The shipped keyboard model is about 4.5 MiB; the bound leaves room for a larger compatible model without letting a stray file make a session allocate without bound.
pub const MAX_MODEL_BYTES: u64 = 64 * 1024 * 1024;
const MODEL_CACHE_CAPACITY: usize = 8;

static MODELS: OnceLock<Mutex<LruCache<PathBuf, Option<Arc<SentenceModel>>>>> = OnceLock::new();
/// Last successful/failed model load elapsed microseconds (host diagnostics only; no input content).
static LAST_LOAD_US: AtomicU64 = AtomicU64::new(0);

/// True iff `path` currently has a successfully loaded SentenceModel in the process LRU cache.
pub fn sentence_model_loaded(path: &Path) -> bool {
    let Some(cache) = MODELS.get() else { return false; };
    let mut models = cache.lock().unwrap_or_else(PoisonError::into_inner);
    models.get(path).is_some_and(|m| m.is_some())
}

/// Load (or return cached) keyboard sentence model during session init so the first key does not pay
/// the 4.5 MiB parse cost. Thread-safe via the process LRU + Mutex; missing/corrupt returns false.
pub fn preload_sentence_model(path: &Path) -> bool {
    shared_sentence_model(path).is_some()
}

/// Microseconds spent in the most recent actual `SentenceModel::load` call (cache hit = unchanged).
pub fn sentence_model_load_micros() -> u64 {
    LAST_LOAD_US.load(Ordering::Relaxed)
}

/// A shipped model for tests: from `MSIME_EVAL_RESOURCES` (the dictionary resource set), else from `MSIME_NEURAL_MODEL_DIR` (where `scripts/fetch_neural_model.py` puts both models, `target/neural-model` by default); the error is the reason a test skips.
#[cfg(test)]
pub(crate) fn test_model_path(name: &str) -> Result<PathBuf, String> {
    let directories: Vec<PathBuf> = ["MSIME_EVAL_RESOURCES", "MSIME_NEURAL_MODEL_DIR"]
        .into_iter()
        .filter_map(std::env::var_os)
        .map(PathBuf::from)
        .collect();
    if directories.is_empty() {
        return Err("neither MSIME_EVAL_RESOURCES nor MSIME_NEURAL_MODEL_DIR is set".to_owned());
    }
    directories
        .iter()
        .map(|directory| directory.join(name))
        .find(|path| path.is_file())
        .ok_or_else(|| {
            format!("{name} is in neither MSIME_EVAL_RESOURCES nor MSIME_NEURAL_MODEL_DIR")
        })
}

/// Cache recent models by path; a load failure is remembered as `None`, so a missing file is not re-read on every keystroke (patch:902-912).
pub fn shared_sentence_model(path: &Path) -> Option<Arc<SentenceModel>> {
    let mut models = MODELS
        .get_or_init(|| {
            Mutex::new(LruCache::new(
                NonZeroUsize::new(MODEL_CACHE_CAPACITY).unwrap(),
            ))
        })
        .lock()
        .unwrap_or_else(PoisonError::into_inner);
    if let Some(cached) = models.get(path) {
        return cached.clone();
    }
    let model = load_model(path);
    models.put(path.to_path_buf(), model.clone());
    model
}

/// A missing, oversized or malformed model means no neural rows, never a failed session: the lattice still answers.
fn load_model(path: &Path) -> Option<Arc<SentenceModel>> {
    let started = std::time::Instant::now();
    let loaded = load_model_inner(path);
    LAST_LOAD_US.store(started.elapsed().as_micros() as u64, Ordering::Relaxed);
    loaded
}

#[allow(unsafe_code)]
fn load_model_inner(path: &Path) -> Option<Arc<SentenceModel>> {
    // v0.9.265：sentence-model.safetensors 直接映射（APK 资产切片或私有目录文件），
    // 4.5 MB 模型不整份读入堆 Vec；缺失/损坏/超大文件仍降级为 None。
    let mapped = crate::paths::map_asset_or_file(path)?;
    if mapped.len() as u64 > MAX_MODEL_BYTES {
        return None;
    }
    SentenceModel::load(&mapped).ok().map(Arc::new)
}

/// 对前 `min(n, 12)` 条路径按 `static + lambda * (neural - static)` 降序稳定排序，尾部保留原顺序。路径不足两条或评分长度不匹配时返回 `None`。两侧都使用自然对数：`neural` 是逐字评分的总和，`static_nats` 是词网格的 `SentencePath.log_prob`。
///
/// `neural` 按相同路径顺序评分，只读取前 `min(n, 12)` 项，调用方可以只计算并传入这些评分。
#[cfg(test)]
pub fn rerank_order(neural: &[f64], static_nats: &[f64]) -> Option<Vec<usize>> {
    let n = static_nats.len();
    let scored = n.min(MAX_RERANK_PATHS);
    if n < 2 || (neural.len() != n && neural.len() != scored) {
        return None;
    }
    let mut order: Vec<usize> = (0..n).collect();
    rerank_order_into(neural, static_nats, &mut order[..scored]);
    Some(order)
}

/// 把最多12条评分前缀写入调用方缓冲；尾部路径保持恒等映射，由调用方按 `scored` 接回。
pub(super) fn rerank_order_into(
    neural: &[f64],
    static_nats: &[f64],
    order: &mut [usize],
) -> Option<usize> {
    let n = static_nats.len();
    let scored = n.min(MAX_RERANK_PATHS);
    if n < 2 || (neural.len() != n && neural.len() != scored) || order.len() < scored {
        return None;
    }
    let mut combined = [0.0; MAX_RERANK_PATHS];
    for index in 0..scored {
        let statik = static_nats[index];
        combined[index] = statik + RERANK_LAMBDA * (neural[index] - statik);
        order[index] = index;
    }
    // 同分保留词网格顺序；评分上限后的尾部不写入此缓冲，调用方接回恒等尾部。
    order[..scored].sort_by(|&a, &b| combined[b].total_cmp(&combined[a]));
    Some(scored)
}

pub struct NeuralReranker {
    pub source: CandidateSource,
    reranker: Reranker,
}

impl NeuralReranker {
    /// `source` is `NeuralKeyboard`, the one sentence-model row the engine emits.
    pub fn new(source: CandidateSource, model: Arc<SentenceModel>) -> Self {
        Self {
            source,
            reranker: Reranker::new(model),
        }
    }

    /// 按 `context` 最后64字的模型评分重排路径；返回 false 时保持原序。模型返回逐字平均对数概率，乘文本字数得到总分。
    pub fn rerank(&mut self, paths: &mut [SentencePath], context: &str) -> bool {
        let mut order = [0; MAX_RERANK_PATHS];
        let Some(scored) = self.score_order_into(paths, context, &mut order) else {
            return false;
        };
        apply_order(&mut paths[..scored], &order[..scored]);
        true
    }

    /// 只读路径并返回评分前缀的排列；未评分尾部保持恒等映射，失败时不产生排列。
    #[cfg(test)]
    pub(super) fn score_order(
        &mut self,
        paths: &[SentencePath],
        context: &str,
    ) -> Option<Vec<usize>> {
        if paths.len() < 2 {
            return None;
        }
        let mut order: Vec<usize> = (0..paths.len()).collect();
        let scored = paths.len().min(MAX_RERANK_PATHS);
        self.score_order_into(paths, context, &mut order[..scored])?;
        Some(order)
    }

    /// 只读路径并把评分前缀排列写入调用方的固定缓冲；不为索引向量申请堆内存。
    pub(super) fn score_order_into(
        &mut self,
        paths: &[SentencePath],
        context: &str,
        order: &mut [usize],
    ) -> Option<usize> {
        if paths.len() < 2 {
            return None;
        }
        let scored = paths.len().min(MAX_RERANK_PATHS);
        let mut texts = [""; MAX_RERANK_PATHS];
        for (text, path) in texts[..scored].iter_mut().zip(&paths[..scored]) {
            *text = path.sentence.as_str();
        }
        let means = self.reranker.log_probabilities(
            last_characters(context, CONTEXT_CHARACTERS),
            &texts[..scored],
        );
        // 模型评分数量不完整时保持原序，避免只重排部分结果。
        if means.len() != scored {
            return None;
        }
        let mut neural = [0.0; MAX_RERANK_PATHS];
        let mut statik = [0.0; MAX_RERANK_PATHS];
        for index in 0..scored {
            neural[index] = f64::from(means[index]) * texts[index].chars().count() as f64;
            statik[index] = paths[index].log_prob;
        }
        rerank_order_into(&neural[..scored], &statik[..scored], order)
    }
}

#[cfg(test)]
fn reorder_paths(paths: &mut [SentencePath], order: &[usize]) {
    apply_order(paths, order);
}

#[cfg(test)]
#[path = "neural_score_buffer_tests.rs"]
mod score_buffer_tests;


