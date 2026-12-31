//! Offline recognition of one handwritten character: the C++ `metasequoia::handwriting::Recognizer` (`handwriting.cpp`) and the bridge entry that fed it (`bridge.cpp` `handwriting_recognize`), over a Rust port of zinnia.
//!
//! The reference constructed a recognizer, and so re-mapped the model, on every call. Here recent model paths are mapped and parsed once while they stay in a bounded cache: host-api classifies each character cell of a written line separately, and re-parsing the labels for every cell is wasted work. The mapping is read-only, as zinnia's was, so the weights stay clean, file-backed pages the system can evict; it is sound because the model is a packaged file installed by replacement and never edited in place while the host runs. A failed load is not remembered, so a model installed later is picked up.

use std::num::NonZeroUsize;
use std::path::{Path, PathBuf};
use std::sync::{Arc, LazyLock, Mutex};

use lru::LruCache;
use memmap2::Mmap;

use super::features::{self, InkStroke};
use super::model::Model;
use super::order_handwriting_candidates;
use crate::{EngineError, Result};

const CANNOT_OPEN: &str = "Cannot open handwriting model";
const INVALID_CANVAS: &str = "Invalid handwriting canvas";
const INVALID_STROKE: &str = "Invalid handwriting stroke";
const INVALID_POINT: &str = "Invalid handwriting point";
const RECOGNITION_FAILED: &str = "Handwriting recognition failed";

const MAX_CANVAS: f32 = 10_000.0;
const MAX_STROKES: usize = 64;
const MAX_STROKE_POINTS: usize = 512;
/// zinnia's canvas, and the box the character's longer side is scaled to inside it, centred at 500.
const INK_CANVAS: u32 = 1000;
const INK_BOX: f32 = 800.0;
const INK_CENTRE: f32 = 500.0;
/// How many classes are scored into the candidate list before `order_handwriting_candidates`.
const NBEST: usize = 12;
const MODEL_CACHE_CAPACITY: usize = 8;

static MODELS: LazyLock<Mutex<LruCache<PathBuf, Arc<Model>>>> = LazyLock::new(|| {
    Mutex::new(LruCache::new(
        NonZeroUsize::new(MODEL_CACHE_CAPACITY).unwrap(),
    ))
});

/// Recognise one character drawn as `strokes` of `(x, y)` points on a `width` by `height` canvas, returning up to 12 candidates ordered by `order_handwriting_candidates`. `model_path` is a trusted packaged zinnia model such as `handwriting-zh_CN.model`.
///
/// As the bridge did: an empty path or no points at all returns no candidates without opening the model, and trailing empty strokes are dropped while an empty stroke between two others is an invalid stroke. Errors carry the reference's messages: a model that cannot be opened is `Failed`, a canvas, stroke or point outside the limits is `InvalidArgument`.
pub fn handwriting_recognize(
    model_path: &str,
    strokes: &[Vec<(f32, f32)>],
    width: f32,
    height: f32,
) -> Result<Vec<String>> {
    let Some(used) = strokes.iter().rposition(|stroke| !stroke.is_empty()) else {
        return Ok(Vec::new());
    };
    if model_path.is_empty() {
        return Ok(Vec::new());
    }
    let model = load(Path::new(model_path))?;
    recognize(&model, &strokes[..=used], width, height)
}

#[allow(unsafe_code)]
fn load(path: &Path) -> Result<Arc<Model>> {
    let mut models = MODELS
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(model) = models.get(path) {
        return Ok(Arc::clone(model));
    }
    let file =
        crate::paths::open_file_no_follow(path).map_err(|_| EngineError::failed(CANNOT_OPEN))?;
    // SAFETY: a mapping is only sound while nothing changes the file underneath it. The model is a packaged, read-only file installed by replacement and never written in place (module doc), so the mapped inode keeps its bytes for as long as the map lives.
    let bytes = unsafe { Mmap::map(&file) }.map_err(|_| EngineError::failed(CANNOT_OPEN))?;
    let model = Arc::new(Model::parse(bytes).map_err(|_| EngineError::failed(CANNOT_OPEN))?);
    models.put(path.to_owned(), Arc::clone(&model));
    Ok(model)
}

/// `Recognizer::recognize`: validate, normalise, classify and order.
fn recognize(
    model: &Model,
    strokes: &[Vec<(f32, f32)>],
    width: f32,
    height: f32,
) -> Result<Vec<String>> {
    let Some(ink) = ink(strokes, width, height)? else {
        return Ok(Vec::new());
    };
    if model.is_empty() {
        return Err(EngineError::failed(RECOGNITION_FAILED));
    }
    let features = features::extract(&ink, INK_CANVAS)
        .ok_or_else(|| EngineError::failed(RECOGNITION_FAILED))?;
    let candidates: Vec<String> = model
        .classify(&features, NBEST)
        .into_iter()
        .map(|(label, _)| label.to_owned())
        .collect();
    Ok(order_handwriting_candidates(&candidates))
}

/// Validate the strokes and move the character's bounding box into zinnia's canvas without changing its aspect ratio. `None` for no strokes.
fn ink(strokes: &[Vec<(f32, f32)>], width: f32, height: f32) -> Result<Option<Vec<InkStroke>>> {
    let canvas_ok = |size: f32| size.is_finite() && size > 0.0 && size <= MAX_CANVAS;
    if !canvas_ok(width) || !canvas_ok(height) || strokes.len() > MAX_STROKES {
        return Err(EngineError::invalid(INVALID_CANVAS));
    }
    if strokes.is_empty() {
        return Ok(None);
    }
    let (mut min_x, mut min_y, mut max_x, mut max_y) = (width, height, 0.0_f32, 0.0_f32);
    for stroke in strokes {
        if stroke.is_empty() || stroke.len() > MAX_STROKE_POINTS {
            return Err(EngineError::invalid(INVALID_STROKE));
        }
        for &(x, y) in stroke {
            let inside = x.is_finite()
                && y.is_finite()
                && (0.0..=width).contains(&x)
                && (0.0..=height).contains(&y);
            if !inside {
                return Err(EngineError::invalid(INVALID_POINT));
            }
            min_x = min_x.min(x);
            min_y = min_y.min(y);
            max_x = max_x.max(x);
            max_y = max_y.max(y);
        }
    }
    let scale = INK_BOX / (max_x - min_x).max(max_y - min_y).max(1.0);
    let (centre_x, centre_y) = ((min_x + max_x) / 2.0, (min_y + max_y) / 2.0);
    // `Character::add` takes `int`, so the reference truncates toward zero, which `as` does.
    let ink: Vec<InkStroke> = strokes
        .iter()
        .map(|stroke| {
            stroke
                .iter()
                .map(|&(x, y)| {
                    (
                        (INK_CENTRE + (x - centre_x) * scale) as i32,
                        (INK_CENTRE + (y - centre_y) * scale) as i32,
                    )
                })
                .collect()
        })
        .collect();
    Ok(Some(ink))
}


