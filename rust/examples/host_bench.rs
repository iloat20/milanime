//! 轻量 host 基准：测量 push_key_snapshot 单键延迟分布（P50 / P95 / P99），不引入额外依赖。
//! 用法：cargo run --release --example host_bench -- <dict_dir> <拼音串> <轮数>
//! 注意：这是开发机基线；真机 FrameTimeline/Perfetto 基线见 scripts/perf-baseline.sh。

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

/// v0.9.96 分配计数：用于对比 JNI 借用快照路径（Engine 内部复用缓冲）与拥有型快照封装的每键分配数。
struct CountingAlloc;
static ALLOC_COUNT: AtomicU64 = AtomicU64::new(0);
static ALLOC_BYTES: AtomicU64 = AtomicU64::new(0);
unsafe impl GlobalAlloc for CountingAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(layout.size() as u64, Ordering::Relaxed);
        unsafe { System.alloc(layout) }
    }
    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(layout.size() as u64, Ordering::Relaxed);
        unsafe { System.alloc_zeroed(layout) }
    }
    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(new_size as u64, Ordering::Relaxed);
        unsafe { System.realloc(ptr, layout, new_size) }
    }
    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }
}
#[global_allocator]
static GLOBAL_ALLOC: CountingAlloc = CountingAlloc;

fn reset_alloc() {
    ALLOC_COUNT.store(0, Ordering::Relaxed);
    ALLOC_BYTES.store(0, Ordering::Relaxed);
}

const STAGE_NAMES: [&str; 11] = [
    "session", "refresh", "dict", "fuzzy", "decode", "sql", "scheme", "mixed", "quick", "english",
    "personal",
];

fn percentile(values: &mut [u128], p: f64) -> u128 {
    if values.is_empty() {
        return 0;
    }
    values.sort_unstable();
    let idx = ((values.len() - 1) as f64 * p).round() as usize;
    values[idx]
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/dicttest/files/dict");
    let text = args.get(2).map(String::as_str).unwrap_or("nihao");
    let rounds: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(300);
    // v0.9.96：默认路径同时开启神经重排与 4.5 MiB 键盘句模型（与产品默认一致）；传 "off" 可用于 A/B。
    let rerank_on = args.get(4).map(|s| s != "off").unwrap_or(true);
    let _ = milaniem::engine::set_neural_rerank_enabled(rerank_on);

    let t_init = Instant::now();
    if !milaniem::engine::init(dict_dir) {
        eprintln!("init failed: {dict_dir}");
        std::process::exit(1);
    }
    let init_ms = t_init.elapsed().as_millis();

    let mut key_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut rerank_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut char_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut snap_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut rerank_prefix_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut rerank_score_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let text_len = text.chars().count();
    let mut per_pos: Vec<Vec<u128>> = vec![Vec::new(); text_len];
    let mut per_pos_stages: Vec<Vec<Vec<u128>>> = vec![vec![Vec::new(); STAGE_NAMES.len()]; text_len];
    let mut stages: [Vec<u128>; 11] = Default::default();
    for v in stages.iter_mut() {
        v.reserve(rounds * text.len());
    }
    let mut prev_reused = 0u64;
    let mut prev_computed = 0u64;
    let mut prev_reranked = 0u64;
    // 预热，避免首次绑定/缓存建立计入统计；第 5 参数传 "cold" 可跳过预热测冷启动（清空句模型分数缓存）。
    let cold = args.get(5).map(String::as_str) == Some("cold");
    if cold {
        milaniem::engine::sentence_cache_reset();
    }
    let warmup_rounds = if cold { 0 } else { 20 };
    for _ in 0..warmup_rounds {
        for ch in text.chars() {
            let _ = milaniem::engine::push_key_snapshot_with(&ch.to_string(), |s| {
                std::hint::black_box(s.candidates.len())
            });
        }
        milaniem::engine::reset();
    }
    // vendor 在全拼第一次 query 时懒加载 sentence-model.safetensors；预热后读取才代表真实加载状态。
    let (sentence_model_loaded, sentence_model_load_us) = milaniem::engine::sentence_model_status();

    reset_alloc();
    let total = Instant::now();
    for _ in 0..rounds {
        for (pos, ch) in text.chars().enumerate() {
            milaniem::engine::hot_vendor_reset();
            let t0 = Instant::now();
            let candidate_count = milaniem::engine::push_key_snapshot_with(&ch.to_string(), |snap| {
                std::hint::black_box(snap.candidates.len())
            });
            let elapsed_us = t0.elapsed().as_micros();
            key_us.push(elapsed_us);
            if let Some(v) = per_pos.get_mut(pos) {
                v.push(elapsed_us);
            }
            let (c_us, s_us, r_us) = milaniem::engine::hot_metrics();
            char_us.push(c_us as u128);
            snap_us.push(s_us as u128);
            rerank_us.push(r_us as u128);
            let vs = milaniem::engine::hot_vendor();
            for (i, v) in vs.iter().enumerate() {
                stages[i].push(*v as u128);
                if let Some(row) = per_pos_stages.get_mut(pos).and_then(|r| r.get_mut(i)) {
                    row.push(*v as u128);
                }
            }
            let (prefix_us, score_us, reused, computed, reranked) = milaniem::engine::rerank_metrics();
            rerank_prefix_us.push(prefix_us as u128);
            rerank_score_us.push(score_us as u128);
            prev_reused = reused;
            prev_computed = computed;
            prev_reranked = reranked;
            std::hint::black_box(candidate_count);
        }
        milaniem::engine::reset();
    }
    let elapsed_ms = total.elapsed().as_millis();
    let alloc_with = ALLOC_COUNT.load(Ordering::Relaxed);
    let alloc_bytes_with = ALLOC_BYTES.load(Ordering::Relaxed);
    let keys_total = key_us.len().max(1) as u64;

    let mut sorted = key_us.clone();
    let p50 = percentile(&mut sorted, 0.50);
    let p95 = percentile(&mut sorted, 0.95);
    let p99 = percentile(&mut sorted, 0.99);
    let max = *sorted.last().unwrap_or(&0);
    let avg = key_us.iter().sum::<u128>() as f64 / key_us.len().max(1) as f64;
    let mut rp = rerank_prefix_us.clone();
    let mut rscore = rerank_score_us.clone();
    let rpre50 = percentile(&mut rp, 0.50);
    let rpre99 = percentile(&mut rp, 0.99);
    let rsp50 = percentile(&mut rscore, 0.50);
    let rsp99 = percentile(&mut rscore, 0.99);
    let mut engine_us = char_us.clone();
    let ep99 = percentile(&mut engine_us, 0.99);
    let mut rsorted = rerank_us.clone();
    let rp50 = percentile(&mut rsorted, 0.50);
    let rp99 = percentile(&mut rsorted, 0.99);
    let mut csorted = char_us.clone();
    let cp50 = percentile(&mut csorted, 0.50);
    let mut ssorted = snap_us.clone();
    let sp50 = percentile(&mut ssorted, 0.50);
    let sp95 = percentile(&mut ssorted, 0.95);
    let sp99 = percentile(&mut ssorted, 0.99);

    println!(
        "text={text} rounds={rounds} rerank={} neural_keyboard={} model_load_us={} init_ms={} keys={} avg={:.1}us p50={}us p95={}us p99={}us max={}us total={}ms",
        if rerank_on { "on" } else { "off" },
        sentence_model_loaded,
        sentence_model_load_us,
        init_ms,
        key_us.len(),
        avg,
        p50,
        p95,
        p99,
        max,
        elapsed_ms
    );
    println!(
        "split: engine_char p50={}us p99={}us snapshot p50={}us p95={}us p99={}us rerank p50={}us p99={}us rerank_prefix p50={}us p99={}us rerank_score p50={}us p99={}us prefix_kv_reused={} computed={} reranked_snapshots={}",
        cp50, ep99, sp50, sp95, sp99, rp50, rp99, rpre50, rpre99, rsp50, rsp99, prev_reused, prev_computed, prev_reranked
    );
    if std::env::var_os("MILANIEM_BENCH_POS").is_some() && text_len <= 48 {
        let mut parts = Vec::new();
        for (pos, values) in per_pos.iter_mut().enumerate() {
            let mut v = values.clone();
            parts.push(format!("{pos}:{}", percentile(&mut v, 0.50)));
        }
        println!("pos_p50: {}", parts.join(" "));
        for pos in 0..text_len {
            let mut total_v = per_pos[pos].clone();
            if percentile(&mut total_v, 0.50) < 100 { continue; }
            let mut hot = Vec::new();
            for (si, name) in STAGE_NAMES.iter().enumerate() {
                let mut sv = per_pos_stages[pos][si].clone();
                let p50 = percentile(&mut sv, 0.50);
                if p50 >= 5 { hot.push(format!("{name}={p50}")); }
            }
            println!("pos_hot {pos}: {}", hot.join(" "));
        }
    }
    let (loaded, enabled, calls, scored, reranked, positive, min_s, max_s, last_m, max_m) = milaniem::engine::rerank_diagnostics();
    println!(
        "rerank_diag loaded={loaded} enabled={enabled} calls={calls} scored={scored} reranked={reranked} positive_margin={positive} last_score_range=[{min_s:.4},{max_s:.4}] last_best_margin={last_m:.4} max_best_margin={max_m:.4}"
    );
    let (sc_hits, sc_misses, sc_queued, sc_dropped, sc_calls, sc_scored, sc_promotions, sc_last_us) =
        milaniem::engine::sentence_cache_metrics();
    println!(
        "sentence_cache hits={sc_hits} misses={sc_misses} queued={sc_queued} dropped={sc_dropped} infer_calls={sc_calls} scored={sc_scored} promotions={sc_promotions} last_infer_us={sc_last_us}"
    );
    println!(
        "alloc(borrowed/JNI-path): total={} per_key={:.1} bytes_per_key={:.1}",
        alloc_with,
        alloc_with as f64 / keys_total as f64,
        alloc_bytes_with as f64 / keys_total as f64,
    );
    // 同一引擎状态下走拥有型快照封装（旧调用风格：每键 clone 整份快照），仅作分配对照。
    milaniem::engine::reset();
    reset_alloc();
    for ch in text.chars() {
        let snap = milaniem::engine::push_key_snapshot(&ch.to_string());
        std::hint::black_box(snap.candidates.len());
    }
    let alloc_owned = ALLOC_COUNT.load(Ordering::Relaxed);
    let alloc_bytes_owned = ALLOC_BYTES.load(Ordering::Relaxed);
    let owned_keys = text.len().max(1) as u64;
    println!(
        "alloc(owned-wrapper): total={} per_key={:.1} bytes_per_key={:.1}",
        alloc_owned,
        alloc_owned as f64 / owned_keys as f64,
        alloc_bytes_owned as f64 / owned_keys as f64,
    );
    milaniem::engine::reset();
    for (i, name) in STAGE_NAMES.iter().enumerate() {
        let mut v = stages[i].clone();
        let p50 = percentile(&mut v, 0.50);
        let p95 = percentile(&mut v, 0.95);
        let avg = stages[i].iter().sum::<u128>() as f64 / stages[i].len().max(1) as f64;
        println!("vendor[{name}] avg={:.1}us p50={}us p95={}us", avg, p50, p95);
    }
    milaniem::engine::shutdown();
}
